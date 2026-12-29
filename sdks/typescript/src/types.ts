/** Flexemarkets domain models. */

import { Decimals } from "./decimals.js";

export interface Person {
  id: number;
  accountId: number;
  firstName: string | null;
  lastName: string | null;
  email: string | null;
  roles: string[];
  accountOwner: boolean;
  createdDate: Date | null;
  lastModifiedDate: Date | null;
  lastSignedIn: Date | null;
  lastSignInMethod: string | null;
}

export interface Account {
  id: number | null;
  name: string | null;
  description: string | null;
  owner: Person | null;
  approval: boolean | null;
  approvalDescription: string | null;
  createdDate: Date | null;
  lastModifiedDate: Date | null;
}

export interface Token {
  requestUrl: string | null;
  person: Person | null;
  account: Account | null;
  token: string | null;
}

/**
 * A position in one market, and how far short the holder may go.
 *
 * `shortUnits` is the absolute floor: the position may not fall below
 * `-shortUnits`, so `availableUnits === units + shortUnits`. It arrives under
 * two names — fm-server's Asset emits `initialShortUnits` for a live session,
 * the allotments path emits `shortUnits` — and both are accepted. Requests
 * carry `shortUnits`.
 *
 * A live session's floor is the grant's allowance plus what a manager's
 * RIGHTS adjustments have moved it by, so `shortUnits` from an Asset is
 * `initialShortUnits + adjustedShortUnits`. Reading the grant's alone left a
 * robot on the old floor after a manager raised or lowered it.
 */
export interface Security {
  marketId: number;
  units: number;
  availableUnits: number;
  shortUnits: number;
  canBuy: boolean;
  canSell: boolean;
  /** The units the session opened with; null when the response did not say. Never sent. */
  initialUnits: number | null;
  /**
   * Units a manager's adjustments gave (+) or took (-), net, since the open:
   * in `units`, but not put there by trading, so the units trading made are
   * `units - initialUnits - adjustedUnits`. Null or absent when the response
   * did not say (an allotment, or a server before 4.30, which had no
   * adjustments). Optional so positions built by hand need not name it. Never sent.
   */
  adjustedUnits?: number | null;
  /** The change adjustments made to the short allowance, already in `shortUnits`; as `adjustedUnits`. Never sent. */
  adjustedShortUnits?: number | null;
  /**
   * Whether the holder's orders may rest in this market: false in a dealer
   * market for one who only takes, whose every LIMIT order the server makes
   * immediate or cancel. True when the response did not say,
   * as from a server older than the right. Optional so positions built by
   * hand need not name it; absent is true.
   */
  canQuote?: boolean;
}

/** The capital half of an allotment: opening cash and opening positions. */
export interface Assets {
  id: number | null;
  name: string | null;
  cash: number;
  securities: Security[];
  /** The credit line: how far below zero cash may go; null or absent is none. */
  creditLimit?: number | null;
}

/**
 * A participant's opening position in an allocation.
 *
 * Distinct from a Holding: an allotment is what a session will START from,
 * so it has no session of its own and nothing has been committed against it.
 */
export interface Allotment {
  id: number | null;
  allocationId: number | null;
  marketplaceId: number | null;
  ownerId: number | null;
  name: string | null;
  assets: Assets | null;
}

/**
 * One participant's private study state for one allocation, as stored.
 *
 * Private means the participant never receives it: panels that read it are
 * evaluated on the server and only their rendered values travel. Keyed on
 * the allocation because it is uploaded before the session that consumes it
 * exists -- staged like an allotment, landing when a closed session opens,
 * which is also what scopes it to that session.
 *
 * `fields` is open: numbers, text, or arrays of numbers under the names the
 * upload declared.
 */
export interface ParticipantState {
  marketplaceId: number | null;
  allocationId: number | null;
  ownerId: number | null;
  ownerEmail: string | null;
  fields: Record<string, unknown>;
}

/**
 * Who a pushed widget is for: the whole marketplace, or one participant.
 *
 * `scope` is `"MARKETPLACE"` or `"USER"`; `userId` names the participant for a
 * `USER` widget. A user-scoped widget outranks a marketplace one of the same key
 * for that participant.
 */
export interface WidgetTarget {
  scope: string;
  userId?: number | null;
}

/**
 * One widget as a study pushes it: content for the panel naming `key`.
 *
 * A push to the same target and key replaces the last one. `content` is a
 * closed schema the server enforces -- `text`, `kv`, `table` or `log`, each a
 * `kind` plus its own fields, never markup -- and is passed through as an
 * object so the server's validator is the one place the rules live. An absent
 * `target` means the marketplace; `emphasis` is `normal` (when absent),
 * `strong` or `warn`; `ttlSeconds` blanks the panel that long after the push,
 * absent for never.
 */
export interface WidgetPush {
  target?: WidgetTarget | null;
  key: string;
  title?: string | null;
  emphasis?: string | null;
  ttlSeconds?: number | null;
  content: Record<string, unknown>;
}

/**
 * One pushed widget as the server stored it.
 *
 * Identity is the marketplace, scope, participant and key: a push to the same
 * four replaces what was there. Every widget in a marketplace is cleared when
 * its session closes. `lastModifiedDate` is the last push, which is what
 * `ttlSeconds` counts from.
 */
