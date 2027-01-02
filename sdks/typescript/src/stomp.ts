/**
 * WebSocket STOMP event listener for Flexemarkets.
 *
 * Implements STOMP 1.2 framing over WebSocket, matching the Python
 * EventListener / Java StompListener behaviour.
 */

import { STATUS_CODES } from "node:http";
import WebSocket from "ws";
import { toInstant } from "./timestamps.js";
import { MARKET_RATIONING_TIME } from "./types.js";
import type { CallIndicative, Holding, MarketCall, MarketCurve, MarketPhase, Order, Rung, Session, Version } from "./types.js";

const HEARTBEAT_MS = 30_000;

/** What this client advertises in CONNECT, and must therefore keep to. */
export const ADVERTISED_HEARTBEAT_MS = HEARTBEAT_MS;

/**
 * How often this client actually sends one. Under the 30s it advertises, so a
 * late timer still lands inside the window it promised, and well under the 55s
 * at which the server's router closes an idle connection. Named so the interval
 * can be tested against the thing it exists to stay under.
 */
export const HEARTBEAT_INTERVAL_MS = 25_000;
export const PROXY_IDLE_TIMEOUT_MS = 55_000;
const NULL = "\x00";

// Reconnecting after a drop. The first attempt is at once; each that fails
// waits longer, doubling from 2 s to a minute, and each wait is drawn from the
// upper half of its range, so clients dropped together -- every robot in a
// classroom when fm-server restarts -- do not all come back in the same
// instant. A fixed 2 s brought them back in step, every one asking for its
// session's history at once.
//
// A connection that falls within a minute of opening counts as an attempt that
// failed, not a recovery. fm-server closes a session whose history overflows
// its send buffer; a client that reconnected at once, asked for the same
// history and was closed again did so every 2 s for as long as it ran.
export const RECONNECT_FIRST_PAUSE_MS = 2_000;
export const RECONNECT_MAX_PAUSE_MS = 60_000;

/**
 * How long a close waits for the server to answer before the socket is
 * destroyed anyway. `ws` defaults to 30 s, so a peer that never answered --
 * a dead connection, a stalled proxy -- held each closed socket that long.
 * Java (Events.CLOSE_GRACE_MS) and Python wait the same 1 s.
 */
export const CLOSE_GRACE_MS = 1_000;
export const STABLE_CONNECTION_MS = 60_000;

/** The wait before the next attempt, after `failures` in a row (one or more), at `most` ms. */
export function reconnectPause(
  failures: number,
  draw: (lo: number, hi: number) => number = (lo, hi) => lo + Math.random() * (hi - lo),
  most = RECONNECT_MAX_PAUSE_MS,
): number {
  const ceiling = Math.min(most, RECONNECT_FIRST_PAUSE_MS * 2 ** Math.min(failures - 1, 16));
  return draw(ceiling / 2, ceiling);
}

/**
 * Prefix on the `/app` SUBSCRIBE destination selecting fm-server's WS
 * API version. Empty string → V0 (`/app/marketplaces/{id}`); `"/v1"` →
 * V1 (`/app/v1/marketplaces/{id}`). V1 omits the bulk ORDERS-UPDATE
 * snapshot on subscribe, keeping inbound frames small. V1 is the
 * default; override with `FM_WS_API_VERSION=v0` if talking to an old
 * fm-server that doesn't speak V1.
 *
 * NB: V1 SUBSCRIBE delivers an empty ORDERS-UPDATE; consumers that
 * need the active book at startup should fetch it via REST
 * (`GET /api/v1/marketplaces/{id}/orders?state=ACTIVE`) and reconcile
 * against incoming deltas using the `seq` header.
 */
const API_VERSION_PREFIX = ((): string => {
  const v = (process.env.FM_WS_API_VERSION ?? "v1").trim().toLowerCase();
  if (v === "v0") return "";
  if (v === "v1") return "/v1";
  throw new Error(`FM_WS_API_VERSION must be 'v0' or 'v1', got: ${v}`);
})();

// ---------------------------------------------------------------------------
// STOMP frame codec
// ---------------------------------------------------------------------------

export interface StompFrame {
  command: string;
  headers: Record<string, string>;
  body: string;
}

