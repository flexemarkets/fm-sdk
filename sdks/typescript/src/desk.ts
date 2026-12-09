/**
 * Desk — always-current state for a single marketplace, hiding
 * transport details (WebSocket subscribe, snapshot+delta
 * reconciliation, sequence-gap recovery, reconnect) behind a small
 * read-side surface. Mirrors the Java + Python SDKs; same staged
 * roadmap. See project_fm_sdk_canonical_client.
 *
 * Phase 1 scope: API surface + skeleton that delegates to the
 * existing listen() / callback pipe. No reconciliation, no
 * snapshot seed, no sharing, no reconnect — those land in Phase 2.
 */

import { ApiError, OrderRefusedLocallyError, type Flexemarkets } from "./client.js";
import { Book, BookIndex } from "./orderbook.js";
import { TapeIndex, type Trade, type Tape } from "./trades.js";
import { NO_SEQ, type EventListener, type FmEvent, type OrdersUpdate, type FrameUnreadable, type StreamReconnected, type StreamDropped } from "./stomp.js";
import { getSecurity, type Holding, type Market, type Order, type Session } from "./types.js";

/**
 * Handle returned by `Desk.on*` listener registrations. Call
 * to unregister. Idempotent — multiple calls are no-ops.
 */
export type Subscription = () => void;

/**
 * Fires when Desk detects a sequence-gap in the ORDERS-UPDATE
 * WS stream — one or more frames were dropped between client and
 * fm-server. After a gap, Desk re-runs the REST snapshot
 * recovery flow before applying further deltas; the gap event is the
 * signal callers can wire into their own observability stack instead
 * of relying on the SDK's default warning (see `Logger`).
 */
export interface GapEvent {
  readonly marketplaceId: number;
  readonly expectedSeq: number;
  readonly receivedSeq: number;
}

/**
 * Fires when a Desk is left stale, and when it stops being: after a
 * reconnect, whether its reseed worked or not; after a sequence gap, when its
 * reseed fails and so when a later one ends that. A gap that reseeds first time
 * is only a {@link GapEvent}. Until one says `success`, the books are as they
 * stood before whatever was missed.
 */
export interface DeskRecovery {
  readonly marketplaceId: number;
  readonly success: boolean;
  readonly reason: string | null;
}

export interface Desk {
  /** The marketplace this desk tracks. */
  readonly marketplaceId: number;

  /** Markets in this marketplace, captured when the desk was opened. */
  readonly markets: Market[];

  /**
   * Always-current order book for `marketId`. Reads are atomic; a
   * caller never sees a half-applied delta. Returns null if
   * `marketId` isn't in this marketplace.
   */
  book(marketId: number): Book | null;

  /**
   * Always-current trade tape for `marketId`, most recent last. Returns null
   * if `marketId` isn't in this marketplace.
   *
   * Maintained alongside {@link book}: seeded from the server's recent
   * trades when the desk opens, then kept current from the same delta stream.
   * Each `Trade` on it carries both sides of its match — the resting
   * order that was taken and the aggressor that took it.
   */
  tape(marketId: number): Tape | null;

  /**
   * Every book this desk keeps, one per market.
   *
   * The whole-marketplace read that {@link book} answers one market at a time.
   * A caller scanning for the best opportunity across markets wants this
   * rather than {@link markets} zipped against {@link book}.
   */
  books(): Book[];

  /** Every tape this desk keeps, one per market. */
  tapes(): Tape[];

  /**
   * Most-recent session update observed. Null until the first
   * SESSION-UPDATE frame lands.
   */
  session(): Session | null;

  /**
   * The caller's holding for this marketplace. Null until the first
   * HOLDING-UPDATE frame lands.
   */
  holding(): Holding | null;

  /** Register a handler for session-state changes. */
  onSessionChange(handler: (s: Session) => void): Subscription;

  /**
   * Register a handler that fires when the order book for
   * `marketId` changes. The handler receives the post-update book.
   */
  onBookChange(marketId: number, handler: (b: Book) => void): Subscription;