export interface Widget {
  id: number | null;
  marketplaceId: number | null;
  scope: string | null;
  userId: number | null;
  key: string | null;
  title: string | null;
  emphasis: string | null;
  ttlSeconds: number | null;
  content: Record<string, unknown>;
  createdDate: Date | null;
  lastModifiedDate: Date | null;
}

export interface Holding {
  marketplaceId: number;
  sessionId: number;
  allocationId: number;
  ownerId: number;
  name: string | null;
  cash: number;
  availableCash: number;
  securities: Security[];
  /** The cash the session opened with; null when the response did not say. */
  initialCash: number | null;
  /**
   * Cash a manager's adjustments gave (+) or took (-), net, since the open:
   * in `cash`, but not made by trading, so the cash trading made is
   * `cash - initialCash - adjustedCash`. As `Security.adjustedUnits`.
   */
  adjustedCash?: number | null;
  /** The credit line the allotment gave; null when the response did not say. */
  initialCreditLimit?: number | null;
  /** The change adjustments made to the line, net; the line is the sum, as `creditLine()`. */
  adjustedCreditLimit?: number | null;
}

/**
 * The position in one market, or null if the holder has none.
 *
 * Was a throw. Having no position in a market is ordinary — it is what every
 * holding looks like before the first allocation — so asking is a question, not
 * a mistake, and an Error said the caller had erred when they had only asked.
 */
export function getSecurity(holding: Holding, marketId: number): Security | null {
  return holding.securities.find((s) => s.marketId === marketId) ?? null;
}

/**
 * Positions in market order, never null.
 *
 * Applied where a Holding is built, so `securities` is already ordered by the
 * time a caller sees it — reading it and reading `holdingUnits` cannot disagree,
 * and two holdings of the same positions compare the same way.
 */
export function orderedSecurities(securities: Security[] | null | undefined): Security[] {
  return [...(securities ?? [])].sort((a, b) => a.marketId - b.marketId);
}

/** The credit line as it stands: the allotment's and the changes to it; 0 is none. */
export function creditLine(holding: Holding): number {
  return (holding.initialCreditLimit ?? 0) + (holding.adjustedCreditLimit ?? 0);
}

/**
 * Approved, treating "not yet decided" as not approved.
 *
 * The third state is kept on the field and folded away here, at the point of
 * asking. Folding it in the parser would lose the difference between a pending
 * account and a suspended one for every caller at once.
 */
export function isApproved(account: Account): boolean {
  return account.approval === true;
}

export function holdingUnits(holding: Holding): number[] {
  return holding.securities.map((s) => s.units);
}

export interface Market {
  id: number;
  marketplaceId: number;
  name: string | null;
  description: string | null;
  symbol: string | null;
  privateMarket: boolean;
  priceMinimum: number;
  priceMaximum: number;
  priceTick: number;
  unitMinimum: number;
  unitMaximum: number;
  unitTick: number;
  /**
   * How it trades: {@link MARKET_MECHANISM_CONTINUOUS}, an order trading the
   * moment it crosses, or {@link MARKET_MECHANISM_CALL}, a call auction --
   * orders collect, and a call clears them all at one price. Continuous when
   * the server does not say.
   */
  mechanism: string;
  /** For a call market, the seconds between calls while the session is open, or null when only a manager calls it. */
  callIntervalSeconds: number | null;
  /** For a call market, whether what a call leaves unfilled waits for the next one. True when the server does not say. */
  callCarry: boolean;
  /**
   * The decimal places a price, the price tick and the price bounds carry: at
   * 2, a price of 5000 is 50.00. 2 when the server does not say;
   * `Decimals` converts.
   */
  priceDecimals: number;
  /**
   * The decimal places units, the unit tick and the unit bounds carry, and so
   * the grants and holdings of this market's asset: at 0 units are whole. 0
   * when the server does not say.
   */
  unitDecimals: number;
  /**
   * For a call market, what it shows of its book during the call:
   * {@link MARKET_CALL_BOOK_SEALED}, a participant's own orders only, or
   * {@link MARKET_CALL_BOOK_INDICATIVE}, also the price it would clear at now
   * and the volume ({@link CallIndicative}). Sealed when the server does not say.
   */
  callBook: string;
  /**
   * For a call market, who trades at the margin -- the one price level of the
   * long side a call cannot fill whole: {@link MARKET_RATIONING_TIME}, the
   * earlier order first; {@link MARKET_RATIONING_PRO_RATA}, each in proportion
   * to its units; or {@link MARKET_RATIONING_RANDOM}, in an order drawn from a
   * seed the call records. Better prices always trade whole. Time when the
   * server does not say, as every call cleared before fm-server 4.31.
   */
  callRationing: string;
  /**
   * For an {@link MARKET_MECHANISM_LMSR LMSR} market, b in units: how many
   * units bought move its price from one half to about 0.73. Null for any
   * other market; 20 for an LMSR market that does not say.
   */
  lmsrDepth: number | null;
  /**
   * For an LMSR market, how many of the curve's prices it shows each way
   * ({@link MarketCurve}). Null for any other market; 5 for one that does not say.
   */
  lmsrLevels: number | null;
  /**
   * For an LMSR market, the outcome group it is one of (fm-server 4.64): the
   * LMSR markets of a marketplace with the same number are n mutually
   * exclusive outcomes priced on one curve, their prices summing to one
   * ({@link outcomes}). Null for a market in no group (the server's 0) and
   * for any other market.
   */
  lmsrGroup: number | null;
  /**
   * For a continuous market, who of the orders resting at one price fills
   * when an incoming order cannot take them all: {@link MARKET_ALLOCATION_TIME},
   * the earlier first; {@link MARKET_ALLOCATION_PRO_RATA}, each in proportion
   * to its units; or {@link MARKET_ALLOCATION_SIZE}, the largest first. Better
   * prices always fill first. Time when the server does not say, as every
   * market matched before allocation rules.
   */
  allocationRule: string;
  /**
   * For a continuous market, whether it takes hidden and iceberg orders:
   * a limit order there may name `displayUnits`, the units the book shows of it
   * at a time. False when the server does not say, as no
   * market took them before.
   */
  hiddenOrders: boolean;
  /**
   * For a posted market ({@link isPosted}), how many seconds posting lasts.
   * Null when the manager ends it, and for any other market.
   */
  postingSeconds: number | null;
  /**
   * For a posted market, how many seconds shopping lasts, then the next round
   * begins. Null when the manager begins it, and for any other market.
   */
  shoppingSeconds: number | null;
  /**
   * For a posted market, how many seconds each shopper has alone, in a random
   * order. Null when everyone shops at once, and for any other market.
   */
  turnSeconds: number | null;
}