export function encodeFrame(frame: StompFrame): string {
  const lines = [frame.command];
  for (const [k, v] of Object.entries(frame.headers)) {
    lines.push(`${k}:${v}`);
  }
  lines.push("");
  lines.push(frame.body);
  return lines.join("\n") + NULL;
}

export function decodeFrame(raw: string): StompFrame {
  // Strip trailing NUL and whitespace
  raw = raw.replace(/\x00+$/, "");

  // Split command + headers from body at the first blank line
  const headerEnd = raw.indexOf("\n\n");
  let headerSection: string;
  let body: string;
  if (headerEnd < 0) {
    headerSection = raw;
    body = "";
  } else {
    headerSection = raw.substring(0, headerEnd);
    body = raw.substring(headerEnd + 2);
  }

  const lines = headerSection.split("\n");
  const command = lines[0] ?? "";
  const headers: Record<string, string> = {};
  for (const line of lines.slice(1)) {
    const idx = line.indexOf(":");
    if (idx >= 0) {
      headers[line.substring(0, idx)] = line.substring(idx + 1);
    }
  }

  return { command, headers, body };
}

// ---------------------------------------------------------------------------
// Error / transport event types
// ---------------------------------------------------------------------------

/**
 * The stream dropped.
 *
 * `permanent` says what happens next. False: the listener is restoring it, and
 * a `StreamReconnected` follows when it has. True: it has given up, its token
 * refused twice, and nothing more will arrive.
 */
export interface StreamDropped {
  kind: "stream-dropped";
  exception: Error;
  permanent: boolean;
}

/**
 * The stream is back.
 *
 * Delivered once the transport has re-established itself after a
 * `StreamDropped`. A consumer's state is stale until it reseeds: whatever
 * happened while the socket was down was not delivered.
 *
 * Carries the marketplace because one client can hold several subscriptions,
 * and "we are back" does not say which desk to reseed.
 */
export interface StreamReconnected {
  kind: "reconnected";
  marketplaceId: number;
}

export interface FrameUnreadable {
  kind: "frame-unreadable";
  command: string;
  headers: Record<string, string>;
  body: string;
  exception: Error;
}

// ---------------------------------------------------------------------------
// Event types
// ---------------------------------------------------------------------------

/**
 * ORDERS-UPDATE delta from the WS stream, carrying the parsed orders
 * plus the per-marketplace `seq` header fm-server stamps each frame
 * with. Consumers reconcile this against a REST `Snapshot`: apply
 * deltas whose `seq` is greater than the snapshot's `asOfSeq` and
 * skip those whose seq is less than or equal.
 *
 * `seq` is `-1` when the server didn't stamp the header (older
 * fm-server).
 */
export interface OrdersUpdate {
  readonly kind: "orders-update";
  readonly orders: Order[];
  readonly seq: number;
}

/**
 * An order sent over the socket was already accepted: the answer to a resend
 * of a submission fm-server holds, carrying the order it made then.
 *
 * A first submission is not answered this way. Its acceptance is the
 * ORDERS-UPDATE fan-out, whose order carries the submission id; a resend makes
 * no order, so it is in no fan-out, and this is its answer.
 */
export interface OrderAccepted {
  readonly kind: "order-accepted";
  readonly submissionId: string | null;
  readonly order: Order;
}

/**
 * An order sent over the socket was refused, or its acceptance could not be
 * read, when `error` is the ApiError REST throws for an answer it cannot read
 * and the order may have been placed. `error` is what REST throws for the same
 * refusal, built from the same failure body, so a caller handles a refused order
 * one way whichever route it took.
 */
export interface OrderRejected {
  readonly kind: "order-rejected";
  readonly submissionId: string | null;
  readonly error: Error;
}

export type FmEvent =
  | Version
  | Session
  | Session[]
  | Holding
  | OrdersUpdate
  | MarketCall
  | CallIndicative
  | MarketCurve
  | MarketPhase
  | OrderAccepted
  | OrderRejected
  | StreamDropped
  | StreamReconnected
  | FrameUnreadable;

/** The error REST throws for a refusal with this status and failure body. */
export type Refusal = (status: number, body: string) => Error;

export type EventCallback = (event: FmEvent) => void;

// ---------------------------------------------------------------------------
// Event parsing
// ---------------------------------------------------------------------------

