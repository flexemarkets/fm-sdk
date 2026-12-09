"""Desk — always-current state for a single marketplace.

Hides transport details (WebSocket subscribe, snapshot+delta
reconciliation, sequence-gap recovery, reconnect) behind a small
read-side surface. Mirrors the Java + TypeScript SDKs; same staged
roadmap. See project_fm_sdk_canonical_client.

Phase 1 scope: API surface + skeleton that delegates to the existing
listen() / queue pipe. No reconciliation, no snapshot seed, no
sharing, no reconnect — those land in Phase 2.
"""

from __future__ import annotations

import logging
import queue
import threading
import time
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Callable, Optional

log = logging.getLogger(__name__)

from .events import NO_SEQ, OrdersUpdate, FrameUnreadable, StreamReconnected, StreamDropped
from .orderbook import Book, BookIndex
from .trades import TapeIndex, Trade, Tape
from .exceptions import ApiError, OrderRefusedLocallyError
from .types import Holding, Market, Order, Session

if TYPE_CHECKING:
    from .client import Flexemarkets


# Handle returned by Desk.on_* listener registrations. Call to
# unregister. Idempotent — multiple calls are no-ops.
Subscription = Callable[[], None]


@dataclass(frozen=True)
class GapEvent:
    """Fires when :class:`Desk` detects a sequence-gap in the
    ORDERS-UPDATE WS stream — one or more frames were dropped between
    client and fm-server. After a gap, Desk re-runs the REST
    snapshot recovery flow before applying further deltas; the gap
    event is the signal callers can wire into their own observability
    stack instead of relying on the SDK's default warning (see :data:`~fm.client.Logger`).
    """

    marketplace_id: int
    expected_seq: int
    received_seq: int


@dataclass(frozen=True)
class DeskRecovery:
    """Fires when a :class:`Desk` is left stale, and when it stops being.

    After a :class:`~fm.events.StreamReconnected`, whether its reseed worked
    or not. After a sequence gap, when its reseed fails and so when a later
    one ends that; a gap that reseeds first time is only a
    :class:`GapEvent`. Until one says ``success``, the books are as they
    stood before whatever was missed.
    """

    marketplace_id: int
    success: bool
    reason: Optional[str]


#: Trades each tape keeps; the seed asks each market for two legs a trade.
TAPE_CAPACITY = 100

#: How long after a reseed fails before a frame may ask for another. Each frame
#: past the gap reads as one, and a busy market sends many a second, to a server
#: that has just shown it cannot answer the read. Chosen, not measured.
RESEED_RETRY_SECONDS = 5.0


