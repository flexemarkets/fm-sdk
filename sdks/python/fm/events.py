"""WebSocket STOMP event listener for Flexemarkets.

Implements STOMP 1.2 framing over WebSocket, matching the Java
EventParser / Flexemarkets.listen() behaviour.
"""

from __future__ import annotations

import json
import logging
from http import HTTPStatus
import os
import queue
import random
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable

import websockets.sync.client as ws_sync
from websockets.typing import Subprotocol

from .exceptions import ApiError, ConnectionFailedError, FlexemarketsError
from .types import CallIndicative, Holding, MarketCall, MarketCurve, Order, Session, Version

log = logging.getLogger(__name__)

_HEARTBEAT_MS = 30_000

# How often this client actually sends one. Under the 30s it advertises, so a
# late timer still lands inside the window it promised, and well under the 55s
# at which Heroku's router closes an idle connection and records an H15
# against the app. Named so the interval can be tested against the thing it
# exists to stay under.
_HEARTBEAT_INTERVAL_SECONDS = 25.0
_HEROKU_IDLE_TIMEOUT_MS = 55_000
_INBOUND_MESSAGE_SIZE = 128 * 1024 * 1024  # 128 MB

# How long a connect waits for the server's CONNECTED, as in the Java SDK. There
# was no limit: a server that stalled after the upgrade held the caller for good,
# and a reconnect too, which then neither retried nor said anything.
_CONNECTED_TIMEOUT_SECONDS = 10.0

# How long a close waits for the server to answer before the socket is closed
# anyway. websockets defaults to 10 s, and close() blocks for it: a peer that
# never answered -- a dead connection, a stalled proxy -- held each close, and
# each reconnect after such a drop, that long. Java (Events.CLOSE_GRACE_MS) and
# TypeScript wait the same 1 s.
_CLOSE_GRACE_SECONDS = 1.0

# Reconnecting after a drop. The first attempt is at once; each that fails
# waits longer, doubling from 2 s to a minute, and each wait is drawn from the
# upper half of its range, so clients dropped together -- every robot in a
# classroom when fm-server restarts -- do not all come back in the same
# instant. A fixed 2 s brought them back in step, every one asking for its
# session's history at once.
#
# A connection that falls within a minute of opening counts as an attempt
# that failed, not a recovery. fm-server closes a session whose history
# overflows its send buffer; a client that reconnected at once, asked for the
# same history and was closed again did so every 2 s for as long as it ran.
_RECONNECT_FIRST_PAUSE_SECONDS = 2.0
_RECONNECT_MAX_PAUSE_SECONDS = 60.0
_STABLE_CONNECTION_SECONDS = 60.0
_NULL = "\x00"


def _resolve_api_version_prefix() -> str:
    """Prefix on the /app SUBSCRIBE destination selecting fm-server's
    WS API version. Empty string -> V0 (/app/marketplaces/{id});
    "/v1" -> V1 (/app/v1/marketplaces/{id}). V1 omits the bulk
    ORDERS-UPDATE snapshot on subscribe, keeping inbound frames small.
    V1 is the default; override with FM_WS_API_VERSION=v0 if talking
    to an old fm-server that doesn't speak V1.

    NB: V1 SUBSCRIBE delivers an empty ORDERS-UPDATE; consumers that
    need the active book at startup should fetch it via REST
    (GET /api/v1/marketplaces/{id}/orders/active) and reconcile
    against incoming deltas using the seq header.
    """
    v = os.environ.get("FM_WS_API_VERSION", "v1").strip().lower()
    if v == "v0":
        return ""
    if v == "v1":
        return "/v1"
    raise ValueError(f"FM_WS_API_VERSION must be 'v0' or 'v1', got: {v}")


_API_VERSION_PREFIX = _resolve_api_version_prefix()


# ---------------------------------------------------------------------------
# STOMP frame codec
# ---------------------------------------------------------------------------

@dataclass
class StompFrame:
    command: str = ""
    headers: dict[str, str] = field(default_factory=dict)
    body: str = ""