  /**
   * Register a handler that fires for each trade on `marketId`.
   *
   * The missing member of the family {@link onBookChange} and
   * {@link onSessionChange} belong to. Without it, "tell me when a trade
   * happens" is asked as "tell me when the book changed, then let me look" —
   * which answers a different question, since a book changes on every resting
   * order and most changes are not trades.
   *
   * Fires **once per trade**, oldest first, rather than coalescing a batch the
   * way {@link onBookChange} does. A trade is a discrete event with its own
   * price and counterparties; collapsing two into one callback would lose one.
   *
   * Live deltas only. A gap or a reconnect re-seeds the tape from the server's
   * snapshot, and those trades do not fire here — they are not new, they are
   * what was missed. {@link onGap} and {@link onRecovery} are how a caller
   * learns that happened.
   */
  onTrade(marketId: number, handler: (t: Trade) => void): Subscription;

  /** Register a handler for the caller's holding changes. */
  onHoldingChange(handler: (h: Holding) => void): Subscription;

  /**
   * Register a handler that fires when Desk detects a gap in
   * the ORDERS-UPDATE seq stream. Use this to wire your own
   * telemetry — by default the SDK writes a warning to its `Logger` but
   * otherwise hides the recovery flow.
   */
  onGap(handler: (event: GapEvent) => void): Subscription;

  /**
   * Register a handler that fires after the SDK reacts to a
   * transport error — either when reconnect + resnapshot have
   * completed, or when the attempt has failed and the desk is left
   * stale.
   */
  onRecovery(handler: (event: DeskRecovery) => void): Subscription;

  /**
   * Register a handler that fires each time the stream drops, while the books
   * stop updating.
   *
   * `permanent` on the event says what happens next. False: the stream is being
   * restored, and {@link onRecovery} fires once the desk has reseeded. True: it
   * has given up, its token refused twice. The books stay as they are and will
   * not update again; what to do about it is the caller's, and a new desk is
   * what starts over. A handler registered after that hears of it at once,
   * before this returns: a desk is shared, so a robot can open one whose stream
   * ended long ago.
   */
  onStreamDropped(handler: (event: StreamDropped) => void): Subscription;

  /** Submit a limit order on this marketplace. */
  submitLimit(marketId: number, side: string, units: number, price: number): Promise<Order>;

  /** Cancel a previously-submitted order. */
  submitCancel(marketId: number, originalId: number): Promise<Order>;

  /**
   * Release the WS subscription and any reader-side handles. After
   * close, accessors throw and new handler registrations are
   * rejected. Idempotent.
   */
  close(): void;
}

/** Trades each tape keeps; the seed asks each market for two legs a trade. */
/**
 * How long after a reseed fails before a frame may ask for another. Each frame
 * past the gap reads as one, and a busy market sends many a second, to a server
 * that has just shown it cannot answer the read. Chosen, not measured.
 */
export const RESEED_RETRY_MS = 5_000;

/** The wait in force: {@link RESEED_RETRY_MS}, unless a test has changed it. */
export const reseedRetry = { ms: RESEED_RETRY_MS };

const TAPE_CAPACITY = 100;

export class DefaultDesk implements Desk {
  readonly marketplaceId: number;
  readonly markets: Market[];

  private readonly _flexemarkets: Flexemarkets;
  private readonly _books: BookIndex;
  private readonly _trades: TapeIndex;
  private _events: EventListener | null = null;
  private _session: Session | null = null;
  /**
   * The session -- by its original id -- whose orders the books hold, and
   * whether it has closed. A close leaves its resting orders where they are,
   * still listed as active, and nothing on the stream removes them: a book
   * holds the current session's orders while it is OPEN or PAUSED.
   */
  private _run: number | null = null;
  private _runClosed = false;
  private _holding: Holding | null = null;

  private readonly _sessionHandlers: Array<(s: Session) => void> = [];
  private readonly _holdingHandlers: Array<(h: Holding) => void> = [];
  private readonly _bookHandlers: Array<{ marketId: number; handler: (b: Book) => void }> = [];
  private readonly _tradeHandlers: Array<{ marketId: number; handler: (t: Trade) => void }> = [];
  private readonly _gapHandlers: Array<(e: GapEvent) => void> = [];
  private readonly _reconnectHandlers: Array<(e: DeskRecovery) => void> = [];
  private readonly _streamDroppedHandlers: Array<(e: StreamDropped) => void> = [];
  /** The drop that ended the stream, once one has. */
  private _streamLost: StreamDropped | null = null;

  private _closed = false;