class Desk:
    """Always-current state for a single marketplace.

    Obtained via ``Flexemarkets.desk(marketplace_id)``. The returned
    instance owns a WebSocket subscription that stays live until
    :meth:`close`.

    Phase 1 scope: This is a skeleton that wraps the existing
    ``Flexemarkets.listen()`` queue and dispatches events into the
    existing :class:`BookIndex`/:class:`TapeIndex`
    aggregators. *No reconciliation is wired yet* — REST-seed,
    sequence-gap recovery, per-identity sharing, and automatic
    reconnect land in Phase 2.
    """

    def __init__(
        self,
        flexemarkets: "Flexemarkets",
        marketplace_id: int,
        markets: list[Market],
    ):
        self._flexemarkets = flexemarkets
        # The client's logger when it was given one, else this module's.
        self._log = flexemarkets._logger or log
        self.marketplace_id = marketplace_id
        self.markets = list(markets)
        self._books = BookIndex(self.markets)
        # 100 matches the default per-market Tape capacity. Plumb
        # through to desk() later if a caller needs deeper trade
        # scrollback.
        self._trades = TapeIndex(self.markets, TAPE_CAPACITY)

        self._session: Optional[Session] = None
        # The session -- by its original id -- whose orders the books hold, and
        # whether it has closed. A close leaves its resting orders where they
        # are, still listed as active, and nothing on the stream removes them:
        # a book holds the current session's orders while it is OPEN or PAUSED.
        self._run: Optional[int] = None
        self._run_closed = False
        # (monotonic time, was it OPEN) of the last re-read before a refusal.
        self._session_rechecked: Optional[tuple[float, bool]] = None
        self._holding: Optional[Holding] = None

        self._session_handlers: list[Callable[[Session], None]] = []
        self._holding_handlers: list[Callable[[Holding], None]] = []
        self._book_handlers: list[tuple[int, Callable[[Book], None]]] = []
        self._trade_handlers: list[tuple[int, Callable[[Trade], None]]] = []
        self._gap_handlers: list[Callable[[GapEvent], None]] = []
        self._reconnect_handlers: list[Callable[[DeskRecovery], None]] = []
        self._stream_dropped_handlers: list[Callable[[StreamDropped], None]] = []
        # The drop that ended the stream, once one has; taken with the handlers
        # under the lock, so a handler registered as it lands hears it once.
        self._stream_lost: StreamDropped | None = None
        self._stream_lost_lock = threading.Lock()
        self._stale = False
        self._no_reseed_before = 0.0

        self._queue: queue.Queue[object] = queue.Queue(maxsize=10_000)
        self._closed = False

        # Highest ORDERS-UPDATE seq applied so far. Deltas with
        # seq <= _last_applied_seq are skipped — they've already
        # been folded into the local state via the initial snapshot
        # or a previously-applied delta. NO_SEQ disables filtering
        # (older fm-server that doesn't stamp the header).
        self._last_applied_seq = NO_SEQ

        # Subscribe WS first so deltas start landing in the queue,
        # then fetch + apply the REST snapshot, only THEN start the
        # dispatcher. Any deltas that arrive between subscribe and
        # snapshot apply sit in the queue and get filtered by seq
        # when the dispatcher runs.
        #
        # Phase 2d: own the EventListener directly rather than calling
        # flexemarkets.listen() — that would clobber the singleton
        # _event_listener and prevent multiple shared desks from
        # coexisting in one Flexemarkets.
        self._events = flexemarkets._connect_events(marketplace_id, self._queue)
        self._seed_from_snapshot()
        self._dispatcher = threading.Thread(
            target=self._drain, name=f"fm-desk-{marketplace_id}", daemon=True
        )
        self._dispatcher.start()

    def _seed_from_snapshot(self) -> None:
        """Fetch the V1 active-orders and recent-trades snapshots,
        clear local state, apply both, and record the ``as_of_seq``.
        Used by both initial seeding (Phase 2a) and gap recovery
        (Phase 2b) — initial seed hits empty aggregators so the
        clear() is a no-op there.
        """
        orders = self._flexemarkets.active_orders(self.marketplace_id)
        # Market by market, enough legs to fill each tape: read together, a
        # busy market's legs filled the shared 1000 and a quiet market's tape
        # came up empty though it had traded (fm-server#1029).
        legs: list[Order] = []
        for market in self.markets:
            legs.extend(self._flexemarkets.recent_trades(
                self.marketplace_id, 2 * TAPE_CAPACITY, market_id=market.id).body)

        # Clear before reseeding so a resync doesn't double-add
        # against existing price levels.
        self._books.clear()
        self._trades.clear()

        try:
            if orders.body:
                admitted = self._admit(orders.body)
                if not self._run_closed:
                    self._books.update(admitted)
            if legs:
                self._trades.update(self._admit(legs))
        except Exception as e:
            raise ApiError(f"The snapshot could not be applied: {e!r}") from e

        # Orders and trades flow through the same delta stream so
        # they share a single seq. Use the orders snapshot's value
        # as the watermark. The trades snapshots are read after it, so a
        # trade made in between is in one of them and again in a delta past
        # the watermark; Tape keeps it once.
        self._last_applied_seq = orders.as_of_seq

    # -- read-side accessors ----------------------------------------------

    def book(self, market_id: int) -> Optional[Book]:
        """Always-current order book for *market_id*; ``None`` if the
        market isn't in this marketplace.
        """
        self._ensure_open()
        return self._books.get(market_id)

    def tape(self, market_id: int) -> Optional[Tape]:
        """Always-current trade tape for *market_id*, most recent last;
        ``None`` if the market isn't in this marketplace.

        Maintained alongside :meth:`book`: seeded from the server's
        recent trades when the desk opens, then kept current from the same
        delta stream. Each :class:`~fm.trades.Trade` on it carries both sides
        of its match -- the resting order that was taken and the aggressor
        that took it.
        """
        self._ensure_open()
        return self._trades.get(market_id)

    def books(self) -> list[Book]:
        """Every book this desk keeps, one per market.

        The whole-marketplace read that :meth:`book` answers one market at a
        time. A caller scanning for the best opportunity across markets wants
        this rather than :meth:`markets` zipped against :meth:`book`.
        """
        self._ensure_open()
        return list(self._books.collection())

    def tapes(self) -> list[Tape]:
        """Every tape this desk keeps, one per market."""
        self._ensure_open()
        return list(self._trades.collection())

    def session(self) -> Optional[Session]:
        """Most-recent session update observed. ``None`` until the
        first SESSION-UPDATE frame lands.
        """
        self._ensure_open()
        return self._session

    def holding(self) -> Optional[Holding]:
        """The caller's holding for this marketplace. ``None`` until
        the first HOLDING-UPDATE frame lands.
        """
        self._ensure_open()
        return self._holding

    # -- listener registration --------------------------------------------

    def on_session_change(self, handler: Callable[[Session], None]) -> Subscription:
        self._ensure_open()
        self._session_handlers.append(handler)

        def cancel() -> None:
            try:
                self._session_handlers.remove(handler)
            except ValueError:
                pass

        return cancel

    def on_book_change(
        self, market_id: int, handler: Callable[[Book], None]
    ) -> Subscription:
        self._ensure_open()
        entry = (market_id, handler)
        self._book_handlers.append(entry)

        def cancel() -> None:
            try:
                self._book_handlers.remove(entry)
            except ValueError:
                pass

        return cancel

    def on_trade(self, market_id: int, handler: Callable[[Trade], None]) -> Subscription:
        """Register a handler that fires for each trade on *market_id*.

        The missing member of the family :meth:`on_book_change` and
        :meth:`on_session_change` belong to. Without it, "tell me when a trade
        happens" is asked as "tell me when the book changed, then let me look"
        -- which answers a different question, since a book changes on every
        resting order and most changes are not trades.

        Fires **once per trade**, oldest first, rather than coalescing a batch
        the way :meth:`on_book_change` does. A trade is a discrete event
        with its own price and counterparties; collapsing two into one callback
        would lose one of them.

        Live deltas only. A gap or a reconnect re-seeds the tape from the
        server's snapshot, and those trades do not fire here -- they are not
        new, they are what was missed. :meth:`on_gap` and :meth:`on_recovery`
        are how a caller learns that happened.
        """
        self._ensure_open()
        entry = (market_id, handler)
        self._trade_handlers.append(entry)

        def cancel() -> None:
            try:
                self._trade_handlers.remove(entry)
            except ValueError:
                pass

        return cancel

    def on_holding_change(self, handler: Callable[[Holding], None]) -> Subscription:
        self._ensure_open()
        self._holding_handlers.append(handler)

        def cancel() -> None:
            try:
                self._holding_handlers.remove(handler)
            except ValueError:
                pass

        return cancel

    def on_gap(self, handler: Callable[[GapEvent], None]) -> Subscription:
        """Register a handler that fires when Desk detects a gap
        in the ORDERS-UPDATE seq stream. Use this to wire your own
        telemetry — by default the SDK writes a warning to its logger but
        otherwise hides the recovery flow.
        """
        self._ensure_open()
        self._gap_handlers.append(handler)

        def cancel() -> None:
            try:
                self._gap_handlers.remove(handler)
            except ValueError:
                pass

        return cancel

    def on_recovery(self, handler: Callable[[DeskRecovery], None]) -> Subscription:
        """Register a handler that fires after the SDK reacts to a
        transport error — either when reconnect + resnapshot have
        completed, or when the attempt has failed and the desk is
        left stale.
        """
        self._ensure_open()
        self._reconnect_handlers.append(handler)

        def cancel() -> None:
            try:
                self._reconnect_handlers.remove(handler)
            except ValueError:
                pass

        return cancel

    def on_stream_dropped(self, handler: Callable[[StreamDropped], None]) -> Subscription:
        """Register a handler that fires each time the stream drops, while
        the books stop updating.

        ``permanent`` on the event says what happens next. False: the stream is
        being restored, and :meth:`on_recovery` fires once the desk has reseeded.
        True: it has given up, its token refused twice. The books stay as they
        are and will not update again; what to do about it is the caller's, and
        a new desk is what starts over. A handler registered after that hears
        of it at once, on the calling thread: a desk is shared, so a robot can
        open one whose stream ended long ago.
        """
        self._ensure_open()
        with self._stream_lost_lock:
            self._stream_dropped_handlers.append(handler)
            lost = self._stream_lost
        if lost is not None:
            self._notify(handler, lost)

        def cancel() -> None:
            try:
                self._stream_dropped_handlers.remove(handler)
            except ValueError:
                pass

        return cancel

    # -- write-side pass-throughs -----------------------------------------

    def submit_limit(
        self, market_id: int, side: str, units: int, price: int, *, refuse_locally: bool = True
    ) -> Order:
        """Submit a limit order, unless the desk already knows fm-server would refuse it.

        A session the desk holds that is not OPEN, or a position in the market
        whose grant does not allow the side, is refused here with
        :class:`~fm.exceptions.OrderRefusedLocallyError` and never sent: robots
        that kept trading after the close sent tens of thousands of orders a
        day for the server to refuse one by one. What the desk does not know --
        no session or holding yet, no position in the market -- goes to the
        server, which has the last word. ``refuse_locally=False`` sends it
        regardless.
        """
        self._ensure_open()
        if refuse_locally:
            self._refuse_locally(market_id, side)
        return self._flexemarkets.submit_limit(
            self.marketplace_id, market_id, side, units, price
        )

    def _refuse_locally(self, market_id: int, side: str) -> None:
        session = self._session
        if session is not None and session.state is not None \
                and session.state.upper() != Session.STATE_OPEN \
                and not self._opened_since(session):
            raise OrderRefusedLocallyError(
                "SESSION_CLOSED",
                f"Not sent: session {session.id} is {session.state}, not OPEN.",
            )
        security = self._holding.security(market_id) if self._holding is not None else None
        if security is None:
            return
        granted = {"BUY": security.can_buy, "SELL": security.can_sell}.get(str(side).upper())
        if granted is False:
            raise OrderRefusedLocallyError(
                "ORDER_NOT_ALLOWED",
                f"Not sent: your holding does not grant {str(side).upper()} in market {market_id}.",
            )

    #: How long one re-read of the session answers for. A robot refused while
    #: the session is closed asks again at most this often, not per order.
    SESSION_RECHECK_SECONDS = 1.0

    def _opened_since(self, held: Session) -> bool:
        """Whether the session has opened although the desk has not heard yet.

        A robot that submits on a timer right at the open is ahead of the OPEN
        event, and was refused locally for an order the server would take. So
        before refusing on a session that is not OPEN, read it once -- at most
        every :attr:`SESSION_RECHECK_SECONDS` -- and send if it is OPEN now. A
        read that fails changes nothing: the desk refuses on what it holds, as
        it did before.
        """
        now = time.monotonic()
        checked = self._session_rechecked
        if checked is not None and now - checked[0] < self.SESSION_RECHECK_SECONDS:
            return checked[1]
        try:
            fresh = self._flexemarkets.session(self.marketplace_id)
            is_open = fresh is not None and str(fresh.state).upper() == Session.STATE_OPEN
        except Exception:  # noqa: BLE001 -- unknown is not open; refuse as before
            is_open = False
        self._session_rechecked = (now, is_open)
        return is_open

    def submit_cancel(self, market_id: int, original_id: int) -> Order:
        self._ensure_open()
        return self._flexemarkets.submit_cancel(self.marketplace_id, market_id, original_id)

    # -- lifecycle --------------------------------------------------------

    def close(self) -> None:
        """Release the WS subscription. After close, accessors raise
        :class:`RuntimeError` and new handler registrations are
        rejected. Idempotent.
        """
        if self._closed:
            return
        self._closed = True
        self._events.close()
        # Flexemarkets is owned by the caller; we don't close it. The
        # dispatcher thread is daemon so it'll exit with the process,
        # and the next queue.get() with timeout will see _closed and
        # bail.

    def __enter__(self) -> "Desk":
        return self

    def __exit__(self, *_args: object) -> None:
        self.close()

    # -- internals --------------------------------------------------------

    def _drain(self) -> None:
        while not self._closed:
            try:
                event = self._queue.get(timeout=1.0)
            except queue.Empty:
                continue

            if isinstance(event, OrdersUpdate):
                self._process_orders_update(event)
                continue

            if isinstance(event, Session):
                if self._run is not None and event.original and event.original < self._run:
                    continue  # an update of a session the desk has moved past
                self._session = event
                self._session_changed(event)
                for h in self._session_handlers:
                    self._notify(h, event)
                continue

            if isinstance(event, Holding):
                self._holding = event
                for holding_handler in self._holding_handlers:
                    self._notify(holding_handler, event)
                continue

            if isinstance(event, StreamDropped):
                self._stream_dropped(event)
                continue

            if isinstance(event, StreamReconnected):
                self._reseed_after_reconnect()
                continue

            if isinstance(event, FrameUnreadable):
                # STOMP ERROR / parse failure. Logged for visibility;
                # reconnecting won't help with a malformed frame, so
                # we leave the desk as-is.
                self._log.warning(
                    "WS error on marketplace %d: %s %s",
                    self.marketplace_id,
                    event.command,
                    event.body,
                )
                continue

            # VERSION, SESSION-LIST aren't reflected in the public
            # surface yet; ignore.

    def _stream_dropped(self, event: StreamDropped) -> None:
        """Say so, in the log and to the handlers. The subscription restores
        itself unless the drop is permanent, so there is nothing else to do."""
        if event.permanent:
            self._log.error(
                "The stream on marketplace %d is lost for good; the books will not update again: %s",
                self.marketplace_id,
                event.exception,
            )
        else:
            self._log.warning(
                "WS transport error on marketplace %d: %s",
                self.marketplace_id,
                event.exception,
            )
        with self._stream_lost_lock:
            if event.permanent:
                self._stream_lost = event
            handlers = list(self._stream_dropped_handlers)
        for handler in handlers:
            self._notify(handler, event)

    def _process_orders_update(self, event: OrdersUpdate) -> None:
        """Phase 2b gap recovery + Phase 2a filter. When a delta
        arrives with ``seq > _last_applied_seq + 1``, one or more
        frames were dropped: refetch the V1 snapshot, clear local
        state, reseed, then fall through to the seq filter — if the
        gap-triggering delta's seq is now ``<=`` the refreshed
        ``_last_applied_seq`` it's silently skipped (snapshot covered
        it), otherwise it applies normally.

        A delta past a gap that has not been reseeded is dropped, not
        applied: ``_last_applied_seq`` has not moved, so the next one
        reads as the gap again, and the snapshot that ends it covers both.
        """
        if (
            event.seq != NO_SEQ
            and self._last_applied_seq != NO_SEQ
            and event.seq > self._last_applied_seq + 1
        ):
            if time.monotonic() < self._no_reseed_before:
                return
            expected_seq = self._last_applied_seq + 1
            self._log.warning(
                "ORDERS-UPDATE seq gap on marketplace %d — expected %d, got %d; "
                "resyncing from snapshot",
                self.marketplace_id,
                expected_seq,
                event.seq,
            )
            gap = GapEvent(
                marketplace_id=self.marketplace_id,
                expected_seq=expected_seq,
                received_seq=event.seq,
            )
            for h in self._gap_handlers:
                try:
                    h(gap)
                except Exception:
                    pass  # one bad handler can't stop recovery
            if not self._reseed_after_gap():
                return

        if (
            event.seq != NO_SEQ
            and self._last_applied_seq != NO_SEQ
            and event.seq <= self._last_applied_seq
        ):
            return

        orders = self._admit(event.orders)
        touched = _market_ids_touched(orders)
        try:
            if not self._run_closed:
                self._books.update(orders)
            traded = self._trades.update(orders)
        except Exception as e:
            # Nothing else on this thread would catch it, and it ending is a
            # desk that stops with nothing to say so. Some of the frame may have
            # gone in, so the books are not to be trusted; the snapshot puts that
            # right, and if it cannot the DeskRecovery says so.
            self._log.error("ORDERS-UPDATE could not be applied on marketplace %d; resyncing from snapshot: %s",
                      self.marketplace_id, e)
            self._reseed_after_gap()
            return

        # Tape first: the more specific event, and a book handler that then
        # reads the tape sees the same trade the trade handler was just given.
        # Both aggregators are already current either way -- what is ordered
        # here is only which handler hears about it first.
        for market_id, fresh in traded.items():
            for entry_id, handler in self._trade_handlers:
                if entry_id == market_id:
                    for trade in fresh:
                        self._notify(handler, trade)

        for market_id in touched:
            book = self._books.get(market_id)
            if book is None:
                continue
            for entry_id, book_handler in self._book_handlers:
                if entry_id == market_id:
                    self._notify(book_handler, book)
        if event.seq != NO_SEQ:
            self._last_applied_seq = event.seq

    def _session_changed(self, session: Session) -> None:
        """Empty the books at a close, and books and tapes at a new session.

        The closed session's orders stay its record on the server, so nothing
        removes them here but the desk. Its trades stay on the tape until the
        next session, as fm-ui shows them.
        """
        cleared = False
        # An update with no original id says nothing of which session it is:
        # it is taken as the one the desk holds.
        if session.original:
            if self._run is not None and session.original != self._run:
                self._new_run(session.original)
                cleared = True
            self._run = session.original
        closed = str(session.state).upper() == Session.STATE_CLOSED
        if closed and not self._run_closed:
            self._books.clear()
            cleared = True
        self._run_closed = closed
        if cleared:
            self._notify_books()

    def _admit(self, orders: list[Order]) -> list[Order]:
        """The orders of the session the desk holds, out of *orders*.

        An order of a later session is that session starting, though its
        SESSION-UPDATE may not have arrived yet; one of an earlier session is
        one the desk has already moved past.
        """
        latest = max((o.session_id for o in orders if o.session_id), default=None)
        if latest is not None and (self._run is None or latest > self._run):
            if self._run is not None:
                self._new_run(latest)
                self._notify_books()
            self._run = latest
        return [o for o in orders if not o.session_id or o.session_id == self._run]

    def _new_run(self, original: int) -> None:
        self._books.clear()
        self._trades.clear()
        self._run_closed = False

    def _notify_books(self) -> None:
        for book in self._books.collection():
            for entry_id, book_handler in self._book_handlers:
                if entry_id == book.market_id:
                    self._notify(book_handler, book)

    def _reseed_after_gap(self) -> bool:
        """Whether the desk reseeded. If not it is left stale and the dispatcher
        continues, and the DeskRecovery says so, as after a reconnect."""
        try:
            self._seed_from_snapshot()
        except Exception as e:
            self._log.error(
                "Reseed after a gap failed on marketplace %d; desk is stale: %s",
                self.marketplace_id,
                e,
            )
            self._no_reseed_before = time.monotonic() + RESEED_RETRY_SECONDS
            self._announce_recovery(DeskRecovery(
                marketplace_id=self.marketplace_id, success=False, reason=str(e)
            ))
            return False
        if self._stale:
            self._announce_recovery(DeskRecovery(
                marketplace_id=self.marketplace_id, success=True, reason=None
            ))
        return True

    def _reseed_after_reconnect(self) -> None:
        """Re-seed once the transport is back.

        Reconnecting is not this layer's job -- :class:`~fm.events.StreamReconnected`
        only arrives because the listener already restored the subscription.
        Reseeding is: a reconnect is the largest possible sequence gap, so
        :meth:`_seed_from_snapshot` (clear + REST snapshot + reapply + seq
        watermark) is what converges the state, exactly as it does for a small
        one.

        If the reseed fails the desk is left stale and the dispatcher
        continues; the caller's next access sees the last-applied state, and
        the DeskRecovery says so.
        """
        try:
            self._seed_from_snapshot()
            outcome = DeskRecovery(
                marketplace_id=self.marketplace_id, success=True, reason=None
            )
        except Exception as e:
            self._log.error(
                "Reconnect failed on marketplace %d; desk is stale: %s",
                self.marketplace_id,
                e,
            )
            outcome = DeskRecovery(
                marketplace_id=self.marketplace_id, success=False, reason=str(e)
            )
        self._announce_recovery(outcome)

    def _announce_recovery(self, outcome: DeskRecovery) -> None:
        self._stale = not outcome.success
        if outcome.success:
            self._no_reseed_before = 0.0
        for h in self._reconnect_handlers:
            try:
                h(outcome)
            except Exception:
                pass  # don't let one bad handler stop dispatch

    def _notify(self, handler: Callable[[Any], None], event: object) -> None:
        """Call a caller's handler; what it raises is logged, not propagated.

        The handler is the caller's code and runs on the dispatcher thread.
        Unguarded, one that raised ended the thread, and the desk stopped
        applying updates with nothing to say so -- books frozen at whatever
        the last frame left. Gap and recovery handlers were already guarded;
        session, holding, book and trade handlers were not.
        """
        try:
            handler(event)
        except Exception:
            self._log.exception(
                "A desk handler raised on marketplace %d; the desk carries on",
                self.marketplace_id,
            )

    def _ensure_open(self) -> None:
        if self._closed:
            raise RuntimeError(
                f"Desk for marketplace {self.marketplace_id} is closed"
            )