def _encode_frame(frame: StompFrame) -> str:
    lines = [frame.command]
    for k, v in frame.headers.items():
        lines.append(f"{k}:{v}")
    lines.append("")
    lines.append(frame.body)
    return "\n".join(lines) + _NULL


def _text(raw: str | bytes) -> str:
    """What the socket read, as text: STOMP may arrive in a binary message, and
    one that is not UTF-8 is left for the frame reader to find unreadable."""
    return raw.decode("utf-8", errors="replace") if isinstance(raw, bytes) else raw


def _decode_frame(raw: str) -> StompFrame:
    # Strip trailing NUL and whitespace
    raw = raw.rstrip(_NULL)

    # Split command + headers from body at the first blank line
    header_end = raw.find("\n\n")
    if header_end < 0:
        # No body
        header_section = raw
        body = ""
    else:
        header_section = raw[:header_end]
        body = raw[header_end + 2:]

    lines = header_section.split("\n")
    command = lines[0] if lines else ""
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k] = v

    return StompFrame(command=command, headers=headers, body=body)


# ---------------------------------------------------------------------------
# Error / transport event types put onto the queue
# ---------------------------------------------------------------------------

def _reconnect_pause(failures: int, draw: Callable[[float, float], float] | None = None,
                     most: float = _RECONNECT_MAX_PAUSE_SECONDS) -> float:
    """The wait before the next attempt, after *failures* in a row (one or more), at *most* seconds."""
    ceiling = min(most,
                  _RECONNECT_FIRST_PAUSE_SECONDS * 2 ** min(failures - 1, 16))
    return (draw or random.uniform)(ceiling / 2, ceiling)


def _is_auth_refusal(failure: BaseException) -> bool:
    """Whether the handshake was refused for who we are, not for what the
    network did.

    ``websockets`` raises :class:`InvalidStatus` carrying the response, so the
    status is read off that rather than out of a message the library owns. 403
    counts too: a token that is valid but not permitted here will not become
    permitted by being presented again.
    """
    cause: BaseException | None = failure
    seen: set[int] = set()
    while cause is not None and id(cause) not in seen:
        seen.add(id(cause))
        response = getattr(cause, "response", None)
        status = getattr(response, "status_code", None)
        if status in (401, 403):
            return True
        cause = cause.__cause__ or cause.__context__
    return False


@dataclass
class StreamDropped:
    """The stream dropped.

    :attr:`permanent` says what happens next. False: the listener is restoring
    it, and a :class:`StreamReconnected` follows when it has. True: it has given
    up, its token refused twice, and nothing more will arrive.
    """

    exception: BaseException
    permanent: bool


@dataclass
class FrameUnreadable:
    command: str
    headers: dict[str, str]
    body: str
    exception: BaseException


@dataclass
class StreamReconnected:
    """The stream is back.

    Put on the queue once the transport has re-established itself after a
    :class:`StreamDropped`. A consumer's state is stale until it reseeds:
    whatever happened while the socket was down was not delivered.

    Carries the marketplace because one client can hold several
    subscriptions, and "we are back" does not say which desk to reseed.
    """

    marketplace_id: int


# Sentinel for "no seq header" — see OrdersUpdate.seq docstring.
NO_SEQ = -1


@dataclass
class OrdersUpdate:
    """One ORDERS-UPDATE delta from the WS stream, carrying the parsed
    order list plus the per-marketplace ``seq`` header fm-server stamps
    each frame with (commit c6eea6eca).

    Consumers reconcile this against a REST :class:`Snapshot`: apply
    deltas whose :attr:`seq` is greater than the snapshot's
    ``as_of_seq`` and skip those whose seq is less than or equal.

    :attr:`seq` is :data:`NO_SEQ` when the server didn't stamp the
    header (older fm-server).
    """

    orders: list[Order]
    seq: int


@dataclass
class OrderAccepted:
    """An order sent over the socket was already accepted: the answer to a
    resend of a submission fm-server holds, carrying the order it made then.

    A first submission is not answered this way. Its acceptance is the
    ORDERS-UPDATE fan-out, whose order carries the submission id; a resend
    makes no order, so it is in no fan-out, and this is its answer.
    """

    submission_id: str | None
    order: Order