const MESSAGE_TYPE = "message-type";
const SEQ_HEADER   = "seq";
/** fm-server's name for the submission an ORDER-ACCEPTED or ORDER-REJECTED answers. */
const SUBMISSION_ID_HEADER = "submission-id";
/** fm-server's mark on one chunk of a history: `<i>/<n>`, 1-based. */
const HISTORY_HEADER = "history";

/** HTTP status codes by the names fm-server spells them in a failure body: BAD_REQUEST, 400. */
const STATUS_BY_NAME = new Map(
  Object.entries(STATUS_CODES).map(([code, phrase]) =>
    [String(phrase).toUpperCase().replace(/[^A-Z0-9]+/g, "_"), Number(code)]),
);

/** Sentinel for "no seq header" — see OrdersUpdate.seq docstring. */
export const NO_SEQ = -1;

/** A refusal's body: one that is not JSON is still a refusal, and its text says what it can. */
function jsonOrNull(body: string): unknown {
  try {
    return body ? JSON.parse(body) : null;
  } catch {
    return null;
  }
}

export function parseEvent(
  frame: StompFrame,
  parseHolding: (data: Record<string, unknown>) => Holding,
  parseOrder: (data: Record<string, unknown>) => Order,
  refusal: Refusal = (_, body) => new Error(body),
): FmEvent | null {
  const msgType = frame.headers[MESSAGE_TYPE];
  if (msgType === undefined) return null;

  // A body that is not JSON throws, and the receive loop reports the frame as
  // unreadable -- as Java always has -- instead of it vanishing here.
  const data: unknown = msgType === "ORDER-REJECTED" ? jsonOrNull(frame.body) : (frame.body ? JSON.parse(frame.body) : null);

  switch (msgType) {
    case "VERSION":
      return parseVersion(data);
    case "SESSION-LIST":
      return parseSessionList(data);
    case "SESSION-UPDATE":
      return parseSession(data as Record<string, unknown>);
    case "HOLDING-UPDATE":
      return parseHolding(data as Record<string, unknown>);
    case "ORDERS-UPDATE": {
      const seq = _parseSeq(frame.headers[SEQ_HEADER]);
      return { kind: "orders-update", orders: parseOrders(data, parseOrder), seq };
    }
    case "ORDER-ACCEPTED":
      return {
        kind: "order-accepted",
        submissionId: frame.headers[SUBMISSION_ID_HEADER] ?? null,
        order: parseOrder(data as Record<string, unknown>),
      };
    case "ORDER-REJECTED":
      return {
        kind: "order-rejected",
        submissionId: frame.headers[SUBMISSION_ID_HEADER] ?? null,
        error: refusal(statusOf(data), frame.body),
      };
    // A call of a call-auction market; its trades come as an ORDERS-UPDATE of their own.
    case "CALL-UPDATE":
      return parseMarketCall(data as Record<string, unknown>);
    // What an indicative call market would clear at now; delivered as sent,
    // so a caller keeps the highest seq it has seen.
    case "CALL-INDICATIVE":
      return parseCallIndicative(data as Record<string, unknown>);
    // Where an LMSR market is on its curve, after each batch that moved it;
    // delivered as sent, so a caller keeps the highest seq it has seen.
    case "MARKET-CURVE":
      return parseMarketCurve(data as Record<string, unknown>);
    // Where a posted market is in its round, at each change; delivered as
    // sent, so a caller keeps the highest seq it has seen.
    case "MARKET-PHASE":
      return parseMarketPhase(data as Record<string, unknown>);
    default:
      return null;
  }
}

/**
 * The status a socket failure body names. The body spells it as an HTTP status
 * name (`BAD_REQUEST`) where REST has the code on the response; a name this
 * client does not know is read as a bad request, which is what a refused
 * order is.
 */
function statusOf(data: unknown): number {
  const name = typeof data === "object" && data !== null ? (data as Record<string, unknown>).status : undefined;
  return (typeof name === "string" ? STATUS_BY_NAME.get(name) : undefined) ?? 400;
}

/** Parse the per-frame `seq` header; falls back to NO_SEQ on absent
 *  or malformed values. */