export const MARKET_MECHANISM_CONTINUOUS = "CONTINUOUS";
export const MARKET_MECHANISM_CALL = "CALL";
/**
 * The market trades against a house that prices it on the logarithmic
 * market scoring rule: every order fills at once, a unit at
 * a time at each unit's price on the curve, as far as its limit allows, and
 * the rest is cancelled. Nothing rests; {@link MarketCurve} shows the prices
 * where a book would be.
 */
export const MARKET_MECHANISM_LMSR = "LMSR";
/**
 * The market runs in rounds: sellers post a price each,
 * unseen; the posts are shown together and stand; buyers take them.
 * {@link MarketPhase} says where a round is.
 */
export const MARKET_MECHANISM_POSTED_OFFER = "POSTED_OFFER";
/** As {@link MARKET_MECHANISM_POSTED_OFFER}, with the sides swapped: buyers post, and sellers sell to them. */
export const MARKET_MECHANISM_POSTED_BID = "POSTED_BID";
export const MARKET_CALL_BOOK_SEALED = "SEALED";
export const MARKET_CALL_BOOK_INDICATIVE = "INDICATIVE";
/** A call's margin goes by time: the earlier order first, the last in part. */
export const MARKET_RATIONING_TIME = "TIME";
/**
 * A call's margin goes to each order there by its units, in whole steps of
 * the unit tick; what whole steps leave goes a step at a time to the largest
 * remainder, then the earlier order.
 */
export const MARKET_RATIONING_PRO_RATA = "PRO_RATA";
/**
 * A call's margin goes in an order drawn from a seed the call records
 * ({@link MarketCall.seed}), then as by time: the same book and seed clear to
 * the same trades.
 */
export const MARKET_RATIONING_RANDOM = "RANDOM";
/**
 * At one price in a continuous market, the earlier order fills first, the
 * last in part: how every market matched before allocation rules.
 */
export const MARKET_ALLOCATION_TIME = "TIME";
/**
 * At one price in a continuous market, each resting order fills by its units,
 * in whole steps of the unit tick; what whole steps leave goes a step at a
 * time to the largest remainder, then the earlier order. The incoming order's
 * owner's own orders are left out.
 */
export const MARKET_ALLOCATION_PRO_RATA = "PRO_RATA";
/**
 * At one price in a continuous market, the order with the most units left
 * fills first, the earlier on a tie, the last in part.
 */
export const MARKET_ALLOCATION_SIZE = "SIZE";

/**
 * Whether `market` is a call auction, where a crossing order rests until a
 * call rather than trading, and a participant sees only their own resting
 * orders.
 */
export function isCall(market: Market): boolean {
  return market.mechanism === MARKET_MECHANISM_CALL;
}

/**
 * Whether `market` trades against an LMSR house: an order fills at once at
 * the curve's prices and the rest is cancelled. `curve()` reads where it is,
 * and the stream delivers each move as a {@link MarketCurve}.
 */
export function isLmsr(market: Market): boolean {
  return market.mechanism === MARKET_MECHANISM_LMSR;
}

/**
 * Whether `market` runs in rounds of posting and shopping, a posted offer or a
 * posted bid. `marketPhase()` reads where it is, and the stream delivers each
 * change as a {@link MarketPhase}.
 */
export function isPosted(market: Market): boolean {
  return market.mechanism === MARKET_MECHANISM_POSTED_OFFER || market.mechanism === MARKET_MECHANISM_POSTED_BID;
}

/**
 * The outcomes `market` is priced with, as fm-server groups them
 * (fm-server 4.64): the LMSR markets of `markets` in its marketplace with its
 * `lmsrGroup`, itself among them, by id. Their prices sum to one before
 * rounding to the tick, and a trade in one moves them all. A market in no
 * group, or alone in its group, is a binary contract and its only outcome,
 * as is any market not LMSR.
 *
 * `markets` is the marketplace's markets, as `markets(marketplaceId)` reads them.
 */