@dataclass
class OrderRejected:
    """An order sent over the socket was refused, or its acceptance could not be
    read, when *error* is the :class:`~fm.exceptions.ApiError` REST raises for an
    answer it cannot read and the order may have been placed.

    *error* is what REST raises for the same refusal, built from the same
    failure body, so a caller handles a refused order one way whichever
    route it took.
    """

    submission_id: str | None
    error: Exception


# ---------------------------------------------------------------------------
# Event parsing — mirrors Java EventParser.getPayloadType()
# ---------------------------------------------------------------------------

_MESSAGE_TYPE = "message-type"
_SEQ_HEADER   = "seq"
# fm-server's name for the submission an ORDER-ACCEPTED or ORDER-REJECTED answers.
_SUBMISSION_ID_HEADER = "submission-id"
# fm-server's mark on one chunk of a history: ``<i>/<n>``, 1-based.
_HISTORY_HEADER = "history"


def _json_or_none(body: str) -> Any:
    """A refusal's body: one that is not JSON is still a refusal, and its text says what it can."""
    try:
        return json.loads(body) if body else None
    except ValueError:
        return None


def _unreadable_acceptance(frame: StompFrame, cause: Exception) -> "OrderRejected | None":
    """What answers an order whose acceptance cannot be read; None if this frame is not one.

    Nothing else would. The broadcast may never name it, so it waited for as long
    as the stream stayed up. The order may well have been placed, which is why
    the message says so: this is the socket's form of REST's unreadable answer.
    """
    submission_id = frame.headers.get(_SUBMISSION_ID_HEADER)
    if frame.headers.get(_MESSAGE_TYPE) != "ORDER-ACCEPTED" or submission_id is None:
        return None
    error = ApiError(f"The answer to order {submission_id} could not be read; it may have been placed")
    error.__cause__ = cause
    return OrderRejected(submission_id=submission_id, error=error)


def _parse_event(frame: StompFrame, log: "logging.Logger | logging.LoggerAdapter[Any]" = log) -> object | None:
    msg_type = frame.headers.get(_MESSAGE_TYPE)
    if msg_type is None:
        log.warning("Unresolved payload type, headers: %s", frame.headers)
        return None

    # A body that is not JSON raises, and the receive loop reports the frame
    # as unreadable -- as Java always has -- instead of it vanishing here.
    data: Any = _json_or_none(frame.body) if msg_type == "ORDER-REJECTED" else (
        json.loads(frame.body) if frame.body else None)

    match msg_type:
        case "VERSION":
            return _parse_version(data)
        case "SESSION-LIST":
            return _parse_session_list(data)
        case "SESSION-UPDATE":
            return _parse_session(data)
        case "HOLDING-UPDATE":
            return _parse_holding(data)
        case "ORDERS-UPDATE":
            return OrdersUpdate(
                orders=_parse_orders(data),
                seq=_parse_seq(frame.headers.get(_SEQ_HEADER)),
            )
        case "CALL-UPDATE":
            # A call of a call-auction market; its trades come as an
            # ORDERS-UPDATE of their own.
            return _parse_market_call(data)
        case "ORDER-ACCEPTED":
            return OrderAccepted(submission_id=frame.headers.get(_SUBMISSION_ID_HEADER),
                                 order=_parse_order(data))
        case "ORDER-REJECTED":
            return OrderRejected(submission_id=frame.headers.get(_SUBMISSION_ID_HEADER),
                                 error=_refusal(data, frame.body))
        case "CALL-INDICATIVE":
            # What an indicative call market would clear at now; delivered as
            # sent, so a caller keeps the highest seq it has seen.
            return _parse_call_indicative(data)
        case "MARKET-CURVE":
            # Where an LMSR market is on its curve, after each batch that
            # moved it; delivered as sent, so a caller keeps the highest seq.
            return _parse_market_curve(data)
        case _:
            log.warning("Unknown message-type: %s", msg_type)
            return None