  /**
   * Highest ORDERS-UPDATE seq this desk has applied so far. Deltas
   * with `seq <= _lastAppliedSeq` are skipped — they've already been
   * folded into the local state via the initial REST snapshot or a
   * previously-applied delta. Initial value comes from the snapshot's
   * `asOfSeq`; `NO_SEQ` disables filtering (older fm-server).
   */
  private _lastAppliedSeq: number = NO_SEQ;

  /** A reseed failed and none has worked since; a {@link DeskRecovery} said so. */
  private _stale = false;
  /** When a frame past a gap may next ask for a reseed. */
  private _noReseedBefore = 0;

  static async open(flexemarkets: Flexemarkets, marketplaceId: number): Promise<DefaultDesk> {
    const markets = await flexemarkets.markets(marketplaceId);
    const desk = new DefaultDesk(flexemarkets, marketplaceId, markets);
    // Subscribe WS first (so deltas start buffering on the callback
    // path), then fetch + apply the snapshot, only THEN allow live
    // dispatch. _seedFromSnapshot flips _seedComplete=true atomically
    // with the buffer drain on its synchronous tail.
    //
    // Phase 2d: own the EventListener directly rather than calling
    // flexemarkets.listen() — that would clobber the singleton
    // _eventListener and prevent multiple shared desks from
    // coexisting in one Flexemarkets.
    desk._events = await flexemarkets._connectEvents(marketplaceId, (event) => desk._dispatch(event));
    await desk._seedFromSnapshot();
    return desk;
  }

  private _seedComplete = false;
  private _seedBuffer: OrdersUpdate[] = [];

  // 100 matches the default per-market Tape capacity. Plumb through to
  // desk() later if a caller needs deeper trade scrollback.
  private constructor(flexemarkets: Flexemarkets, marketplaceId: number, markets: Market[]) {
    this._flexemarkets = flexemarkets;
    this.marketplaceId = marketplaceId;
    this.markets = markets;
    this._books = new BookIndex(markets);
    this._trades = new TapeIndex(markets, TAPE_CAPACITY);
  }

  /**
   * Phase 2a snapshot seeding. Fetches the V1 active-orders and
   * recent-trades snapshots, applies them to the local aggregators,
   * and records the `asOfSeq` so subsequent WS deltas can be
   * filtered to avoid double-applying anything the snapshot already
   * reflects.
   *
   * Known race window: a delta whose order persisted between the
   * server's seq capture and its order read can appear both in the
   * snapshot and in a delta with `seq > asOfSeq`, leading to a
   * double-apply. Same caveat as the existing V0 WS snapshot path.
   * Phase 2b (gap recovery + ID-based dedup) closes the window.
   */
  private async _seedFromSnapshot(): Promise<void> {
    const orders = await this._flexemarkets.activeOrders(this.marketplaceId);
    // Market by market, enough legs to fill each tape: read together, a busy
    // market's legs filled the shared 1000 and a quiet market's tape came up
    // empty though it had traded (fm-server#1029).
    const legs: Order[] = [];
    for (const market of this.markets) {
      const read = await this._flexemarkets.recentTrades(this.marketplaceId, 2 * TAPE_CAPACITY, market.id);
      legs.push(...read.body);
    }

    // Clear before reseeding so a resync (Phase 2b) doesn't double-add
    // against existing price levels. Initial seed hits empty books so
    // clear() is a no-op there.
    this._books.clear();
    this._trades.clear();

    try {
      if (orders.body.length > 0) {
        const admitted = this._admit(orders.body);
        if (!this._runClosed) this._books.update(admitted);
      }
      if (legs.length > 0) this._trades.update(this._admit(legs));
    } catch (e) {
      throw new ApiError(`The snapshot could not be applied: ${String(e)}`, { cause: e });
    }

    // Orders and trades flow through the same delta stream, so they share a
    // single seq: the orders snapshot's is the watermark. The trades
    // snapshots are read after it, so a trade made in between is in one of
    // them and again in a delta past the watermark; Tape keeps it once.
    this._lastAppliedSeq = orders.asOfSeq;

    // Flip state and drain in a single synchronous block — no
    // microtask boundary, so no concurrent dispatch can squeeze in
    // between "buffer drained" and "_seedComplete=true" and leave its
    // delta orphaned in the buffer.
    const buffered = this._seedBuffer;
    this._seedBuffer = [];
    this._seedComplete = true;
    this._resyncInFlight = false;
    for (const update of buffered) this._applyOrdersUpdate(update);
  }