def _market_ids_touched(orders: list[Order]) -> list[int]:
    seen: set[int] = set()
    for o in orders:
        seen.add(o.market_id)
    return list(seen)


class DeskHandle:
    """Reader-side handle on a refcounted :class:`Desk`.

    Returned by :meth:`Flexemarkets.desk`; multiple handles for the
    same ``marketplace_id`` share one underlying desk + WS
    subscription + materialized state. Each handle's :meth:`close`
    decrements the shared refcount and tears down the shared
    resources on the last close.

    Subscriptions registered via ``on_*_change`` on this handle are
    tracked locally and closed when the handle closes — so a handler
    doesn't keep firing into stale state after the handle is gone.
    """

    def __init__(self, shared: Desk, on_close: Callable[[], None], refuse_locally: bool = True):
        self._shared = shared
        self._on_close = on_close
        self._refuse_locally = refuse_locally
        self._my_subscriptions: list[Subscription] = []
        self._closed = False

    @property
    def marketplace_id(self) -> int:
        return self._shared.marketplace_id

    @property
    def markets(self) -> list[Market]:
        self._check()
        return self._shared.markets

    def book(self, market_id: int) -> Optional[Book]:
        self._check()
        return self._shared.book(market_id)

    def tape(self, market_id: int) -> Optional[Tape]:
        self._check()
        return self._shared.tape(market_id)

    def books(self) -> list[Book]:
        self._check()
        return self._shared.books()

    def tapes(self) -> list[Tape]:
        self._check()
        return self._shared.tapes()

    def session(self) -> Optional[Session]:
        self._check()
        return self._shared.session()

    def holding(self) -> Optional[Holding]:
        self._check()
        return self._shared.holding()

    def on_session_change(self, handler: Callable[[Session], None]) -> Subscription:
        self._check()
        sub = self._shared.on_session_change(handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_book_change(
        self, market_id: int, handler: Callable[[Book], None]
    ) -> Subscription:
        self._check()
        sub = self._shared.on_book_change(market_id, handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_trade(self, market_id: int, handler: Callable[[Trade], None]) -> Subscription:
        self._check()
        sub = self._shared.on_trade(market_id, handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_holding_change(self, handler: Callable[[Holding], None]) -> Subscription:
        self._check()
        sub = self._shared.on_holding_change(handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_gap(self, handler: Callable[[GapEvent], None]) -> Subscription:
        self._check()
        sub = self._shared.on_gap(handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_recovery(self, handler: Callable[[DeskRecovery], None]) -> Subscription:
        self._check()
        sub = self._shared.on_recovery(handler)
        self._my_subscriptions.append(sub)
        return sub

    def on_stream_dropped(self, handler: Callable[[StreamDropped], None]) -> Subscription:
        self._check()
        sub = self._shared.on_stream_dropped(handler)
        self._my_subscriptions.append(sub)
        return sub

    def submit_limit(self, market_id: int, side: str, units: int, price: int) -> Order:
        self._check()
        return self._shared.submit_limit(
            market_id, side, units, price, refuse_locally=self._refuse_locally
        )

    def submit_cancel(self, market_id: int, original_id: int) -> Order:
        self._check()
        return self._shared.submit_cancel(market_id, original_id)

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        for sub in self._my_subscriptions:
            sub()
        self._my_subscriptions.clear()
        self._on_close()

    def __enter__(self) -> "DeskHandle":
        return self

    def __exit__(self, *_args: object) -> None:
        self.close()

    def _check(self) -> None:
        if self._closed:
            raise RuntimeError(
                f"Desk handle for marketplace {self._shared.marketplace_id} is closed"
            )