def _parse_seq(value: str | None) -> int:
    """Parse the per-frame ``seq`` STOMP header; falls back to
    :data:`NO_SEQ` on absent or malformed values.
    """
    if value is None:
        return NO_SEQ
    try:
        return int(value)
    except ValueError:
        return NO_SEQ


def _refusal(data: Any, body: str) -> Exception:
    """The exception REST raises for this failure body.

    The body names its status as an HTTP status name (``BAD_REQUEST``), where
    REST has the code on the response; a name this client does not know is
    read as a bad request, which is what a refused order is.
    """
    from .client import _refused
    name = data.get("status") if isinstance(data, dict) else None
    try:
        status = HTTPStatus[name].value if isinstance(name, str) else HTTPStatus.BAD_REQUEST.value
    except KeyError:
        status = HTTPStatus.BAD_REQUEST.value
    return _refused(status, body)


def _parse_version(data: Any) -> Version:
    if isinstance(data, dict):
        return Version(version=data.get("version", 0))
    return Version(version=int(data) if data else 0)


def _parse_session(data: dict[str, Any]) -> Session:
    from .client import _parse_session as _client_parse_session
    return _client_parse_session(data)


def _parse_session_list(data: Any) -> list[Session]:
    if isinstance(data, list):
        return [_parse_session(s) for s in data]
    return []


def _parse_holding(data: dict[str, Any]) -> Holding:
    from .client import _parse_holding as _client_parse_holding
    return _client_parse_holding(data)


def _parse_call_indicative(data: dict[str, Any]) -> CallIndicative:
    from .client import _parse_call_indicative as _client_parse_call_indicative
    return _client_parse_call_indicative(data)


def _parse_market_curve(data: dict[str, Any]) -> MarketCurve:
    from .client import _parse_market_curve as _client_parse_market_curve
    return _client_parse_market_curve(data)


def _parse_market_call(data: dict[str, Any]) -> MarketCall:
    from .client import _parse_market_call as _client_parse_market_call
    return _client_parse_market_call(data)


def _parse_order(data: dict[str, Any]) -> Order:
    from .client import _parse_order as _client_parse_order
    return _client_parse_order(data)


def _parse_orders(data: Any) -> list[Order]:
    if isinstance(data, list):
        return [_parse_order(o) for o in data]
    return []


class _History:
    """Reassembles a history fm-server sends in chunks.

    fm-server sends a history subscribe's orders as one or more ORDERS-UPDATE
    frames of at most 1 MB, each marked ``history: <i>/<n>`` and all with the
    same ``seq``. The caller is promised the history as one update, so chunks
    1 to n-1 are held and the n-th delivers them all, in the order sent. A
    frame with no mark -- every delta, and the whole history from an
    fm-server older than the chunking -- passes through as it came.

    One per socket: a drop mid-history leaves the part received behind with
    the dead socket, and the reconnect brings the whole history again.
    """

    def __init__(self) -> None:
        self._orders: list[Order] | None = None
        self._received = 0
        self._total = 0
        self._seq = NO_SEQ

    def add(self, update: OrdersUpdate, mark: str | None) -> OrdersUpdate | None:
        """The update to deliver for this frame, or None while chunks are
        still to come. Raises ValueError for a mark that is not ``<i>/<n>``
        or a chunk out of turn, discarding the part held."""
        if mark is None:
            return update
        try:
            i_text, n_text = mark.split("/")
            i, n = int(i_text), int(n_text)
        except ValueError:
            i = n = 0
        if not 1 <= i <= n:
            self._discard()
            raise ValueError(f"history: {mark} is not <i>/<n>")
        if i == 1:
            self._orders, self._total, self._seq = [], n, update.seq
        elif self._orders is None or i != self._received + 1 or n != self._total or update.seq != self._seq:
            self._discard()
            raise ValueError(f"history chunk {mark} (seq {update.seq}) out of turn; "
                             "the part of the history received is discarded")
        self._orders.extend(update.orders)
        self._received = i
        if i < n:
            return None
        orders = self._orders
        self._discard()
        return OrdersUpdate(orders=orders, seq=update.seq)

    def _discard(self) -> None:
        self._orders = None
        self._received = self._total = 0
        self._seq = NO_SEQ