export function outcomes(market: Market, markets: readonly Market[]): Market[] {
  const group = market.lmsrGroup;
  if (group === null) {
    return [market];
  }
  const found = markets
    .filter((m) => m.marketplaceId === market.marketplaceId && m.lmsrGroup === group)
    .sort((a, b) => a.id - b.id);
  return found.length < 2 ? [market] : found;
}

/**
 * Whether `market` is a call market that publishes the price its book would
 * clear at now: `indicative()` reads it, and the stream delivers each change
 * as a {@link CallIndicative}.
 */
export function showsIndicative(market: Market): boolean {
  return isCall(market) && market.callBook === MARKET_CALL_BOOK_INDICATIVE;
}

/**
 * One call of a call-auction market: when it was made, what made it, and
 * what it cleared.
 *
 * A call trades every crossing order in the market at one price: the price at
 * which the most units trade, then the one leaving the least imbalance, then
 * the midpoint of the range those span. Its trades arrive as orders, as every
 * trade does; this is the record of the call itself.
 */
export interface MarketCall {
  id: number;
  marketplaceId: number;
  marketId: number;
  sessionId: number;
  calledDate: Date | null;
  /** {@link MARKET_CALL_TRIGGER_MANUAL}, a manager's Clear now, or {@link MARKET_CALL_TRIGGER_INTERVAL}, the schedule. */
  trigger: string | null;
  /** The clearing price, or null when the book did not cross. */
  price: number | null;
  volume: number;
  /** Units bid at or above the price; every bid when nothing cleared. */
  demand: number;
  /** Units offered at or below the price; every ask when nothing cleared. */
  supply: number;
  buyOrders: number;
  sellOrders: number;
  /** Whether what it left unfilled waits for the next call. */
  carry: boolean;
  /**
   * Who traded at the margin: one of the `MARKET_RATIONING_*` rules, the
   * market's when the call was made. Time from a server older than rationing
   * (fm-server 4.31).
   */
  rationing: string;
  /**
   * For a {@link MARKET_RATIONING_RANDOM} call, the seed its margin was drawn
   * with; null for any other. Below 2^53, so a JavaScript number holds it
   * exactly: the same book and seed clear to the same trades.
   */
  seed: number | null;
  /**
   * The id of the first call of a Clear all, on every call it made together;
   * null for a call of one market (fm-server 4.48).
   */
  callGroup: number | null;
}

export const MARKET_CALL_TRIGGER_MANUAL = "MANUAL";
export const MARKET_CALL_TRIGGER_INTERVAL = "INTERVAL";

/**
 * What an indicative call market's book would clear at if it were called
 * now: the price and volume a call would make, and nothing of the orders
 * behind them.
 *
 * The server works it out after each batch of orders that touched the
 * market, and after each call, and publishes it only when it changed. Two
 * values can arrive out of order, so keep the one with the highest `seq` for
 * the session: read it on subscribe, then apply only values with a higher
 * `seq`.
 */
/**
 * A marketplace's current session, as `GET /marketplaces/current-sessions`
 * lists it: which session is current and its state, without the rest of the
 * session.
 */
export interface CurrentSession {
  marketplaceId: number;
  /** Its current session. */
  sessionId: number;
  /** That session's state: OPEN, PAUSED or CLOSED. */
  state: string;
}

/**
 * A replication package a paper cites, and every release's verdict on it:
 * the page a paper's QR code opens (`/r/<slug>`) reads this. Public: read it
 * with no account. Each fm-server release replays every package it carries
 * before it is released, so the newest verdict is the release the server
 * runs, and a miss can only be an older release's.
 */
export interface ReplicationPackage {
  /** The name in its page's address. */
  slug: string;
  /** What the page calls it. */
  title: string;
  /** The study, and what its rounds show; null when not given. */
  summary: string | null;
  /** The paper's citation; null when not given. */
  paper: string | null;
  /** The paper's address, null until it has one. */
  paperUrl: string | null;
  /** The DOI of the archived copy, null until it has one. */
  archiveDoi: string | null;
  /** The package itself (`package` on the wire). */
  file: ReplicationFile | null;
  /** Each release's verdict, newest first; empty before any. */
  verdicts: ReplicationVerdict[];
}

/** A replication package's zip: what it is and where it came from. */
export interface ReplicationFile {
  /** The zip's SHA-256, the same as its archived copy's. */
  sha256: string;
  bytes: number;
  /** Its format, e.g. `fm-replication-package/2`. */
  format: string;
  rounds: number;
  /** The participants trading in them; null when not recorded. */
  participants: number | null;
  /** The release its rounds were recorded on; null when not recorded. */
  recordedOn: ReplicationRelease | null;
}

/** A release of fm-server. */
export interface ReplicationRelease {
  /** Its version, e.g. `4.76.0`. */
  version: string;
  /** Its commit, abbreviated. */
  commit: string;
}

/**
 * What one release did with a replication package: it replayed the package on
 * the run the release was cut from, and of its rounds this many reproduced --
 * every holding, and the tape trade for trade. Every round reproduced is
 * `reproduced === rounds`.
 */