function _parseSeq(value: string | undefined): number {
  if (value === undefined) return NO_SEQ;
  const n = Number.parseInt(value, 10);
  return Number.isFinite(n) ? n : NO_SEQ;
}

function parseVersion(data: unknown): Version {
  if (typeof data === "object" && data !== null && "version" in data) {
    return { version: (data as Record<string, number>).version ?? 0 };
  }
  return { version: typeof data === "number" ? data : 0 };
}

export function parseSession(data: Record<string, unknown>): Session {
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    allocationId: (data.allocationId as number) ?? 0,
    id: (data.id as number) ?? 0,
    original: (data.original as number) ?? 0,
    state: (data.state as string) ?? null,
    name: (data.name as string) ?? null,
    description: (data.description as string) ?? null,
    openDate: toInstant(data.openDate as string),
    closeDate: toInstant(data.closeDate as string),
    createdDate: toInstant(data.createdDate as string),
    lastModifiedDate: toInstant(data.lastModifiedDate as string),
  };
}

export function parseMarketCurve(data: Record<string, unknown>): MarketCurve {
  const rungs = (value: unknown): Rung[] => (Array.isArray(value) ? value : []).map((r: Record<string, unknown>) => ({
    price: (r.price as number) ?? 0,
    units: (r.units as number) ?? 0,
  }));
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    marketId: (data.marketId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    q: (data.q as number) ?? 0,
    depth: (data.depth as number) ?? 0,
    price: (data.price as number) ?? 0,
    asks: rungs(data.asks),
    bids: rungs(data.bids),
    seq: (data.seq as number) ?? 0,
    at: toInstant(data.at as string),
  };
}

export function parseMarketPhase(data: Record<string, unknown>): MarketPhase {
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    marketId: (data.marketId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    round: (data.round as number) ?? 0,
    phase: (data.phase as string) ?? "",
    running: data.running === true,
    remainingMs: (data.remainingMs as number) ?? null,
    turn: (data.turn as number) ?? null,
    turns: (data.turns as number) ?? 0,
    turnRemainingMs: (data.turnRemainingMs as number) ?? null,
    yourTurn: (data.yourTurn as number) ?? null,
    seq: (data.seq as number) ?? 0,
    at: toInstant(data.at as string),
  };
}

export function parseCallIndicative(data: Record<string, unknown>): CallIndicative {
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    marketId: (data.marketId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    price: (data.price as number) ?? null,
    volume: (data.volume as number) ?? 0,
    seq: (data.seq as number) ?? 0,
    at: toInstant(data.at as string),
  };
}