  book(marketId: number): Book | null {
    this._ensureOpen();
    return this._books.get(marketId) ?? null;
  }

  tape(marketId: number): Tape | null {
    this._ensureOpen();
    return this._trades.get(marketId);
  }

  books(): Book[] {
    this._ensureOpen();
    return [...this._books.collection()];
  }

  tapes(): Tape[] {
    this._ensureOpen();
    return [...this._trades.collection()];
  }

  session(): Session | null {
    this._ensureOpen();
    return this._session;
  }

  holding(): Holding | null {
    this._ensureOpen();
    return this._holding;
  }

  onSessionChange(handler: (s: Session) => void): Subscription {
    this._ensureOpen();
    this._sessionHandlers.push(handler);
    return () => {
      const i = this._sessionHandlers.indexOf(handler);
      if (i >= 0) this._sessionHandlers.splice(i, 1);
    };
  }

  onTrade(marketId: number, handler: (t: Trade) => void): Subscription {
    this._ensureOpen();
    const entry = { marketId, handler };
    this._tradeHandlers.push(entry);
    return () => {
      const i = this._tradeHandlers.indexOf(entry);
      if (i >= 0) this._tradeHandlers.splice(i, 1);
    };
  }

  onBookChange(marketId: number, handler: (b: Book) => void): Subscription {
    this._ensureOpen();
    const entry = { marketId, handler };
    this._bookHandlers.push(entry);
    return () => {
      const i = this._bookHandlers.indexOf(entry);
      if (i >= 0) this._bookHandlers.splice(i, 1);
    };
  }

  onHoldingChange(handler: (h: Holding) => void): Subscription {
    this._ensureOpen();
    this._holdingHandlers.push(handler);
    return () => {
      const i = this._holdingHandlers.indexOf(handler);
      if (i >= 0) this._holdingHandlers.splice(i, 1);
    };
  }

  onGap(handler: (e: GapEvent) => void): Subscription {
    this._ensureOpen();
    this._gapHandlers.push(handler);
    return () => {
      const i = this._gapHandlers.indexOf(handler);
      if (i >= 0) this._gapHandlers.splice(i, 1);
    };
  }

  onRecovery(handler: (e: DeskRecovery) => void): Subscription {
    this._ensureOpen();
    this._reconnectHandlers.push(handler);
    return () => {
      const i = this._reconnectHandlers.indexOf(handler);
      if (i >= 0) this._reconnectHandlers.splice(i, 1);
    };
  }

  onStreamDropped(handler: (e: StreamDropped) => void): Subscription {
    this._ensureOpen();
    this._streamDroppedHandlers.push(handler);
    if (this._streamLost !== null) this._notify(handler, this._streamLost);
    return () => {
      const i = this._streamDroppedHandlers.indexOf(handler);
      if (i >= 0) this._streamDroppedHandlers.splice(i, 1);
    };
  }

  /**
   * Submit a limit order, unless the desk already knows fm-server would refuse
   * it: a session the desk holds that is not OPEN, or a position in the market
   * whose grant does not allow the side. Those reject with
   * {@link OrderRefusedLocallyError} and are never sent. What the desk does not
   * know -- no session or holding yet, no position in the market -- goes to the
   * server, which has the last word.
   */
  submitLimit(marketId: number, side: string, units: number, price: number, refuseLocally = true): Promise<Order> {
    this._ensureOpen();
    const send = (): Promise<Order> => {
      const refusal = refuseLocally ? this._grantRefusal(marketId, side) : null;
      if (refusal !== null) return Promise.reject(refusal);
      return this._flexemarkets.submitLimit(this.marketplaceId, marketId, side, units, price);
    };
    const closed = refuseLocally ? this._sessionRefusal() : null;
    if (closed === null) return send();
    return this._openedSince().then((open) => (open ? send() : Promise.reject(closed)));
  }

  /** How long one re-read of the session answers for: a refusing robot asks again at most this often. */
  static readonly SESSION_RECHECK_MS = 1000;
  private _sessionRechecked: { at: number; open: boolean } | null = null;