export interface ReplicationVerdict {
  version: string;
  /** Its commit, abbreviated. */
  commit: string;
  /** When it was released, as ISO date text (`2026-12-22`). */
  date: string;
  /** The package's rounds. */
  rounds: number;
  /** How many of them reproduced. */
  reproduced: number;
  /** The SHA-256 of the package it replayed. */
  packageSha256: string;
}

export interface CallIndicative {
  marketplaceId: number;
  marketId: number;
  /** The session whose book it is. */
  sessionId: number;
  /** The price the book would clear at, or null when nothing crosses. */
  price: number | null;
  /** Units that would trade there; 0 when nothing crosses. */
  volume: number;
  /** Rises with each change in the market; 0 for a value read before any was published. */
  seq: number;
  /** When it was worked out. */
  at: Date | null;
}

/** One price on an LMSR market's curve, and the units the house trades there. */
export interface Rung {
  /** The price, in the market's price steps. */
  price: number;
  units: number;
}

/**
 * Where an {@link MARKET_MECHANISM_LMSR LMSR} market is on its curve: the
 * prices shown where a book would be. They are computed from the house's
 * position, never resting orders, so an order at an ask buys there now.
 *
 * The server publishes it after each batch of orders that moved the market.
 * Two values can arrive out of order, so keep the one with the highest `seq`
 * for the session: read it on subscribe, then apply only values with a
 * higher `seq`.
 */
export interface MarketCurve {
  marketplaceId: number;
  marketId: number;
  /** The session it is the curve of. */
  sessionId: number;
  /** The house's net units sold; 0 is where every market opens, at one half. */
  q: number;
  /** b, in units: how many move the price from one half to about 0.73. */
  depth: number;
  /** The curve's price at q, the probability it says, on the market's tick. */
  price: number;
  /** The prices a participant buys at, nearest first, units merged at equal prices. */
  asks: Rung[];
  /** The prices a participant sells at, nearest first. */
  bids: Rung[];
  /** Rises with each move; 0 for a value read before any was published. */
  seq: number;
  /** When it was worked out. */
  at: Date | null;
}

/** One side posts prices, unseen by the others. */
export const MARKET_PHASE_POSTING = "POSTING";
/** The posts are shown and stand; the other side takes them. */
export const MARKET_PHASE_SHOPPING = "SHOPPING";

/**
 * Where a posted market ({@link isPosted}) is in its round.
 * While {@link MARKET_PHASE_POSTING}, one side posts a price each, unseen;
 * while {@link MARKET_PHASE_SHOPPING}, the posts are shown and stand, and the
 * other side takes them.
 *
 * The server publishes it at each change. Two values can arrive out of order,
 * so keep the one with the highest `seq` for the session. The stream's says how
 * many shop in turn and whose place it is, never who: read your own place with
 * `marketPhase()` once shopping begins, and it is your turn when `turn` reaches
 * it.
 */
export interface MarketPhase {
  marketplaceId: number;
  marketId: number;
  /** The session's original, which a pause and resume share. */
  sessionId: number;
  /** 1 for the session's first. */
  round: number;
  phase: string;
  /** Whether the session is open, so the times count down. */
  running: boolean;
  /** What is left of the phase; null when it has no time set. */
  remainingMs: number | null;
  /** The place of whoever shops now; null when all shop at once, or no turn is left. */
  turn: number | null;
  /** How many shop in turn; 0 when all shop at once. */
  turns: number;
  /** What is left of the turn; null when there is none. */
  turnRemainingMs: number | null;
  /** The reader's own place; null on the stream, and for someone not in the order. */
  yourTurn: number | null;
  /** Rises with each change. */
  seq: number;
  /** When this was so. */
  at: Date | null;
}

/**
 * The legal values for one dimension of a market: a range, and a step.
 *
 * A market has two of these, and the server enforces both the same way — a
 * value must lie within the bounds and satisfy `(value - minimum) % tick`.
 * Naming the pair is what stops `createMarket` taking six adjacent numbers,
 * where transposing the price tick and the unit minimum would post cleanly and
 * produce a market nobody could trade in.
 *
 * A `tick` of zero marks a fixed dimension: the bounds are equal and there is
 * one legal value.
 */
export interface TickGrid {
  minimum: number;
  maximum: number;
  tick: number;
}

/**
 * The usual unit dimension: whole units, one to a hundred, counted in steps of
 * `10^-unitDecimals`.
 *
 * Whole units, not smallest steps: at three unit decimals this is 1000 to
 * 100000 by 1000 -- the one to a hundred units a person means -- rather than
 * 0.001 to 0.100. At the default of 0 it is 1 to 100 by 1, what `createMarket`
 * uses when given none. Throws a `RangeError` for negative
 * `unitDecimals`, or one whose grid is beyond a safe integer.
 */
export function unitGrid(unitDecimals: number = Decimals.DEFAULT_UNIT_DECIMALS): TickGrid {
  if (!Number.isInteger(unitDecimals) || unitDecimals < 0) {
    throw new RangeError(`unitDecimals must be a non-negative integer, got ${unitDecimals}`);
  }
  const whole = 10 ** unitDecimals;
  if (!Number.isSafeInteger(whole * 100)) {
    throw new RangeError(`unitDecimals is too large: ${unitDecimals}`);
  }
  return { minimum: whole, maximum: whole * 100, tick: whole };
}