# ---------------------------------------------------------------------------
# EventListener — background thread that manages WS + STOMP
# ---------------------------------------------------------------------------

class EventListener:
    """Manages a STOMP-over-WebSocket connection and pushes typed events
    into a :class:`queue.Queue`.

    This mirrors the Java ``Flexemarkets.listen()`` + ``EventParser``
    combination.
    """

    def __init__(
        self,
        ws_url: str,
        bearer_token: str | Callable[[], str],
        marketplace_id: int,
        event_queue: queue.Queue[object],
        client_description: str = "Unspecified client",
        renew: Callable[[str], bool] | None = None,
        history: bool = False,
        reconnect_max_seconds: float = _RECONNECT_MAX_PAUSE_SECONDS,
        logger: "logging.Logger | logging.LoggerAdapter[Any] | None" = None,
    ):
        self._ws_url = ws_url
        # The client's logger when it was given one, else this module's.
        self._log = logger or log
        # The V0 subscribe, whose first ORDERS-UPDATE is the session's whole
        # history; see Flexemarkets.subscribe.
        self._app_prefix = "" if history else _API_VERSION_PREFIX
        # A callable reads the client's current token on every connect, so a
        # reconnect after the client renewed its sign-in presents the new one.
        self._bearer_token = bearer_token
        # Given the token this stream's refused connect presented -- the same
        # check the client's requests make, so a token another caller has just
        # renewed is not renewed twice.
        self._renew = renew
        self._presented = ""
        self._marketplace_id = marketplace_id
        self._queue = event_queue
        self._client_description = client_description

        self._ws: ws_sync.ClientConnection | None = None
        self._thread: threading.Thread | None = None
        self._closed = False
        self._subscription_counter = 0
        self._reconnecting = threading.Lock()
        # A socket that dropped while a reconnect held _reconnecting. If it is
        # the one that reconnect opened, the drop is a new outage, restored
        # once the reconnect lets go; if it is the one being replaced, it is
        # the same outage and is let be. _late_drop makes taking it one step.
        self._dropped_while_reconnecting: object | None = None
        self._late_drop = threading.Lock()
        # Attempts that have failed in a row, and when the socket last opened:
        # together they pace reconnect().
        self._failures = 0
        self._connected_at: float | None = None
        # The longest wait between attempts: a minute for a subscription; less
        # for a socket orders are waiting on (order_stream.RECONNECT_MAX_SECONDS).
        self._reconnect_max_seconds = reconnect_max_seconds

        # Sends the heartbeats this client promises.
        #
        # IT PROMISED THEM AND NEVER SENT ONE. The CONNECT frame has always
        # carried heart-beat:30000,30000 -- "I will send every 30s, send me
        # one every 30s" -- and nothing here wrote to the socket again except
        # SUBSCRIBE. The websockets library's own 20s ping kept the connection
        # off Heroku's idle timer, so nothing broke visibly; but the
        # advertisement was still a claim this client could not back, and a
        # ping is not a STOMP heartbeat. Java fixed this first; Python and
        # TypeScript advertised the same thing and were left behind.
        #
        # A daemon thread, so it can never hold the interpreter open.
        self._heartbeat_stop = threading.Event()
        self._heartbeat_thread: threading.Thread | None = None

    # -- public API --------------------------------------------------------

    def start(self) -> None:
        """Connect and begin receiving events in a background thread.

        Raises :class:`~fm.exceptions.ConnectionFailedError` if it cannot, with
        what went wrong as its ``__cause__``, and lets go of the socket.
        """
        try:
            self._ws = self._connect()
            self._stomp_connect()
            self._subscribe()
        except Exception as exc:
            self._disconnect()
            if isinstance(exc, FlexemarketsError):
                raise
            raise ConnectionFailedError(f"The event stream could not connect: {exc}") from exc
        self._start_heartbeats()
        self._connected_at = time.monotonic()

        self._thread = threading.Thread(
            target=self._receive_loop,
            name="fm-ws-events",
            daemon=True,
        )
        self._thread.start()

    def _on_stream_dropped(self, exc: BaseException, ws: object | None = None) -> None:
        """React to a dropped stream by restoring it, off the receive thread.

        The receive loop is dead by the time this runs and reconnect() sleeps
        between attempts, so the work goes to its own thread. On success a
        :class:`StreamReconnected` goes onto the queue so consumers know their state
        needs reseeding -- matching Java, where the subscription has always
        restored itself rather than leaving the caller to notice.

        The lock is what makes a burst of errors from a dying socket one
        outage instead of five reconnects; Java uses compareAndSet on a flag
        for the same reason.
        """
        if self._closed:
            return
        self._queue.put(StreamDropped(exception=exc, permanent=False))
        self._restore_in_background(ws if ws is not None else self._ws)

    def _restore_in_background(self, dropped: object | None) -> None:
        """The reconnect for a drop of ``dropped``, unless one is under way."""
        if not self._reconnecting.acquire(blocking=False):
            self._dropped_while_reconnecting = dropped
            # The reconnect may have let go, and looked, since the refusal.
            self._take_up_late_drop()
            return
        opened = self._connected_at
        if opened is not None and time.monotonic() - opened < _STABLE_CONNECTION_SECONDS:
            self._failures += 1
        else:
            self._failures = 0

        def _restore() -> None:
            try:
                self.reconnect()
                if not self._closed:
                    self._queue.put(StreamReconnected(marketplace_id=self._marketplace_id))
            finally:
                self._reconnecting.release()
                # The socket this reconnect opened may already have fallen. A
                # drop after the release starts its own reconnect; one before
                # it was refused, and is taken up here.
                self._take_up_late_drop()

        threading.Thread(target=_restore, name="fm-ws-reconnect", daemon=True).start()

    def _take_up_late_drop(self) -> None:
        """Restore a drop refused while a reconnect held the lock, once none
        does -- if it was of the socket now in use. Both the reconnect letting
        go and the refused drop call this, since either can be the last to
        look; _late_drop leaves the drop to exactly one of them."""
        if self._reconnecting.locked():
            return
        with self._late_drop:
            late, self._dropped_while_reconnecting = self._dropped_while_reconnecting, None
        if late is not None and late is self._ws:
            self._restore_in_background(late)

    def reconnect(self) -> None:
        """Reconnect after a transport error.  Blocks until connected.

        Paced by the failures before it (see _RECONNECT_FIRST_PAUSE_SECONDS):
        at once after a stream that had held, later and later after attempts
        that failed or connections that fell straight away.
        """
        renewed = False
        while not self._closed:
            if self._failures:
                time.sleep(_reconnect_pause(self._failures, most=self._reconnect_max_seconds))
                if self._closed:
                    return
            try:
                self._disconnect()
                self._ws = self._connect()
                self._stomp_connect()
                self._subscribe()
                self._start_heartbeats()
                self._connected_at = time.monotonic()

                self._thread = threading.Thread(
                    target=self._receive_loop,
                    name="fm-ws-events",
                    daemon=True,
                )
                self._thread.start()
                return
            except Exception as exc:
                # A REJECTED TOKEN IS NOT A BLIP, and retrying it is not
                # patience -- it is a client hammering a server that has
                # already given its final answer. Measured 2026-09-03: one NAT
                # gateway produced 11,918 handshake 401s in two hours, about
                # 100 a minute, against 360 successful connections from every
                # other client combined. Nothing told the operator their token
                # had expired; the loop simply ran.
                #
                # So an auth refusal ends the stream and says why, and every
                # other failure keeps the existing retry: a server restart or a
                # network drop IS a blip, and recovering from it is what this
                # loop is for.
                # Except once: a client that holds credentials signs in again
                # -- the 24-hour token ran out under a long-running robot --
                # and the next attempt presents the new token. A second
                # refusal is final, as before.
                if _is_auth_refusal(exc) and not renewed and self._renew is not None and self._renew(self._presented):
                    renewed = True
                    continue
                if _is_auth_refusal(exc):
                    self._closed = True
                    self._queue.put(StreamDropped(exception=PermissionError(
                        "WebSocket refused: the token was rejected. It has expired "
                        "or was signed for another server; reconnecting cannot fix it."
                    ), permanent=True))
                    return
                self._failures += 1

    def send(self, destination: str, body: str) -> None:
        """Send *body*, JSON, to an ``/app`` *destination* on this connection.

        Safe from any thread: the socket serialises whole messages, as it
        already does for the heartbeats sent beside the receive loop. Raises
        :class:`~fm.exceptions.ConnectionFailedError` while there is no
        connection to send on -- before :meth:`start`, after :meth:`close`,
        or between a drop and the reconnect -- and when the send itself fails.
        """
        ws = self._ws
        if self._closed or ws is None:
            raise ConnectionFailedError("The event stream is not connected.")
        frame = StompFrame(command="SEND", headers={
            "destination": destination,
            "content-type": "application/json",
            "content-length": str(len(body.encode())),
        }, body=body)
        try:
            ws.send(_encode_frame(frame))
        except Exception as exc:
            raise ConnectionFailedError(f"The event stream could not send: {exc}") from exc

    def close(self) -> None:
        """Disconnect and stop the background thread."""
        if self._closed:
            return
        self._closed = True
        self._stop_heartbeats()
        self._disconnect()

    def _start_heartbeats(self) -> None:
        """Send a bare EOL every :data:`_HEARTBEAT_INTERVAL_SECONDS`.

        A newline on its own is what STOMP 1.2 defines a heartbeat to be, so
        the server reads it as one and nothing else parses it as a frame.
        """
        self._stop_heartbeats()
        self._heartbeat_stop = threading.Event()

        def _beat() -> None:
            while not self._heartbeat_stop.wait(_HEARTBEAT_INTERVAL_SECONDS):
                ws = self._ws
                if self._closed or ws is None:
                    return
                try:
                    ws.send("\n")
                except Exception:  # a dead socket is the receive loop's problem
                    return

        self._heartbeat_thread = threading.Thread(
            target=_beat, name="fm-sdk-stomp-heartbeat", daemon=True
        )
        self._heartbeat_thread.start()

    def _stop_heartbeats(self) -> None:
        self._heartbeat_stop.set()
        self._heartbeat_thread = None

    # -- WebSocket connection ----------------------------------------------

    def _present(self) -> str:
        """The token to present on this connect, kept as the one presented."""
        self._presented = self._bearer_token() if callable(self._bearer_token) else self._bearer_token
        return self._presented

    def _connect(self) -> ws_sync.ClientConnection:
        # Entered, not used as returned. websockets 17.1 deprecated using
        # connect()'s return value directly -- it still connects, but warns on
        # the first send -- and its future default returns a connector that
        # has not connected at all. Entering it connects on every version this
        # SDK accepts (>=13: there connect() returns the connection, whose
        # __enter__ is itself). The connection is closed by _disconnect, as
        # before, rather than by a with-block: it outlives this call.
        return ws_sync.connect(
            self._ws_url,
            additional_headers={
                "Authorization": self._present(),
            },
            subprotocols=[Subprotocol("v12.stomp"), Subprotocol("v11.stomp"), Subprotocol("v10.stomp")],
            max_size=_INBOUND_MESSAGE_SIZE,
            close_timeout=_CLOSE_GRACE_SECONDS,
        ).__enter__()

    def _disconnect(self) -> None:
        # Detached before it is closed, so the receive loop reading it -- which
        # fails when it closes -- can tell this client's own close from a drop.
        ws, self._ws = self._ws, None
        if ws is not None:
            try:
                ws.close()
            except Exception:
                pass

    # -- STOMP framing -----------------------------------------------------

    def _next_id(self) -> str:
        self._subscription_counter += 1
        return f"sub-{self._subscription_counter}"

    def _stomp_connect(self) -> None:
        frame = StompFrame(
            command="CONNECT",
            headers={
                "accept-version": "1.2,1.1,1.0",
                "heart-beat": f"{_HEARTBEAT_MS},{_HEARTBEAT_MS}",
                "agent-description": self._client_description,
                "marketplace-id": str(self._marketplace_id),
            },
        )
        self._ws.send(_encode_frame(frame))  # type: ignore[union-attr]

        # Wait for CONNECTED: what else comes first, a heartbeat, is not it. An
        # ERROR is the server's refusal, and subscribing on anyway read nothing
        # from then on.
        deadline = time.monotonic() + _CONNECTED_TIMEOUT_SECONDS
        while True:
            try:
                raw = _text(self._ws.recv(timeout=max(0.0, deadline - time.monotonic())))  # type: ignore[union-attr]
            except TimeoutError:
                raise ConnectionFailedError("STOMP CONNECTED frame not received within timeout") from None
            reply = _decode_frame(raw)
            if reply.command == "CONNECTED":
                return
            if reply.command == "ERROR":
                raise ConnectionFailedError(
                    f"STOMP CONNECT refused: {reply.headers.get('message') or reply.body}")

    def _subscribe(self) -> None:
        # fm-server publishes broadcasts on the V0 destination paths
        # (/topic/marketplaces/{id}, /user/queue/marketplaces/{id}) for
        # both V0 and V1 clients — only the @SubscribeMapping gating
        # the initial snapshot lives at the /v1 prefix. So pub/sub
        # subscriptions stay on V0 paths regardless of the chosen
        # api-version; only the /app destination flips. Mirrors
        # fm-ui's web-socket.service.ts and the Java/TS SDKs.
        resource = f"/marketplaces/{self._marketplace_id}"
        for dest in (
            f"/user/queue{resource}",
            f"/topic{resource}",
            f"/app{self._app_prefix}{resource}",
        ):
            frame = StompFrame(
                command="SUBSCRIBE",
                headers={
                    "id": self._next_id(),
                    "destination": dest,
                },
            )
            self._ws.send(_encode_frame(frame))  # type: ignore[union-attr]

    # -- receive loop (background thread) ----------------------------------

    def _receive_loop(self) -> None:
        # The socket this loop was started for. A reconnect the caller asks for
        # closes it under this loop, which then fails; that is not a drop, and
        # reporting one queued a StreamDropped and a second reconnect that tore
        # down the socket just opened (as Java's c981b65 found).
        ws = self._ws
        # Chunks of a history arrive on this socket; a drop takes the part
        # received with it.
        history = _History()
        try:
            while not self._closed:
                try:
                    raw = _text(ws.recv(timeout=_HEARTBEAT_MS / 1000 * 2))  # type: ignore[union-attr]
                except TimeoutError:
                    continue

                if not raw or raw == "\n":
                    # STOMP heartbeat
                    continue

                frame = _decode_frame(raw)

                if frame.command == "MESSAGE":
                    # A frame that cannot be read is reported and the next one
                    # read. It used to raise out of this loop, which treats
                    # anything that escapes as a dead stream: StreamDropped, a
                    # full reconnect and a desk reseed, over one bad frame that
                    # reconnecting cannot fix. Java reports it and carries on.
                    try:
                        event = _parse_event(frame, self._log)
                        if isinstance(event, OrdersUpdate):
                            event = history.add(event, frame.headers.get(_HISTORY_HEADER))
                    except Exception as exc:
                        self._queue.put(FrameUnreadable(
                            command=frame.command, headers=frame.headers,
                            body=frame.body, exception=exc))
                        answer = _unreadable_acceptance(frame, exc)
                        if answer is not None:
                            self._queue.put(answer)
                        continue
                    if event is not None:
                        self._queue.put(event)
                elif frame.command == "ERROR":
                    self._queue.put(
                        FrameUnreadable(
                            command=frame.command,
                            headers=frame.headers,
                            body=frame.body,
                            exception=RuntimeError(frame.headers.get("message", "STOMP ERROR")),
                        )
                    )
                # Ignore RECEIPT, CONNECTED, heartbeats, etc.

        except Exception as exc:
            if ws is self._ws:
                self._on_stream_dropped(exc, ws)