  /**
   * Whether the session has opened although the desk has not heard yet.
   *
   * A robot submitting on a timer right at the open is ahead of the OPEN
   * event, and was refused locally for an order the server would take. So
   * before refusing on a session that is not OPEN, read it once -- at most
   * every second -- and send if it is OPEN now. A read that fails changes
   * nothing: the desk refuses on what it holds, as before.
   */
  private async _openedSince(): Promise<boolean> {
    const now = Date.now();
    const checked = this._sessionRechecked;
    if (checked !== null && now - checked.at < DefaultDesk.SESSION_RECHECK_MS) return checked.open;
    let open: boolean;
    try {
      const fresh = await this._flexemarkets.session(this.marketplaceId);
      open = fresh != null && String(fresh.state).toUpperCase() === "OPEN";
    } catch {
      open = false;
    }
    this._sessionRechecked = { at: now, open };
    return open;
  }

  private _sessionRefusal(): OrderRefusedLocallyError | null {
    const session = this._session;
    if (session !== null && session.state != null && session.state.toUpperCase() !== "OPEN") {
      return new OrderRefusedLocallyError("SESSION_CLOSED",
        `Not sent: session ${session.id} is ${session.state}, not OPEN.`);
    }
    return null;
  }

  private _grantRefusal(marketId: number, side: string): OrderRefusedLocallyError | null {
    const security = this._holding !== null ? getSecurity(this._holding, marketId) : null;
    if (security === null) return null;
    const upper = String(side).toUpperCase();
    const granted = upper === "BUY" ? security.canBuy : upper === "SELL" ? security.canSell : true;
    if (!granted) {
      return new OrderRefusedLocallyError("ORDER_NOT_ALLOWED",
        `Not sent: your holding does not grant ${upper} in market ${marketId}.`);
    }
    return null;
  }

  submitCancel(marketId: number, originalId: number): Promise<Order> {
    this._ensureOpen();
    return this._flexemarkets.submitCancel(this.marketplaceId, marketId, originalId);
  }

  close(): void {
    if (this._closed) return;
    this._closed = true;
    if (this._events !== null) {
      try { this._events.close(); } catch { /* best-effort */ }
      this._events = null;
    }
    // Flexemarkets is owned by the caller; we don't close it. If
    // desk() was the only consumer, the caller can close
    // Flexemarkets themselves.
  }

  private _resyncInFlight = false;

  private _dispatch(event: FmEvent): void {
    if (this._closed) return;
    // FmEvent is a discriminated union.
    if (_isOrdersUpdate(event)) {
      if (!this._seedComplete || this._resyncInFlight) {
        // Buffer until the REST snapshot has landed so we don't
        // apply deltas before the seq watermark is established.
        this._seedBuffer.push(event);
        return;
      }
      // Phase 2b gap detection: a delta with seq > lastAppliedSeq+1
      // means one or more frames were dropped. Refetch the snapshot
      // and let the seq filter skip whatever the new asOfSeq covers.
      if (
        event.seq !== NO_SEQ &&
        this._lastAppliedSeq !== NO_SEQ &&
        event.seq > this._lastAppliedSeq + 1
      ) {
        // Dropped, not applied: the seq has not moved, so the next frame reads
        // as the gap again, and the snapshot that ends it covers both.
        if (Date.now() < this._noReseedBefore) return;
        const expectedSeq = this._lastAppliedSeq + 1;
        this._flexemarkets._logger.warn(
          `[Desk] ORDERS-UPDATE seq gap on marketplace ${this.marketplaceId} ` +
            `— expected ${expectedSeq}, got ${event.seq}; resyncing from snapshot`,
        );
        const gap: GapEvent = {
          marketplaceId: this.marketplaceId,
          expectedSeq,
          receivedSeq: event.seq,
        };
        for (const h of this._gapHandlers) {
          try { h(gap); } catch { /* one bad handler can't stop recovery */ }
        }
        this._seedBuffer.push(event);
        this._resync();
        return;
      }
      this._applyOrdersUpdate(event);
      return;
    }
    if (_isSession(event)) {
      if (this._run !== null && event.original && event.original < this._run) return; // an update of a session the desk has moved past
      this._session = event;
      this._sessionChanged(event);
      for (const h of this._sessionHandlers) this._notify(h, event);
      return;
    }
    if (_isHolding(event)) {
      this._holding = event;
      for (const h of this._holdingHandlers) this._notify(h, event);
      return;
    }
    if (_isStreamDropped(event)) {
      // The subscription restores itself unless the drop is permanent, so
      // there is nothing else to do but say so.
      if (event.permanent) {
        this._streamLost = event;
        this._flexemarkets._logger.error(
          `[Desk] The stream on marketplace ${this.marketplaceId} is lost for good; ` +
            `the books will not update again: ${event.exception.message}`,
        );
      } else {
        this._flexemarkets._logger.warn(
          `[Desk] WS transport error on marketplace ${this.marketplaceId}: ${event.exception.message}`,
        );
      }
      for (const h of [...this._streamDroppedHandlers]) this._notify(h, event);
      return;
    }
    if (_isReconnected(event)) {
      this._reseedAfterReconnect();
      return;
    }
    if (_isFrameUnreadable(event)) {
      // STOMP ERROR / parse failure. Logged for visibility;
      // reconnecting won't help with a malformed frame, so we leave
      // the desk as-is.
      this._flexemarkets._logger.warn(
        `[Desk] WS error on marketplace ${this.marketplaceId}: ${event.command} ${event.body}`,
      );
      return;
    }
    // VERSION, SESSION-LIST — not reflected in the public surface yet.
  }