/** `value` moved down onto `grid`, clamped to it. */
export function gridRound(grid: TickGrid, value: number): number {
  return tickRound(value, grid.minimum, grid.maximum, grid.tick);
}

/**
 * A value moved down onto a bounded tick grid.
 *
 * The server applies this rule twice, to price and to units, spelling it the
 * same way both times: a value must lie within its bounds and satisfy
 * `(value - minimum) % tick`. So the grid is anchored at the *minimum*, not at
 * zero: with a floor of 110 and a tick of 25 the legal values are 110, 135, 160.
 *
 * The ceiling is the highest legal tick rather than `maximum` itself, and a
 * tick of zero marks a fixed dimension, with one legal value.
 */
export function tickRound(value: number, minimum: number, maximum: number, tick: number): number {
  if (tick <= 0) return Math.min(Math.max(value, minimum), maximum);

  const highest = minimum + Math.floor((maximum - minimum) / tick) * tick;
  const rounded = minimum + Math.floor((value - minimum) / tick) * tick;
  return Math.min(Math.max(rounded, minimum), highest);
}

/** `price` moved down to the nearest price this market will accept. */
export function priceRound(market: Market, price: number): number {
  return tickRound(price, market.priceMinimum, market.priceMaximum, market.priceTick);
}

/**
 * `units` moved down to the nearest size this market will accept.
 *
 * The counterpart to {@link priceRound}, which did not exist even though the
 * server checks units on exactly the same terms.
 */
export function unitRound(market: Market, units: number): number {
  return tickRound(units, market.unitMinimum, market.unitMaximum, market.unitTick);
}


export interface Marketplace {
  id: number;
  name: string | null;
  description: string | null;
  markets: Market[];
  /**
   * The decimal places cash, available cash, starting capital and payoffs
   * carry: at 2, cash of 5000 is 50.00. 2 when the server does not say.
   */
  cashDecimals: number;
  /**
   * The schedule its call markets share, in seconds, or null when each keeps
   * its own (fm-server 4.48).
   */
  callIntervalSeconds: number | null;
}

export const SESSION_STATE_INIT = "INIT";
export const SESSION_STATE_OPEN = "OPEN";
export const SESSION_STATE_PAUSED = "PAUSED";
export const SESSION_STATE_CLOSED = "CLOSED";

export interface Session {
  marketplaceId: number;
  allocationId: number;
  id: number;
  original: number;
  state: string | null;
  name: string | null;
  description: string | null;
  openDate: Date | null;
  closeDate: Date | null;
  createdDate: Date | null;
  lastModifiedDate: Date | null;
}

/**
 * Which way an order goes.
 *
 * A literal union rather than a TypeScript `enum`: the values stay ordinary
 * strings, so they serialise with no encoder, compare equal to the wire
 * spelling, and a caller who was passing `"BUY"` keeps working. A TS `enum`
 * would be a nominal type and would break every one of those.
 *
 * The invalid case still cannot be written -- `"BYU"` is a type error -- which
 * is what the old `ORDER_SIDE_BUY` constant could only suggest.
 */
export type OrderSide = "BUY" | "SELL";

/** The members, for callers who prefer a name to a literal. */
export const OrderSide = {
  BUY: "BUY",
  SELL: "SELL",
} as const satisfies Record<string, OrderSide>;

/**
 * What an order is: a bid or offer, or the withdrawal of one.
 *
 * There is no `MARKET`. A market order is a `LIMIT` whose time-in-force is
 * `IOC` and whose price is a cap from the book, which is what `submitMarket`
 * sends; naming a member the exchange does not have would suggest otherwise.
 */
export type OrderType = "LIMIT" | "CANCEL";

/**
 * How long what a limit order does not trade at once may rest (fm-server 4.30).
 * `GTC`, good till cancelled: the rest rests, as every order did before. `IOC`,
 * immediate or cancel: whatever crosses trades and the exchange cancels the
 * rest. `FOK`, fill or kill: every unit trades at once, or the order is refused
 * and nothing is written. A marketplace takes only the values its manager
 * lists; without a list, `GTC` alone.
 */
export type TimeInForce = "GTC" | "IOC" | "FOK";

export const TimeInForce = {
  GTC: "GTC",
  IOC: "IOC",
  FOK: "FOK",
} as const satisfies Record<string, TimeInForce>;

/** The time-in-force a response names, or null for none -- good till cancelled -- or one this version does not know. */
export function toTimeInForce(value: string | null | undefined): TimeInForce | null {
  const upper = value?.trim().toUpperCase();
  return upper === "GTC" || upper === "IOC" || upper === "FOK" ? upper : null;
}

/**
 * How `sendLimit` and `sendCancel` send a client's orders, chosen once, when it
 * connects. `"SOCKET"`, the default: each order goes out on the marketplace's
 * order socket at once, as a STOMP SEND, up to 64 unanswered. `"REST"`: orders
 * go as `POST .../orders/batch`, one request in flight; those sent while it is
 * out wait, and go together as the next. For a caller that cannot hold a
 * socket open. One route for the client's life, so its orders never take two
 * routes and overtake each other on the way (docs/SUBMIT-RATE.md, "Over REST").
 */