export function parseMarketCall(data: Record<string, unknown>): MarketCall {
  return {
    id: (data.id as number) ?? 0,
    marketplaceId: (data.marketplaceId as number) ?? 0,
    marketId: (data.marketId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    calledDate: toInstant(data.calledDate as string),
    trigger: (data.trigger as string) ?? null,
    price: (data.price as number) ?? null,
    volume: (data.volume as number) ?? 0,
    demand: (data.demand as number) ?? 0,
    supply: (data.supply as number) ?? 0,
    buyOrders: (data.buyOrders as number) ?? 0,
    sellOrders: (data.sellOrders as number) ?? 0,
    carry: (data.carry as boolean) ?? true,
    rationing: (data.rationing as string) || MARKET_RATIONING_TIME,
    seed: (data.seed as number) ?? null,
    callGroup: (data.callGroup as number) ?? null,
  };
}

function parseSessionList(data: unknown): Session[] {
  if (Array.isArray(data)) {
    return data.map((s) => parseSession(s as Record<string, unknown>));
  }
  return [];
}

function parseOrders(
  data: unknown,
  parseOrder: (data: Record<string, unknown>) => Order,
): Order[] {
  if (Array.isArray(data)) {
    return data.map((o) => parseOrder(o as Record<string, unknown>));
  }
  return [];
}

/**
 * Reassembles a history fm-server sends in chunks.
 *
 * fm-server sends a history subscribe's orders as one or more ORDERS-UPDATE
 * frames of at most 1 MB, each marked `history: <i>/<n>` and all with the
 * same `seq`. The caller is promised the history as one update, so chunks 1
 * to n-1 are held and the n-th delivers them all, in the order sent. A frame
 * with no mark -- every delta, and the whole history from an fm-server older
 * than the chunking -- passes through as it came.
 *
 * One per socket: a drop mid-history leaves the part received behind with the
 * dead socket, and the reconnect brings the whole history again.
 */
class History {
  private _orders: Order[] | null = null;
  private _received = 0;
  private _total = 0;
  private _seq = NO_SEQ;

  /**
   * The update to deliver for this frame, or null while chunks are still to
   * come. Throws for a mark that is not `<i>/<n>` or a chunk out of turn,
   * discarding the part held.
   */
  add(update: OrdersUpdate, mark: string | undefined): OrdersUpdate | null {
    if (mark === undefined) return update;
    const match = /^(\d+)\/(\d+)$/.exec(mark.trim());
    const i = match ? Number(match[1]) : 0;
    const n = match ? Number(match[2]) : 0;
    if (!(1 <= i && i <= n)) {
      this._discard();
      throw new Error(`history: ${mark} is not <i>/<n>`);
    }
    if (i === 1) {
      this._orders = [];
      this._total = n;
      this._seq = update.seq;
    } else if (this._orders === null || i !== this._received + 1 || n !== this._total || update.seq !== this._seq) {
      this._discard();
      throw new Error(`history chunk ${mark} (seq ${update.seq}) out of turn; `
        + "the part of the history received is discarded");
    }
    const orders = this._orders!;
    orders.push(...update.orders);
    this._received = i;
    if (i < n) return null;
    this._discard();
    return { kind: "orders-update", orders, seq: update.seq };
  }

  private _discard(): void {
    this._orders = null;
    this._received = 0;
    this._total = 0;
    this._seq = NO_SEQ;
  }
}

// ---------------------------------------------------------------------------
// EventListener — manages WS + STOMP connection
// ---------------------------------------------------------------------------

/**
 * Whether the handshake was refused for who we are rather than for what the
 * network did.
 *
 * <p>`ws` reports a rejected upgrade as `Unexpected server response: 401`, so
 * the status is read back out of that. 403 counts too: a token that is valid
 * but not permitted here will not become permitted by being presented again.
 */
function isAuthRefusal(failure: unknown): boolean {
  for (let cause: unknown = failure; cause instanceof Error; cause = cause.cause) {
    const status = /Unexpected server response:\s*(\d{3})/.exec(cause.message)?.[1];
    if (status === "401" || status === "403") return true;
  }
  return false;
}

/** How long a connect waits for the server's CONNECTED, as in the Java SDK; a test shortens it. */
export const connectWait = { ms: 10_000 };

export class EventListener {
  private readonly _wsUrl: string;
  /** Read on every connect, so a reconnect after the client renewed its sign-in presents the new token. */
  private readonly _bearerToken: () => string;
  /**
   * Asks the client to sign in again, given the token this stream's refused
   * connect presented -- the check the client's requests make, so a token
   * another caller has just renewed is not renewed twice. False when it cannot.
   */
  private readonly _renew: (presented: string) => Promise<boolean>;
  /** The Authorization header the last connect presented. */
  private _presented = "";
  private readonly _marketplaceId: number;
  private readonly _appPrefix: string;
  private readonly _callback: EventCallback;
  private readonly _clientDescription: string;
  private readonly _parseHolding: (data: Record<string, unknown>) => Holding;
  private readonly _parseOrder: (data: Record<string, unknown>) => Order;
  private readonly _refusal: Refusal;
  private readonly _unreadableAnswer: (message: string) => Error;

  private _ws: WebSocket | null = null;
  private _closed = false;

  /**
   * Sends the heartbeats this client promises.
   *
   * The CONNECT frame carries `heart-beat:30000,30000`: "I will send every 30s,
   * send me one every 30s". `ws` sends no ping of its own, so these are what
   * keep an idle robot's socket open.
   *
   * unref()'d, so it can never hold the process open.
   */
  private _heartbeat: NodeJS.Timeout | null = null;
  private _subscriptionCounter = 0;
  private _reconnecting = false;
  /** Attempts that have failed in a row; with `_connectedAt`, paces reconnect(). */
  _failures = 0;
  /**
   * The longest wait between attempts: a minute for a subscription; less for a
   * socket orders are waiting on (order-stream.ts RECONNECT_MAX_MS).
   */
  reconnectMaxPauseMs = RECONNECT_MAX_PAUSE_MS;
  /** When the socket last opened (Date.now()), or null before it ever has. */
  _connectedAt: number | null = null;

  constructor(
    wsUrl: string,
    bearerToken: string | (() => string),
    marketplaceId: number,
    callback: EventCallback,
    clientDescription: string,
    parseHolding: (data: Record<string, unknown>) => Holding,
    parseOrder: (data: Record<string, unknown>) => Order,
    renew: (presented: string) => Promise<boolean> = async () => false,
    history = false,
    refusal: Refusal = (_, body) => new Error(body),
    unreadableAnswer: (message: string) => Error = (message) => new Error(message),
  ) {
    this._wsUrl = wsUrl;
    // The V0 subscribe, whose first ORDERS-UPDATE is the session's whole
    // history; see Flexemarkets.subscribe.
    this._appPrefix = history ? "" : API_VERSION_PREFIX;
    this._bearerToken = typeof bearerToken === "function" ? bearerToken : () => bearerToken;
    this._renew = renew;
    this._marketplaceId = marketplaceId;
    this._callback = callback;
    this._clientDescription = clientDescription;
    this._parseHolding = parseHolding;
    this._parseOrder = parseOrder;
    this._refusal = refusal;
    this._unreadableAnswer = unreadableAnswer;
  }

  // -- public API ------------------------------------------------------------

  /**
   * Connect, and subscribe once the server has said CONNECTED. Rejects, letting
   * go of the socket, if it refuses, hangs up, or says nothing for
   * {@link connectWait}: nothing else limited this, so a server that stalled held
   * the caller for good, and a reconnect too, which then neither retried nor
   * said anything.
   */
  start(): Promise<void> {
    return new Promise((resolve, reject) => {
      const ws = this._connect();
      this._ws = ws;
      let settled = false;
      const settle = (): boolean => {
        if (settled) return false;
        settled = true;
        clearTimeout(limit);
        ws.off("message", onMessage);
        ws.off("close", onClose);
        return true;
      };
      const fail = (err: unknown): void => {
        if (!settle()) return;
        if (this._ws === ws) this._disconnect();
        reject(err);
      };
      // What else comes first, a heartbeat, is not CONNECTED. An ERROR is the
      // server's refusal, and subscribing on anyway read nothing from then on.
      const onMessage = (raw: WebSocket.RawData): void => {
        const frame = decodeFrame(raw.toString());
        if (frame.command === "ERROR") {
          fail(new Error(`STOMP CONNECT refused: ${frame.headers.message ?? frame.body}`));
        } else if (frame.command === "CONNECTED") {
          try {
            this._subscribe();
          } catch (err) {
            fail(err);
            return;
          }
          settle();
          this._startHeartbeats();
          this._connectedAt = Date.now();
          this._receiveLoop();
          resolve();
        }
      };
      const onClose = (): void => fail(new Error("WebSocket closed before STOMP CONNECTED"));
      const limit = setTimeout(() => fail(new Error("STOMP CONNECTED frame not received within timeout")), connectWait.ms);
      limit.unref?.();

      ws.on("open", () => {
        try {
          this._stompConnect();
        } catch (err) {
          fail(err);
        }
      });
      ws.on("message", onMessage);
      ws.on("close", onClose);
      ws.on("error", fail);
    });
  }

  /**
   * React to a dropped stream by restoring it.
   *
   * On success a `StreamReconnected` is delivered so consumers know their state
   * needs reseeding -- matching Java, where the subscription has always
   * restored itself rather than leaving the caller to notice.
   *
   * The flag is what makes a burst of errors from a dying socket one outage
   * instead of five reconnects; Java uses compareAndSet for the same reason.
   */
  _onStreamDropped(exception: Error): void {
    if (this._closed) return;
    this._callback({ kind: "stream-dropped", exception, permanent: false });
    if (this._reconnecting) return;
    this._reconnecting = true;
    const opened = this._connectedAt;
    this._failures = opened !== null && Date.now() - opened < STABLE_CONNECTION_MS ? this._failures + 1 : 0;

    void (async () => {
      try {
        await this.reconnect();
        if (!this._closed) {
          this._callback({ kind: "reconnected", marketplaceId: this._marketplaceId });
        }
      } finally {
        this._reconnecting = false;
      }
    })();
  }

  /**
   * Reconnect after a transport error. Paced by the failures before it (see
   * RECONNECT_FIRST_PAUSE_MS): at once after a stream that had held, later and
   * later after attempts that failed or connections that fell straight away.
   */
  async reconnect(): Promise<void> {
    let renewed = false;
    while (!this._closed) {
      if (this._failures > 0) {
        await this._sleep(reconnectPause(this._failures, undefined, this.reconnectMaxPauseMs));
        if (this._closed) return;
      }
      try {
        this._disconnect();
        await this.start();
        this._connectedAt = Date.now();
        return;
      } catch (exception) {
        // A rejected token is the server's final answer. Retrying it cannot
        // succeed: it sends the server refused handshakes, about 100 a minute
        // from one client, and never tells the operator that the token has
        // expired.
        //
        // So an auth refusal ends the stream and says why, and every other
        // failure keeps the existing retry: a server restart or a network drop
        // passes, and recovering from it is what this loop is for.
        // Except once: a client that holds credentials signs in again -- the
        // 24-hour token ran out under a long-running robot -- and the next
        // attempt presents the new token. A second refusal is final, as before.
        if (isAuthRefusal(exception) && !renewed && (await this._renew(this._presented))) {
          renewed = true;
          continue;
        }
        if (isAuthRefusal(exception)) {
          this._closed = true;
          this._callback({
            kind: "stream-dropped",
            exception: new Error(
              "WebSocket refused: the token was rejected. It has expired or was " +
                "signed for another server; reconnecting cannot fix it.",
              { cause: exception },
            ),
            permanent: true,
          });
          return;
        }
        this._failures += 1;
      }
    }
  }

  /** Wait between reconnect attempts; a test replaces it to record the waits. */
  protected _sleep(ms: number): Promise<void> {
    return new Promise((r) => setTimeout(r, ms));
  }

  close(): void {
    if (this._closed) return;
    this._closed = true;
    this._stopHeartbeats();
    this._disconnect();
  }

  /**
   * Whether this stream has stopped for good: closed by its owner, or given
   * up after its token was refused twice. A drop it will recover from is not.
   */
  get closed(): boolean {
    return this._closed;
  }

  /**
   * Send `body`, JSON, to an `/app` `destination` on this connection.
   *
   * Throws while there is no open connection to send on -- before `start`,
   * after `close`, or between a drop and the reconnect.
   */
  send(destination: string, body: string): void {
    const ws = this._ws;
    if (this._closed || ws === null || ws.readyState !== WebSocket.OPEN) {
      throw new Error("The event stream is not connected.");
    }
    ws.send(encodeFrame({
      command: "SEND",
      headers: {
        destination,
        "content-type": "application/json",
        "content-length": String(Buffer.byteLength(body)),
      },
      body,
    }));
  }

  /**
   * Send a bare EOL every {@link HEARTBEAT_INTERVAL_MS}.
   *
   * A newline on its own is what STOMP 1.2 defines a heartbeat to be, so the
   * server reads it as one and nothing else parses it as a frame.
   */
  private _startHeartbeats(): void {
    this._stopHeartbeats();
    this._heartbeat = setInterval(() => {
      const ws = this._ws;
      if (this._closed || ws === null || ws.readyState !== WebSocket.OPEN) return;
      try {
        ws.send("\n");
      } catch {
        // a dead socket is the receive loop's problem, not this timer's
      }
    }, HEARTBEAT_INTERVAL_MS);
    this._heartbeat.unref?.();
  }

  private _stopHeartbeats(): void {
    if (this._heartbeat !== null) {
      clearInterval(this._heartbeat);
      this._heartbeat = null;
    }
  }

  // -- WebSocket connection --------------------------------------------------

  private _connect(): WebSocket {
    // closeTimeout is ws's own option since 8.19.0 (hence the ^8.19.0 range);
    // @types/ws, at 8.18.2, does not declare it yet.
    const options: WebSocket.ClientOptions & { closeTimeout: number } = {
      headers: {
        Authorization: (this._presented = this._bearerToken()),
      },
      maxPayload: 128 * 1024 * 1024,
      closeTimeout: CLOSE_GRACE_MS,
    };
    return new WebSocket(this._wsUrl, ["v12.stomp", "v11.stomp", "v10.stomp"], options);
  }

  private _disconnect(): void {
    if (this._ws !== null) {
      try {
        this._ws.removeAllListeners();
        // A socket closed before its handshake reports that as an 'error' on
        // the next tick; with no listener left, Node throws it out of the
        // process. This socket is being discarded, so the report is too.
        this._ws.on("error", () => {});
        this._ws.close();
      } catch {
        // ignore
      }
      this._ws = null;
    }
  }

  // -- STOMP framing ---------------------------------------------------------

  private _nextId(): string {
    this._subscriptionCounter += 1;
    return `sub-${this._subscriptionCounter}`;
  }

  private _stompConnect(): void {
    const frame: StompFrame = {
      command: "CONNECT",
      headers: {
        "accept-version": "1.2,1.1,1.0",
        "heart-beat": `${HEARTBEAT_MS},${HEARTBEAT_MS}`,
        "agent-description": this._clientDescription,
        "marketplace-id": String(this._marketplaceId),
      },
      body: "",
    };
    this._ws!.send(encodeFrame(frame));
  }

  private _subscribe(): void {
    // fm-server publishes broadcasts on the V0 destination paths
    // (/topic/marketplaces/{id}, /user/queue/marketplaces/{id}) for
    // both V0 and V1 clients — only the @SubscribeMapping gating the
    // initial snapshot lives at the /v1 prefix. So pub/sub subscriptions
    // stay on V0 paths regardless of the chosen api-version; only the
    // /app destination flips.
    const resource = `/marketplaces/${this._marketplaceId}`;
    for (const dest of [
      `/user/queue${resource}`,
      `/topic${resource}`,
      `/app${this._appPrefix}${resource}`,
    ]) {
      const frame: StompFrame = {
        command: "SUBSCRIBE",
        headers: {
          id: this._nextId(),
          destination: dest,
        },
        body: "",
      };
      this._ws!.send(encodeFrame(frame));
    }
  }

  // -- receive loop ----------------------------------------------------------

  private _receiveLoop(): void {
    // Chunks of a history arrive on this socket; a drop takes the part
    // received with it.
    const history = new History();
    this._ws!.on("message", (raw) => {
      const data = raw.toString();
      if (!data || data === "\n") return; // STOMP heartbeat

      const frame = decodeFrame(data);

      if (frame.command === "MESSAGE") {
        // A frame that cannot be read is reported and the next one read.
        let event: FmEvent | null;
        try {
          event = parseEvent(frame, this._parseHolding, this._parseOrder, this._refusal);
          if (event !== null && (event as { kind?: string }).kind === "orders-update") {
            event = history.add(event as OrdersUpdate, frame.headers[HISTORY_HEADER]);
          }
        } catch (e) {
          this._callback({
            kind: "frame-unreadable",
            command: frame.command,
            headers: frame.headers,
            body: frame.body,
            exception: e instanceof Error ? e : new Error(String(e)),
          });
          // Nothing else answers an order whose acceptance cannot be read: the
          // broadcast may never name it, so it waited as long as the stream
          // stayed up. It may well have been placed, and the message says so.
          const submissionId = frame.headers[SUBMISSION_ID_HEADER];
          if (frame.headers[MESSAGE_TYPE] === "ORDER-ACCEPTED" && submissionId !== undefined) {
            this._callback({
              kind: "order-rejected",
              submissionId,
              error: this._unreadableAnswer(`The answer to order ${submissionId} could not be read; it may have been placed`),
            });
          }
          return;
        }
        if (event !== null) {
          this._callback(event);
        }
      } else if (frame.command === "ERROR") {
        this._callback({
          kind: "frame-unreadable",
          command: frame.command,
          headers: frame.headers,
          body: frame.body,
          exception: new Error(frame.headers.message ?? "STOMP ERROR"),
        });
      }
    });

    this._ws!.on("close", () => {
      this._onStreamDropped(new Error("WebSocket connection closed"));
    });

    this._ws!.on("error", (err) => {
      this._onStreamDropped(err);
    });
  }
}