  /** Read the snapshot again, holding frames meanwhile; a gap, or a frame the book could not apply. */
  private _resync(): void {
    this._resyncInFlight = true;
    this._seedComplete = false;
    // _seedFromSnapshot flips both flags back atomically on its
    // synchronous tail, and _leftStale does if it fails.
    void this._seedFromSnapshot().then(
      () => {
        if (this._stale) this._announceRecovery({ marketplaceId: this.marketplaceId, success: true, reason: null });
      },
      (err) => this._leftStale("Reseed after a gap failed", err),
    );
  }

  /**
   * Re-seed once the transport is back.
   *
   * Reconnecting is not this layer's job -- a `StreamReconnected` only arrives
   * because the listener already restored the subscription. Reseeding is: a
   * reconnect is the largest possible sequence gap, so _seedFromSnapshot()
   * (clear + REST snapshot + reapply + seq watermark) is what converges the
   * state, exactly as it does for a small one.
   */
  private _reseedAfterReconnect(): void {
    if (this._resyncInFlight) return; // already handling
    this._resyncInFlight = true;
    this._seedComplete = false;
    void this._seedFromSnapshot().then(
      () => this._announceRecovery({ marketplaceId: this.marketplaceId, success: true, reason: null }),
      (err) => this._leftStale("Reconnect failed", err),
    );
  }

  /**
   * A reseed failed. The desk goes on: a frame next in sequence applies, as
   * nothing was missed, and one past a gap asks again once the wait is over.
   * What was held for the reseed is let go, as the snapshot that ends this
   * covers it. The DeskRecovery says the books are stale until told otherwise.
   */
  private _leftStale(what: string, err: unknown): void {
    const reason = err instanceof Error ? err.message : String(err);
    this._flexemarkets._logger.error(`[Desk] ${what} on marketplace ${this.marketplaceId}; desk is stale: ${reason}`);
    this._seedBuffer = [];
    this._seedComplete = true;
    this._resyncInFlight = false;
    this._noReseedBefore = Date.now() + reseedRetry.ms;
    this._announceRecovery({ marketplaceId: this.marketplaceId, success: false, reason });
  }

  private _announceRecovery(outcome: DeskRecovery): void {
    this._stale = !outcome.success;
    if (outcome.success) this._noReseedBefore = 0;
    for (const h of this._reconnectHandlers) {
      try { h(outcome); } catch { /* don't let one bad handler stop dispatch */ }
    }
  }

  /**
   * Call a caller's handler; what it throws is logged, not propagated.
   *
   * The handler is the caller's code and runs inside the stream's message
   * callback. One that threw escaped it, and skipped recording the update's
   * seq, so the next frame read as a gap. Gap and recovery handlers were
   * already guarded; session, holding, book and trade handlers were not.
   */
  private _notify<T>(handler: (event: T) => void, event: T): void {
    try {
      handler(event);
    } catch (e) {
      this._flexemarkets._logger.warn(`A desk handler threw on marketplace ${this.marketplaceId}; the desk carries on:`, e);
    }
  }