export type OrderRoute = "SOCKET" | "REST";

export const OrderType = {
  LIMIT: "LIMIT",
  CANCEL: "CANCEL",
} as const satisfies Record<string, OrderType>;

/**
 * The side a response names, or null if it names none or one this version does
 * not know.
 *
 * Deliberately lenient, and case-insensitive as the old comparisons were.
 * Refusing an unrecognised value would cost the caller a whole response -- an
 * order list, a holdings snapshot -- over one field they may not read.
 */
export function toSide(value: string | null | undefined): OrderSide | null {
  const upper = value?.trim().toUpperCase();
  return upper === "BUY" || upper === "SELL" ? upper : null;
}

/** Lenient for the same reason; the server has emitted `"MARKET"`. */
export function toOrderType(value: string | null | undefined): OrderType | null {
  const upper = value?.trim().toUpperCase();
  return upper === "LIMIT" || upper === "CANCEL" ? upper : null;
}

export interface Order {
  id: number;
  original: number;
  supplier: number;
  consumer: number | null;
  type: OrderType | null;
  side: OrderSide | null;
  units: number;
  price: number;
  ownerId: number | null;
  marketplaceId: number;
  sessionId: number;
  symbol: string | null;
  marketId: number;
  ownerTarget: string | null;
  clientDescription: string | null;
  /**
   * A private order's counterparty, by owner id: what a session's order
   * history carries in place of `ownerTarget`. Null for an untargeted order,
   * and wherever the server does not send it.
   */
  ownerTargetId: number | null;
  createdDate: Date | null;
  lastModifiedDate: Date | null;
  /**
   * Whether the order is the reader's own, as the server judged it for this
   * connection -- not derivable from ownerId when a manager views as a
   * participant. Null when the response did not say.
   */
  mine: boolean | null;
  /** The session the order was first placed in, when carried into a later one; null when not said. */
  originalSessionId: number | null;
  /**
   * The id the submitting client named the order with, as fm-server keeps it
   * on the order: what ties an order arriving on the stream to the one a
   * client sent over the socket. Null for an order sent without one.
   */
  submissionId: string | null;
  /**
   * How long what did not trade at once may rest: null for good till
   * cancelled, else IOC or FOK (fm-server 4.30). IOC on a CANCEL marks the one
   * the exchange wrote for an IOC order's rest.
   */
  timeInForce: TimeInForce | null;
  /**
   * What a limit order did on arrival, on the answer to its sender only: the
   * units it traded, their average price in the market's price units (null when
   * none traded), and for IOC the units the exchange cancelled. Null wherever
   * the server did not say -- every other order, a resend's answer, and any
   * server before 4.30.
   */
  filledUnits: number | null;
  averagePrice: number | null;
  cancelledUnits: number | null;
  /**
   * For a hidden or iceberg limit order, the units the book
   * shows of it at a time: 0 for a hidden order, which shows nothing. Null for
   * an order that shows every unit, and wherever the server does not say -- it
   * says only on the caller's own orders, or to a manager.
   */
  displayUnits: number | null;
  /**
   * Of the order's units, how many the book does not show; on a trade's leg
   * of a hidden or iceberg order, how many of its units traded came from its
   * hidden part (0 for one that took the book). Null as `displayUnits` is, and
   * on every ordinary leg, whatever it traded with.
   */
  hiddenUnits: number | null;
}

/**
 * A limit order to place: `submitLimit`'s arguments, as one value, for
 * `submitLimits` to take several of. The marketplace is the call's, and the
 * submission id is made when it is sent.
 */
export interface Limit {
  marketId: number;
  side: string;
  units: number;
  price: number;
  ownerTarget?: string;
  ownerTargetId?: number;
  clientDescription?: string;
}

/**
 * The best human label a person record carries: the trimmed full name, or the
 * email when there is no name.
 *
 * Every consumer of `users()` was writing this, because none of the three
 * fields it reads can be relied on alone — `firstName` and `lastName` are each
 * optional, and a person with neither still has to appear somewhere in a
 * report.
 *
 * Deliberately not `"Name <email>"`: that is a presentation choice, and a
 * caller who wants it can compose one from this and `email`.
 *
 * A function rather than a method because `Person` is a plain wire interface
 * here — Java puts this on the record and Python on the dataclass, which is
 * each language's own idiom for the same thing.
 *
 * @returns the full name, else the email, else null — and null only for a
 *   record carrying neither, which fm-server does not produce since email is
 *   the account key.
 */
export function displayName(person: Person): string | null {
  const name = `${(person.firstName ?? "").trim()} ${(person.lastName ?? "").trim()}`.trim();
  if (name) return name;
  const email = (person.email ?? "").trim();
  return email ? email : null;
}

export interface ClientConnection {
  marketplaceId: number;
  connectionId: number;
  ownerId: number;
  established: Date | null;
  terminated: Date | null;
  description: string | null;
  /**
   * The session the connection was attached during, or null when the
   * marketplace has never opened one. How a study works out who was present in
   * a finished run — which is not the same question as who is attached now, and
   * was silently unanswerable before 0.0.11.
   */
  sessionId: number | null;
}

export interface ManagerOtpEntry {
  userId: number;
  email: string | null;
  otp: string | null;
}

/**
 * One-time passcodes a manager mints on behalf of their users.
 *
 * Credentials, and short-lived: `expiresAt` is when the whole bundle stops
 * working, not a per-entry deadline. This is how a classroom signs in without
 * passwords being handed around, which is also why nothing here should be
 * logged.
 */
export interface ManagerOtpBundle {
  expiresAt: Date | null;
  otps: ManagerOtpEntry[];
}

/** The server's answer to an approval request. */
export interface Approval {
  account: Account | null;
  description: string | null;
  approve: boolean | null;
}

export interface Version {
  version: number;
}

export interface ConflictFailure {
  status: string | null;
  error: string | null;
  message: string | null;
  path: string | null;
  suggestedName: string | null;
}

/**
 * One parameter a robot declares.
 *
 * `min` and `max` are the robot's hard bounds -- what is physically valid, not
 * what suits a study -- and null when it declares none. A manager's range must
 * sit inside them. `defaultValue` is what the robot runs on unless configured;
 * the wire spells it `default`. `choices` are the only values the parameter
 * may take, e.g. a trader's `buyer` and `seller`; empty when the robot declares
 * none, as every parameter did before fm-server 4.61, and any value goes.
 */
export interface RobotParameter {
  name: string;
  label: string | null;
  description: string | null;
  type: string | null;
  valueType: string | null;
  required: boolean;
  defaultValue: string | null;
  unit: string | null;
  min: number | null;
  max: number | null;
  choices: string[];
}

/**
 * A robot's parameters, grouped by who may set them.
 *
 * A `platform` parameter -- a credential, an endpoint -- is never a manager's
 * to configure, and the server refuses one. A group the manifest leaves out is
 * empty.
 */
export interface RobotParameters {
  manager: RobotParameter[];
  user: RobotParameter[];
  platform: RobotParameter[];
}

/** What a robot declares about itself: its id, version and parameters. */
export interface RobotManifest {
  id: string;
  version: string | null;
  name: string | null;
  description: string | null;
  parameters: RobotParameters;
}

/**
 * The range a manager exposes to participants for one robot parameter.
 *
 * Both ends are inclusive. `step` is how the participant's control moves; the
 * server refuses a launch value outside the range, not one off the step.
 *
 * A control with no bounds at all (each null) is open: the parameter is not a
 * number -- a market symbol, or a group such as fm-maker's SIDE SYMBOL PRICE
 * rows -- and the participant chooses among what the marketplace has
 * (fm-server 4.61).
 */
export interface RobotParameterControl {
  min: number | null;
  max: number | null;
  step: number | null;
}

/**
 * How a manager has disposed of one robot parameter in one marketplace.
 *
 * `value` is always present. A null `control` means the value is fixed and the
 * participant's launch form shows it read-only; `exposed` is true exactly when
 * there is a control, bounded or open.
 */
export interface RobotParameterConfig {
  marketplaceId: number | null;
  robotId: string;
  paramName: string;
  value: string;
  control: RobotParameterControl | null;
  exposed: boolean;
}

/**
 * One robot the marketplace's robot host offers, as the marketplace sees it.
 *
 * `configuration` holds only the parameters a manager has disposed of; a
 * parameter with no entry runs on the manifest's default and is not shown to
 * participants.
 */
export interface MarketplaceRobot {
  manifest: RobotManifest;
  enabled: boolean;
  configuration: RobotParameterConfig[];
}

/**
 * Where a connection's refresh token is kept, for a caller that keeps it
 * outside the process: a sign-in saved in a file, shared by every run of a
 * command-line tool.
 *
 * fm-server takes a refresh token once and answers with the next; one presented
 * twice ends every token renewed from it. Called with `exchange` when the
 * client connects and each time its access token runs out, it reads the kept
 * refresh token, passes it to `exchange` -- once -- and keeps the one
 * `exchange` resolves to in its place, all under whatever lock its storage
 * needs:
 *
 * ```ts
 * const fm = await Flexemarkets.connect(null, endpoint, "my tool", {
 *   refreshTokens: async (exchange) => {
 *     await loginFile.withLock(async () =>
 *       loginFile.saveRefreshToken(await exchange(await loginFile.refreshToken())));
 *   },
 * });
 * ```
 */
export type RefreshTokens = (exchange: (refreshToken: string) => Promise<string>) => Promise<void>;

/**
 * Where a client says what it cannot keep to itself: a stream lost or
 * dropped, a frame it could not read, a sequence gap, a reseed that failed,
 * a desk handler that threw. Each is a warning, or an error when the desk is
 * left stale or will not update again.
 *
 * `console` is one, and the default. A host passes its own as
 * `options.logger` to {@link Flexemarkets.connect} to route all of it into
 * its own logs -- pino's and winston's loggers take these calls as they are:
 *
 * ```ts
 * const fm = await Flexemarkets.connect(null, null, "my robot", { logger: pino() });
 * ```
 *
 * The message comes first, then what it is about, such as the error thrown.
 * The typed hooks -- `Desk.onGap`, `onRecovery`, `onStreamDropped` -- are
 * where a caller acts on these; the logger is only where they are written.
 */
export interface Logger {
  warn(message: string, ...detail: unknown[]): void;
  error(message: string, ...detail: unknown[]): void;
}