  private _applyOrdersUpdate(update: OrdersUpdate): void {
    // Phase 2a seq filter: drop deltas the snapshot already reflects.
    // NO_SEQ disables filtering for older fm-server builds that don't
    // stamp the header.
    if (
      update.seq !== NO_SEQ &&
      this._lastAppliedSeq !== NO_SEQ &&
      update.seq <= this._lastAppliedSeq
    ) {
      return;
    }
    const orders = this._admit(update.orders);
    const touched = _marketIdsTouched(orders);
    let traded: ReturnType<typeof this._trades.update>;
    try {
      if (!this._runClosed) this._books.update(orders);
      traded = this._trades.update(orders);
    } catch (e) {
      // Thrown from here it leaves the socket's message listener, which ends the
      // process unless something handles uncaughtException. Some of the frame
      // may have gone in, so the books are not to be trusted; the snapshot puts
      // that right, and if it cannot the DeskRecovery says so.
      this._flexemarkets._logger.error(`[Desk] ORDERS-UPDATE could not be applied on marketplace ${this.marketplaceId}; resyncing from snapshot:`, e);
      this._resync();
      return;
    }

    // Tape first: the more specific event, and a book handler that then reads
    // the tape sees the same trade the trade handler was just given. Both
    // aggregators are already current either way — what is ordered here is only
    // which handler hears about it first.
    for (const [marketId, fresh] of traded) {
      for (const h of this._tradeHandlers) {
        if (h.marketId === marketId) for (const trade of fresh) this._notify(h.handler, trade);
      }
    }

    for (const marketId of touched) {
      const book = this._books.get(marketId);
      if (!book) continue;
      for (const h of this._bookHandlers) {
        if (h.marketId === marketId) this._notify(h.handler, book);
      }
    }
    if (update.seq !== NO_SEQ) this._lastAppliedSeq = update.seq;
  }

  /**
   * Empty the books at a close, and books and tapes at a new session.
   *
   * The closed session's orders stay its record on the server, so nothing
   * removes them here but the desk. Its trades stay on the tape until the
   * next session, as fm-ui shows them.
   */
  private _sessionChanged(session: Session): void {
    let cleared = false;
    // An update with no original id says nothing of which session it is: it is
    // taken as the one the desk holds.
    if (session.original) {
      if (this._run !== null && session.original !== this._run) {
        this._newRun();
        cleared = true;
      }
      this._run = session.original;
    }
    const closed = String(session.state).toUpperCase() === "CLOSED";
    if (closed && !this._runClosed) {
      this._books.clear();
      cleared = true;
    }
    this._runClosed = closed;
    if (cleared) this._notifyBooks();
  }

  /**
   * The orders of the session the desk holds, out of `orders`.
   *
   * An order of a later session is that session starting, though its
   * SESSION-UPDATE may not have arrived yet; one of an earlier session is one
   * the desk has already moved past. An order with no session passes.
   */
  private _admit(orders: Order[]): Order[] {
    let latest: number | null = null;
    for (const o of orders) if (o.sessionId && (latest === null || o.sessionId > latest)) latest = o.sessionId;
    if (latest !== null && (this._run === null || latest > this._run)) {
      if (this._run !== null) {
        this._newRun();
        this._notifyBooks();
      }
      this._run = latest;
    }
    return orders.filter((o) => !o.sessionId || o.sessionId === this._run);
  }

  private _newRun(): void {
    this._books.clear();
    this._trades.clear();
    this._runClosed = false;
  }

  private _notifyBooks(): void {
    for (const book of this._books.collection()) {
      for (const h of this._bookHandlers) {
        if (h.marketId === book.marketId) this._notify(h.handler, book);
      }
    }
  }

  private _ensureOpen(): void {
    if (this._closed) {
      throw new Error(`Desk for marketplace ${this.marketplaceId} is closed`);
    }
  }
}

function _marketIdsTouched(orders: Order[]): number[] {
  const seen = new Set<number>();
  for (const o of orders) seen.add(o.marketId);
  return [...seen];
}

function _isOrdersUpdate(event: FmEvent): event is OrdersUpdate {
  return typeof event === "object" && event !== null && (event as OrdersUpdate).kind === "orders-update";
}

function _isSession(event: FmEvent): event is Session {
  // "state", as parseSession spells it. This read "status", which no session
  // carries, so every SESSION-UPDATE fell through unrecognised.
  return typeof event === "object" && event !== null && "state" in event && "marketplaceId" in event;
}

function _isHolding(event: FmEvent): event is Holding {
  return typeof event === "object" && event !== null && "securities" in event;
}

function _isStreamDropped(event: FmEvent): event is StreamDropped {
  return typeof event === "object" && event !== null && (event as StreamDropped).kind === "stream-dropped";
}

function _isReconnected(event: FmEvent): event is StreamReconnected {
  return typeof event === "object" && event !== null && (event as StreamReconnected).kind === "reconnected";
}

function _isFrameUnreadable(event: FmEvent): event is FrameUnreadable {
  return typeof event === "object" && event !== null && (event as FrameUnreadable).kind === "frame-unreadable";
}

/**
 * Reader-side handle on a refcounted DefaultDesk. Returned by
 * Flexemarkets.desk(); multiple handles for the same marketplaceId
 * share one underlying desk + WS subscription + materialized state.
 * Each handle's close() decrements the shared refcount and tears down
 * the shared resources on the last close.
 *
 * Subscriptions registered via on*Change on this handle are tracked
 * locally and closed when the handle closes — so a handler doesn't
 * keep firing into stale state after the handle is gone.
 */
export class DeskHandle implements Desk {
  private readonly _shared: DefaultDesk;
  private readonly _onClose: () => void;
  private readonly _mySubscriptions: Subscription[] = [];
  private _closed = false;

  private readonly _refuseLocally: boolean;

  constructor(shared: DefaultDesk, onClose: () => void, refuseLocally = true) {
    this._shared = shared;
    this._onClose = onClose;
    this._refuseLocally = refuseLocally;
  }

  get marketplaceId(): number {
    return this._shared.marketplaceId;
  }

  get markets(): Market[] {
    this._check();
    return this._shared.markets;
  }

  book(marketId: number): Book | null {
    this._check();
    return this._shared.book(marketId);
  }

  tape(marketId: number): Tape | null {
    this._check();
    return this._shared.tape(marketId);
  }

  books(): Book[] {
    this._check();
    return this._shared.books();
  }

  tapes(): Tape[] {
    this._check();
    return this._shared.tapes();
  }

  session(): Session | null {
    this._check();
    return this._shared.session();
  }

  holding(): Holding | null {
    this._check();
    return this._shared.holding();
  }

  onSessionChange(handler: (s: Session) => void): Subscription {
    this._check();
    const sub = this._shared.onSessionChange(handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onBookChange(marketId: number, handler: (b: Book) => void): Subscription {
    this._check();
    const sub = this._shared.onBookChange(marketId, handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onTrade(marketId: number, handler: (t: Trade) => void): Subscription {
    this._check();
    const sub = this._shared.onTrade(marketId, handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onHoldingChange(handler: (h: Holding) => void): Subscription {
    this._check();
    const sub = this._shared.onHoldingChange(handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onGap(handler: (e: GapEvent) => void): Subscription {
    this._check();
    const sub = this._shared.onGap(handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onRecovery(handler: (e: DeskRecovery) => void): Subscription {
    this._check();
    const sub = this._shared.onRecovery(handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  onStreamDropped(handler: (e: StreamDropped) => void): Subscription {
    this._check();
    const sub = this._shared.onStreamDropped(handler);
    this._mySubscriptions.push(sub);
    return sub;
  }

  submitLimit(marketId: number, side: string, units: number, price: number): Promise<Order> {
    this._check();
    return this._shared.submitLimit(marketId, side, units, price, this._refuseLocally);
  }

  submitCancel(marketId: number, originalId: number): Promise<Order> {
    this._check();
    return this._shared.submitCancel(marketId, originalId);
  }

  close(): void {
    if (this._closed) return;
    this._closed = true;
    // Close subscriptions this handle registered so handlers don't
    // fire into a closed handle. Subscription is a () => void; calling
    // twice is idempotent per the existing TS Subscription contract.
    for (const sub of this._mySubscriptions) {
      try { sub(); } catch { /* best-effort */ }
    }
    this._mySubscriptions.length = 0;
    this._onClose();
  }

  private _check(): void {
    if (this._closed) {
      throw new Error(`Desk handle for marketplace ${this._shared.marketplaceId} is closed`);
    }
  }
}
