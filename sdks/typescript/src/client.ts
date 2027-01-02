/**
 * Flexemarkets API client.
 *
 * Port of fm.client (Python) / fm.Flexemarkets (Java).
 */

import { randomUUID } from "node:crypto";
import { readFileSync, existsSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { MARKET_ALLOCATION_TIME, MARKET_CALL_BOOK_SEALED, MARKET_RATIONING_TIME, MARKET_MECHANISM_CALL, MARKET_MECHANISM_CONTINUOUS, MARKET_MECHANISM_LMSR, creditLine, orderedSecurities, toOrderType, toSide, toTimeInForce, unitGrid } from "./types.js";
import { toInstant } from "./timestamps.js";
import { Decimals } from "./decimals.js";
import type {
  Account,
  Allotment,
  Assets,
  CallIndicative,
  ReplicationPackage,
  ReplicationRelease,
  MarketCurve,
  MarketPhase,
  Rung,
  CurrentSession,
  ClientConnection,
  Holding,
  ManagerOtpBundle,
  Market,
  MarketCall,
  Marketplace,
  Limit,
  Order,
  OrderRoute,
  ParticipantState,
  Person,
  Security,
  Session,
  TickGrid,
  Token,
  Widget,
  WidgetPush,
  MarketplaceRobot,
  RobotParameter,
  RobotParameterConfig,
  RefreshTokens,
  Logger,
  RobotParameterControl,
} from "./types.js";
import { EventListener, NO_SEQ, type EventCallback } from "./stomp.js";
import { OrderStream, PendingOrder, RECONNECT_MAX_MS } from "./order-stream.js";
import { RestOrderWindow } from "./rest-orders.js";
import {
  DefaultDesk,
  DeskHandle,
  type Desk,
  type Subscription,
} from "./desk.js";
import type { Snapshot } from "./snapshot.js";
import { Page } from "./page.js";
import { readVersion } from "./version.js";

const FM_NETWORK_CLIENT = `fm-sdk-typescript/${readVersion()}`;
export const DEFAULT_ENDPOINT = "https://api.flexemarkets.com";

/**
 * Where a credential carries a refresh token: a `refresh-token=` line in a
 * credential file, or the credential `refresh:<token>`.
 */
const REFRESH_TOKEN_PROPERTY = "refresh-token";
const REFRESH_TOKEN_PREFIX = "refresh:";

/**
 * The most traded legs fm-server answers in one read. The route `trades`
 * replaced had no limit; asking for the ceiling keeps as much of that as the
 * server allows.
 */
const MAX_TRADED_LEGS = 5000;

const BCRYPT_RE = /^\$2[abxy]?\$\d{2}\$[./A-Za-z0-9]{53}$/;
const JWT_RE = /^[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+\.[A-Za-z0-9\-_]+$/;
/** The `before` in a `Link` header's `rel="next"` target: where a page's older rows start. */
const NEXT_LINK = /<[^>]*[?&]before=(\d+)[^>]*>\s*;\s*rel="?next"?/;

// ---------------------------------------------------------------------------
// Errors
// ---------------------------------------------------------------------------

/**
 * Base of every Flexemarkets error.
 *
 * An error that is the server's answer carries it: `statusCode`, the `body` as
 * sent, and `reason`, the body's `error` -- `SESSION_CLOSED`, `ORDER_INVALID`,
 * `ACCOUNT_TOKEN_EXPIRED` -- which is what a caller branches on, where the
 * message is for people. All three are null for an error the SDK raised
 * itself, and `reason` is null when the body named no error.
 */
export class FlexemarketsError extends Error {
  statusCode: number | null = null;
  reason: string | null = null;
  body: string | null = null;
}
export class AuthenticationError extends FlexemarketsError {}
export class AuthorizationError extends FlexemarketsError {}
export class InvalidArgumentError extends FlexemarketsError {}

/**
 * An order the desk did not send, because fm-server would refuse it.
 *
 * Rejected by `Desk.submitLimit` when the session the desk holds is not open,
 * or the holding it holds does not grant the order's side in that market --
 * the two refusals fm-server answers with 400 `SESSION_CLOSED` and
 * `ORDER_NOT_ALLOWED`, which `reason` names. An {@link InvalidArgumentError},
 * so a caller catching the server's answer catches this too.
 * `flexemarkets.desk(id, { refuseLocally: false })` sends every order instead.
 */
export class OrderRefusedLocallyError extends InvalidArgumentError {
  constructor(
    readonly reason: "SESSION_CLOSED" | "ORDER_NOT_ALLOWED",
    message: string,
  ) {
    super(message);
  }
}
export class ConnectionFailedError extends FlexemarketsError {}
export class ConfigurationError extends FlexemarketsError {}

/**
 * An order was sent and no answer to it can now arrive.
 *
 * Not a refusal: fm-server may well have placed it. Thrown for an order sent
 * over the socket that was still unanswered when its stream closed. Placing it
 * again under a new submission risks holding the position twice; read the
 * book, or the orders, to learn whether it stands. `submissionId` is the id it
 * was sent under, which the order carries if it was placed.
 */
export class OrderOutcomeUnknownError extends FlexemarketsError {
  constructor(message: string, readonly submissionId: string | null = null) {
    super(message);
  }
}

/**
 * A response the SDK has no better name for, carrying its status and body.
 *
 * The fallback. A status with a meaning worth acting on gets its own type —
 * {@link AuthenticationError}, {@link ConflictError} — and this is what is
 * left, so a caller can read the status rather than parse a message.
 */
export class HttpError extends FlexemarketsError {
  constructor(
    readonly statusCode: number,
    readonly body: string,
  ) {
    super(`HTTP ${statusCode}: ${body}`);
  }
}

/**
 * The call could not be completed: the transport failed, or the response was
 * not something the SDK could read.
 *
 * Distinct from {@link HttpError}, which means the server answered and the
 * answer was an error. This means there was no usable answer at all — a
 * malformed body.
 */
export class ApiError extends FlexemarketsError {}

/**
 * The most orders one `POST .../orders/batch` carries: fm-server's limit.
 * {@link Flexemarkets.submitLimits}
 * sends a longer list as several requests, one after the other.
 */
export const MOST_BATCHED = 64;

/** A 409. The Java and Python SDKs have raised this since the admin surface landed. */
export class ConflictError extends FlexemarketsError {}

/**
 * An account name was taken, and the server proposed another.
 *
 * A subclass of {@link ConflictError} rather than a sibling, so a caller that
 * handles conflicts generally still catches this one. The suggestion is worth
 * surfacing rather than retrying blindly: it is the name the account would end
 * up known by.
 */
export class AccountNameConflictError extends ConflictError {
  constructor(
    message: string,
    readonly requestedName: string,
    readonly suggestedName: string | null,
  ) {
    super(message);
  }
}

/**
 * A user could not be deleted because they still own marketplace data —
 * orders or allotments. Deleting them would orphan it, so the server refuses;
 * the caller has to decide what happens to the data first.
 */
export class PersonHasMarketplaceDataError extends ConflictError {
  constructor(
    message: string,
    readonly userId: number,
  ) {
    super(message);
  }
}

// ---------------------------------------------------------------------------
// JSON → type helpers
// ---------------------------------------------------------------------------

type JsonObject = Record<string, unknown>;

export function parsePerson(data: JsonObject | null | undefined): Person | null {
  if (!data) return null;
  requireObject(data);
  return {
    id: (data.id as number) ?? 0,
    accountId: (data.accountId as number) ?? 0,
    firstName: (data.firstName as string) ?? null,
    lastName: (data.lastName as string) ?? null,
    email: (data.email as string) ?? null,
    roles: (data.roles as string[]) ?? [],
    accountOwner: (data.accountOwner as boolean) ?? false,
    createdDate: toInstant(data.createdDate as string),
    lastModifiedDate: toInstant(data.lastModifiedDate as string),
    lastSignedIn: toInstant(data.lastSignedIn as string),
    lastSignInMethod: (data.lastSignInMethod as string) ?? null,
  };
}

/** An answer that must be an account: parseAccount reads no account as null, as a signed-in person may have none. */
function anAccount(data: JsonObject | null | undefined): Account {
  const account = parseAccount(data);
  if (account === null) throw new ApiError("Failed to parse the response body: expected an account, got nothing");
  return account;
}

/** An answer that must be a person; see {@link anAccount}. */
function aPerson(data: JsonObject | null | undefined): Person {
  const person = parsePerson(data);
  if (person === null) throw new ApiError("Failed to parse the response body: expected a person, got nothing");
  return person;
}

export function parseAccount(data: JsonObject | null | undefined): Account | null {
  if (!data) return null;
  requireObject(data);
  return {
    id: (data.id as number) ?? null,
    name: (data.name as string) ?? null,
    description: (data.description as string) ?? null,
    owner: parsePerson(data.owner as JsonObject),
    approval: (data.approval as boolean | null) ?? null,
    approvalDescription: (data.approvalDescription as string) ?? null,
    createdDate: toInstant(data.createdDate as string),
    lastModifiedDate: toInstant(data.lastModifiedDate as string),
  };
}

export function parseToken(data: JsonObject): Token {
  requireObject(data);
  return {
    requestUrl: (data.requestUrl as string) ?? null,
    person: parsePerson(data.person as JsonObject),
    account: parseAccount(data.account as JsonObject),
    token: (data.token as string) ?? null,
  };
}

export function parseSecurity(data: JsonObject): Security {
  requireObject(data);
  return {
    marketId: (data.marketId as number) ?? 0,
    units: (data.units as number) ?? 0,
    availableUnits: (data.availableUnits as number) ?? 0,
    shortUnits: shortUnitsOf(data),
    canBuy: (data.canBuy as boolean) ?? false,
    canSell: (data.canSell as boolean) ?? false,
    initialUnits: (data.initialUnits as number | null) ?? null,
    adjustedUnits: (data.adjustedUnits as number | null) ?? null,
    adjustedShortUnits: (data.adjustedShortUnits as number | null) ?? null,
    canQuote: (data.canQuote as boolean) ?? true,
  };
}

/**
 * The floor, from whichever response produced the position. `shortUnits`
 * (the allotments path, or a position written back) is the floor as it
 * stands; fm-server's Asset sends the grant's allowance and what
 * adjustments moved it by, separately, and the floor is their sum.
 */
function shortUnitsOf(data: JsonObject): number {
  if (data.shortUnits != null) {
    return data.shortUnits as number;
  }
  return ((data.initialShortUnits as number) ?? 0) + ((data.adjustedShortUnits as number) ?? 0);
}

export function parseMarket(data: JsonObject): Market {
  requireObject(data);
  return {
    id: (data.id as number) ?? 0,
    marketplaceId: (data.marketplaceId as number) ?? 0,
    name: (data.name as string) ?? null,
    description: (data.description as string) ?? null,
    symbol: (data.symbol as string) ?? null,
    privateMarket: (data.privateMarket as boolean) ?? false,
    priceMinimum: (data.priceMinimum as number) ?? 0,
    priceMaximum: (data.priceMaximum as number) ?? 0,
    priceTick: (data.priceTick as number) ?? 0,
    unitMinimum: (data.unitMinimum as number) ?? 0,
    unitMaximum: (data.unitMaximum as number) ?? 0,
    unitTick: (data.unitTick as number) ?? 0,
    mechanism: (data.mechanism as string) || MARKET_MECHANISM_CONTINUOUS,
    callIntervalSeconds: (data.callIntervalSeconds as number) ?? null,
    callCarry: data.callCarry !== false,
    priceDecimals: (data.priceDecimals as number) ?? Decimals.DEFAULT_PRICE_DECIMALS,
    unitDecimals: (data.unitDecimals as number) ?? Decimals.DEFAULT_UNIT_DECIMALS,
    callBook: (data.callBook as string) || MARKET_CALL_BOOK_SEALED,
    callRationing: (data.callRationing as string) || MARKET_RATIONING_TIME,
    allocationRule: (data.allocationRule as string) || MARKET_ALLOCATION_TIME,
    hiddenOrders: data.hiddenOrders === true,
    postingSeconds: (data.postingSeconds as number) ?? null,
    shoppingSeconds: (data.shoppingSeconds as number) ?? null,
    turnSeconds: (data.turnSeconds as number) ?? null,
    ...lmsrSettings(data),
  };
}

/**
 * An LMSR market's depth and levels, the server's 20 and 5 when it does not say; null for any other market.
 * Its outcome group, null for none (the server's 0) and for any market not LMSR, as fm-server reads its own.
 */
function lmsrSettings(data: JsonObject): { lmsrDepth: number | null; lmsrLevels: number | null; lmsrGroup: number | null } {
  if (data.mechanism !== MARKET_MECHANISM_LMSR) {
    return { lmsrDepth: (data.lmsrDepth as number) ?? null, lmsrLevels: (data.lmsrLevels as number) ?? null, lmsrGroup: null };
  }
  const group = (data.lmsrGroup as number) ?? null;
  return {
    lmsrDepth: (data.lmsrDepth as number) ?? 20,
    lmsrLevels: (data.lmsrLevels as number) ?? 5,
    lmsrGroup: group !== null && group > 0 ? group : null,
  };
}

export function parseCurrentSession(data: JsonObject): CurrentSession {
  requireObject(data);
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    state: (data.state as string) ?? "",
  };
}

function parseReplicationRelease(data: unknown): ReplicationRelease | null {
  if (data === null || data === undefined) return null;
  const d = data as JsonObject;
  return { version: (d.version as string) ?? "", commit: (d.commit as string) ?? "" };
}

export function parseReplicationPackage(data: JsonObject): ReplicationPackage {
  requireObject(data);
  const file = data.package as JsonObject | null | undefined;
  return {
    slug: (data.slug as string) ?? "",
    title: (data.title as string) ?? "",
    summary: (data.summary as string) ?? null,
    paper: (data.paper as string) ?? null,
    paperUrl: (data.paperUrl as string) ?? null,
    archiveDoi: (data.archiveDoi as string) ?? null,
    file: file == null ? null : {
      sha256: (file.sha256 as string) ?? "",
      bytes: (file.bytes as number) ?? 0,
      format: (file.format as string) ?? "",
      rounds: (file.rounds as number) ?? 0,
      participants: (file.participants as number) ?? null,
      recordedOn: parseReplicationRelease(file.recordedOn),
    },
    verdicts: ((data.verdicts as JsonObject[] | null) ?? []).map((v) => ({
      version: (v.version as string) ?? "",
      commit: (v.commit as string) ?? "",
      date: (v.date as string) ?? "",
      rounds: (v.rounds as number) ?? 0,
      reproduced: (v.reproduced as number) ?? 0,
      packageSha256: (v.packageSha256 as string) ?? "",
    })),
  };
}

export function parseCallIndicative(data: JsonObject): CallIndicative {
  requireObject(data);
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

export function parseMarketCurve(data: JsonObject): MarketCurve {
  requireObject(data);
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    marketId: (data.marketId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    q: (data.q as number) ?? 0,
    depth: (data.depth as number) ?? 0,
    price: (data.price as number) ?? 0,
    asks: rows(data.asks ?? []).map(parseRung),
    bids: rows(data.bids ?? []).map(parseRung),
    seq: (data.seq as number) ?? 0,
    at: toInstant(data.at as string),
  };
}

export function parseMarketPhase(data: JsonObject): MarketPhase {
  requireObject(data);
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

function parseRung(data: JsonObject): Rung {
  return { price: (data.price as number) ?? 0, units: (data.units as number) ?? 0 };
}

export function parseMarketCall(data: JsonObject): MarketCall {
  requireObject(data);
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

export function parseMarketplace(data: JsonObject): Marketplace {
  requireObject(data);
  return {
    id: (data.id as number) ?? 0,
    name: (data.name as string) ?? null,
    description: (data.description as string) ?? null,
    markets: rows(data.markets ?? []).map(parseMarket),
    cashDecimals: (data.cashDecimals as number) ?? Decimals.DEFAULT_CASH_DECIMALS,
    callIntervalSeconds: (data.callIntervalSeconds as number) ?? null,
  };
}

export function parseSession(data: JsonObject): Session {
  requireObject(data);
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

export function parseOrder(data: JsonObject): Order {
  requireObject(data);
  // Every field below has a default, so an answer naming no order read as
  // order 0, which a robot then kept as resting or cancelled.
  if (!Number.isInteger(data.id)) throw new ApiError("Failed to parse the response body: an order with no id");
  return {
    id: data.id as number,
    original: (data.original as number) ?? 0,
    supplier: (data.supplier as number) ?? 0,
    consumer: (data.consumer as number | null) ?? null,
    type: toOrderType(data.type as string),
    side: toSide(data.side as string),
    units: (data.units as number) ?? 0,
    price: (data.price as number) ?? 0,
    ownerId: (data.ownerId as number) ?? null,
    marketplaceId: (data.marketplaceId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    symbol: (data.symbol as string) ?? null,
    marketId: (data.marketId as number) ?? 0,
    ownerTarget: (data.ownerTarget as string) ?? null,
    clientDescription: (data.clientDescription as string) ?? null,
    ownerTargetId: (data.ownerTargetId as number | null) ?? null,
    createdDate: toInstant(data.createdDate as string),
    lastModifiedDate: toInstant(data.lastModifiedDate as string),
    mine: (data.mine as boolean | null) ?? null,
    originalSessionId: (data.originalSessionId as number | null) ?? null,
    submissionId: (data.submissionId as string | null) ?? null,
    timeInForce: toTimeInForce(data.timeInForce as string),
    filledUnits: (data.filledUnits as number | null) ?? null,
    averagePrice: (data.averagePrice as number | null) ?? null,
    cancelledUnits: (data.cancelledUnits as number | null) ?? null,
    displayUnits: (data.displayUnits as number | null) ?? null,
    hiddenUnits: (data.hiddenUnits as number | null) ?? null,
  };
}

export function parseParticipantState(data: JsonObject): ParticipantState {
  requireObject(data);
  return {
    marketplaceId: (data.marketplaceId as number) ?? null,
    allocationId: (data.allocationId as number) ?? null,
    ownerId: (data.ownerId as number) ?? null,
    ownerEmail: (data.ownerEmail as string) ?? null,
    fields: { ...((data.fields as Record<string, unknown>) ?? {}) },
  };
}

function numberOrNull(value: unknown): number | null {
  return value === null || value === undefined ? null : Number(value);
}

function parseRobotParameter(data: JsonObject): RobotParameter {
  requireObject(data);
  return {
    name: (data.name as string) ?? "",
    label: (data.label as string) ?? null,
    description: (data.description as string) ?? null,
    type: (data.type as string) ?? null,
    valueType: (data.valueType as string) ?? null,
    // The robots write "required": null for a parameter that is not.
    required: data.required === true,
    defaultValue: (data.default as string) ?? null,
    unit: (data.unit as string) ?? null,
    min: numberOrNull(data.min),
    max: numberOrNull(data.max),
    // A server before 4.61 sends no choices.
    choices: Array.isArray(data.choices) ? (data.choices as unknown[]).map(String) : [],
  };
}

/** A control's bound: a number, or null on an open control, which has none. */
function _bound(value: unknown): number | null {
  return value === null || value === undefined ? null : Number(value);
}

export function parseRobotParameterConfig(data: JsonObject): RobotParameterConfig {
  requireObject(data);
  const control = (data.control as JsonObject | null | undefined) ?? null;
  return {
    marketplaceId: (data.marketplaceId as number) ?? null,
    robotId: (data.robotId as string) ?? "",
    paramName: (data.paramName as string) ?? "",
    value: (data.value as string) ?? "",
    control: control === null
      ? null
      : { min: _bound(control.min), max: _bound(control.max), step: _bound(control.step) },
    exposed: data.exposed === true,
  };
}

export function parseMarketplaceRobot(data: JsonObject): MarketplaceRobot {
  requireObject(data);
  const manifest = (data.manifest as JsonObject) ?? {};
  const groups = (manifest.parameters as JsonObject) ?? {};
  const group = (name: string) => rows(groups[name] ?? []).map(parseRobotParameter);
  return {
    manifest: {
      id: (manifest.id as string) ?? "",
      version: (manifest.version as string) ?? null,
      name: (manifest.name as string) ?? null,
      description: (manifest.description as string) ?? null,
      parameters: { manager: group("manager"), user: group("user"), platform: group("platform") },
    },
    enabled: data.enabled === true,
    configuration: rows(data.configuration ?? []).map(parseRobotParameterConfig),
  };
}

export function parseWidget(data: JsonObject): Widget {
  requireObject(data);
  return {
    id: (data.id as number) ?? null,
    marketplaceId: (data.marketplaceId as number) ?? null,
    scope: (data.scope as string) ?? null,
    userId: (data.userId as number) ?? null,
    key: (data.key as string) ?? null,
    title: (data.title as string) ?? null,
    emphasis: (data.emphasis as string) ?? null,
    ttlSeconds: (data.ttlSeconds as number) ?? null,
    content: { ...((data.content as Record<string, unknown>) ?? {}) },
    createdDate: toInstant(data.createdDate as string),
    lastModifiedDate: toInstant(data.lastModifiedDate as string),
  };
}

/**
 * The wire form of a push: the target nested, nothing null.
 *
 * Absent rather than null so the body reads as the server documents it -- a
 * marketplace target is `{"scope":"MARKETPLACE"}`, with no userId.
 */
function widgetPushJson(push: WidgetPush): JsonObject {
  const body: JsonObject = { key: push.key, content: push.content };
  if (push.target != null) {
    body.target = push.target.userId != null
      ? { scope: push.target.scope, userId: push.target.userId }
      : { scope: push.target.scope };
  }
  if (push.title != null) body.title = push.title;
  if (push.emphasis != null) body.emphasis = push.emphasis;
  if (push.ttlSeconds != null) body.ttlSeconds = push.ttlSeconds;
  return body;
}

function parseAllotment(data: JsonObject): Allotment {
  requireObject(data);
  // The server spells the nested capital "capital" on some responses and
  // "assets" on others, and the positions inside it "grants" or "securities".
  const assetsRaw = (data.assets as JsonObject) ?? (data.capital as JsonObject) ?? null;
  let assets: Assets | null = null;
  if (assetsRaw) {
    const securitiesRaw =
      (assetsRaw.grants as JsonObject[]) ?? (assetsRaw.securities as JsonObject[]) ?? [];
    assets = {
      id: (assetsRaw.id as number) ?? null,
      name: (assetsRaw.name as string) ?? null,
      cash: (assetsRaw.cash as number) ?? 0,
      securities: orderedSecurities(rows(securitiesRaw).map(parseSecurity)),
      creditLimit: (assetsRaw.creditLimit as number | null) ?? null,
    };
  }
  return {
    id: (data.id as number) ?? null,
    allocationId: (data.allocationId as number) ?? null,
    marketplaceId: (data.marketplaceId as number) ?? null,
    ownerId: (data.ownerId as number) ?? null,
    name: (data.name as string) ?? null,
    assets,
  };
}

/**
 * Encode a holding as the allotment `/allocations` reads.
 *
 * The positions go out as `grants`. That is the server's own field name, and
 * it is the one thing here that fails silently: send `securities` and the
 * server finds no grants, creates the allocation with the cash and no
 * positions, and answers 200 — an experiment whose participants hold nothing.
 */
function holdingToAllotment(marketplaceId: number, holding: Holding): JsonObject {
  return {
    marketplaceId,
    ownerId: holding.ownerId,
    name: holding.name,
    assets: {
      name: holding.name,
      cash: holding.cash,
      // The line as it stands goes with the position; none is left off, so an older server meets nothing new.
      ...(creditLine(holding) > 0 ? { creditLimit: creditLine(holding) } : {}),
      grants: holding.securities.map((s) => ({
        marketId: s.marketId,
        units: s.units,
        availableUnits: s.availableUnits,
        shortUnits: s.shortUnits,
        canBuy: s.canBuy,
        canSell: s.canSell,
        canQuote: s.canQuote ?? true,
      })),
    },
  } as unknown as JsonObject;
}

/**
 * An allotment predates the session it will be opened under, so sessionId is 0;
 * nothing has been committed against it, so availableCash equals cash.
 */
function allotmentsToHoldings(allotments: Allotment[]): Holding[] {
  return allotments.map((a) => {
    const cash = a.assets?.cash ?? 0;
    return {
      marketplaceId: a.marketplaceId ?? 0,
      sessionId: 0,
      allocationId: a.allocationId ?? 0,
      ownerId: a.ownerId ?? 0,
      name: a.name,
      cash,
      availableCash: cash,
      securities: a.assets?.securities ?? [],
      // As in Java and Python: a holding built from an allotment does not carry the opening value.
      initialCash: null,
      initialCreditLimit: a.assets?.creditLimit ?? null,
    };
  });
}

export function parseHolding(data: JsonObject): Holding {
  requireObject(data);
  const securitiesRaw =
    (data.securities as JsonObject[]) ?? (data.assets as JsonObject[]) ?? [];
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    sessionId: (data.sessionId as number) ?? 0,
    allocationId: (data.allocationId as number) ?? 0,
    ownerId: (data.ownerId as number) ?? 0,
    name: (data.name as string) ?? null,
    cash: (data.cash as number) ?? 0,
    availableCash: (data.availableCash as number) ?? 0,
    securities: orderedSecurities(rows(securitiesRaw).map(parseSecurity)),
    initialCash: (data.initialCash as number | null) ?? null,
    adjustedCash: (data.adjustedCash as number | null) ?? null,
    initialCreditLimit: (data.initialCreditLimit as number | null) ?? null,
    adjustedCreditLimit: (data.adjustedCreditLimit as number | null) ?? null,
  };
}


export function parseConnection(data: JsonObject): ClientConnection {
  requireObject(data);
  return {
    marketplaceId: (data.marketplaceId as number) ?? 0,
    connectionId: (data.id as number) ?? (data.connectionId as number) ?? 0,
    ownerId: (data.ownerId as number) ?? 0,
    established: toInstant(data.established as string),
    terminated: toInstant(data.terminated as string),
    description: (data.description as string) ?? null,
    sessionId: (data.sessionId as number) ?? null,
  };
}

/**
 * The orders in a snapshot answer, which is a bare JSON array or a failure.
 *
 * Only the array is read because the V1 route never sent anything else:
 * `GET /api/v1/marketplaces/{id}/orders` has always answered a bare array, and
 * 0.4 requires fm-server 4.6.3. The HAL envelopes earlier SDKs tolerated
 * belonged to the routes 0.4 no longer calls.
 *
 * Anything else throws rather than reading as empty. An empty snapshot is the
 * failure that hid twice before: `Desk` seeded an empty book, filled it from
 * live deltas, and looked plausible.
 *
 * @throws ApiError when the answer is not a JSON array
 */
export function ordersOf(data: unknown): JsonObject[] {
  if (!Array.isArray(data)) {
    const kind = data === null || data === undefined ? "null" : typeof data;
    throw new ApiError(`The orders snapshot answer was not a list of orders: got ${kind}`);
  }
  return data as JsonObject[];
}

/**
 * The price a market order caps at: the worst price in the visible book it
 * needs to fill `units` -- others' orders on the opposite side of this market,
 * best first -- or every one of them when there are fewer. Null when that side
 * is empty. The caller's own orders are left out: a match with oneself is a
 * cancel, not a trade.
 *
 * Not the market's extreme: the cash check prices every unit at the limit, and
 * would refuse buys the trader can afford.
 */
export function marketCap(book: readonly Order[], marketId: number, side: string, units: number): number | null {
  // The side must be named. This was the complement of buy rather than a test
  // for sell, so a null side priced the order as the most aggressive *sell*
  // the market accepts. submitMarket is public API and takes the side straight
  // from its caller, so that turned a missing argument into a real order
  // crossing the wrong side of the book.
  const resolved = toSide(side);
  if (resolved === null) {
    throw new Error(`A market order must name its side; got: ${side}`);
  }
  const opposite = resolved === "BUY" ? "SELL" : "BUY";
  const others = book
    .filter((o) => o.marketId === marketId && o.side === opposite && o.type === "LIMIT" && o.mine !== true)
    .sort((a, b) => (resolved === "BUY" ? a.price - b.price : b.price - a.price));
  let cap: number | null = null;
  let left = units;
  for (const order of others) {
    cap = order.price;
    left -= order.units;
    if (left <= 0) break;
  }
  return cap;
}

// ---------------------------------------------------------------------------
// Credential / configuration helpers
// ---------------------------------------------------------------------------

function isValidToken(value: string): boolean {
  return BCRYPT_RE.test(value) || JWT_RE.test(value);
}

export function server(endpoint: string): string {
  // Locate "/api" in the path, not in the scheme/host. A host like
  // "https://api.flexemarkets.com" otherwise matches at the "//api" of the
  // host and truncates the base URL to "https://api" (unresolvable). Skip
  // past the scheme + host before searching for the "/api" path segment.
  const scheme = endpoint.indexOf("://");
  const pathStart = scheme >= 0 ? endpoint.indexOf("/", scheme + 3) : 0;
  const idx = pathStart < 0 ? -1 : endpoint.indexOf("/api", pathStart);

  if (idx >= 0) return endpoint.substring(0, idx + 4);

  // An endpoint naming only a server gets the API root appended rather than
  // being handed back as it stands. Returned unchanged, every URL built from
  // it was a segment short: sign-in POSTed to <host>/tokens, which the server
  // answers 404 "No static resource tokens". DEFAULT_ENDPOINT is exactly that
  // shape -- it has to be, since marketplaceEndpoint appends
  // "/api/marketplaces/<id>" to it -- so a client with nothing configured
  // could not sign in at all.
  return endpoint.endsWith("/") ? `${endpoint}api` : `${endpoint}/api`;
}

/**
 * The marketplace an endpoint names, from its last path segment.
 *
 * With no marketplace configured the endpoint is the bare default host, so
 * the error says that, and how to name a marketplace.
 */
export function resourceId(endpoint: string): number {
  const trimmed = endpoint.replace(/\/+$/, "");
  const last = trimmed.substring(trimmed.lastIndexOf("/") + 1);
  if (/^\d+$/.test(last)) {
    return parseInt(last, 10);
  }
  throw new ConfigurationError(
    `No marketplace to run in: the endpoint ${endpoint} names none. ` +
      "Use a marketplace id or <server>/api/marketplaces/<id> as the endpoint: " +
      "pass it in, or set FM_API_URL or endpoint= in ~/.fm/endpoint to either.",
  );
}

/**
 * A bare marketplace id resolves to that marketplace on the default host.
 *
 * FM_URL overrides the host, which is what makes the id form usable against a
 * development server. Java has honoured it since the id form existed; this did
 * not, so `-E 123` could only ever mean production here -- the same flag, in
 * the same documented example, doing different things per language.
 */
function marketplaceEndpoint(marketplaceId: string): string {
  const host = process.env.FM_URL || DEFAULT_ENDPOINT;
  return `${host}/api/marketplaces/${marketplaceId}`;
}

/**
 * Resolve an `--endpoint` value to config overrides. A bare marketplace id
 * (e.g. "2540") resolves to that marketplace on the default production host; a
 * file is loaded as Java-style properties; anything else is treated as a full
 * URL. Development environments give a full URL when localhost is wanted.
 */
export function resolveEndpoint(endpoint: string): Record<string, string> {
  if (/^\d+$/.test(endpoint)) {
    return { endpoint: marketplaceEndpoint(endpoint) };
  }
  if (existsSync(endpoint)) {
    return loadPropertiesFile(endpoint);
  }
  return { endpoint };
}

export function loadPropertiesFile(path: string): Record<string, string> {
  const props: Record<string, string> = {};
  if (!existsSync(path)) return props;
  const content = readFileSync(path, "utf-8");
  for (const line of content.split("\n")) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eqIdx = trimmed.indexOf("=");
    if (eqIdx >= 0) {
      props[trimmed.substring(0, eqIdx).trim()] = trimmed.substring(eqIdx + 1).trim();
    }
  }
  return props;
}

/**
 * `path`, with a leading `~/` read as the home directory.
 *
 * `~` is the shell's: a path a program passes is taken as written, so
 * `connect("~/.fm/credential")` looked for a directory named `~` and refused
 * the credential. Only `~/` is read; `~user` is left alone.
 */
function fromHome(path: string): string {
  return path.startsWith("~/") ? join(homedir(), path.slice(2)) : path;
}

export function loadConfig(): Record<string, string> {
  const config: Record<string, string> = {};

  const fmDir = join(homedir(), ".fm");
  Object.assign(config, loadPropertiesFile(join(fmDir, "credential")));
  Object.assign(config, loadPropertiesFile(join(fmDir, "endpoint")));

  const envUrl = process.env.FM_API_URL;
  if (envUrl) config.endpoint = envUrl;

  if (!config.endpoint) config.endpoint = DEFAULT_ENDPOINT;

  return config;
}

// ---------------------------------------------------------------------------
// Response handling
// ---------------------------------------------------------------------------

/**
 * What the server said, rather than the envelope it said it in.
 *
 * Failures arrive as `{"error","message","path","shortDigest","status"}` and
 * the message is the only part a caller can act on. Falls back to the raw
 * body when it does not parse, since that is when the caller most needs to
 * see what came back. As the Java SDK's `_detail`, which had this fix alone:
 * here a refused sign-in said only "Authentication failed.", and a refused
 * order carried the whole JSON document.
 */
export function detail(body: string): string {
  if (!body || !body.trim()) return "(no response body)";
  try {
    const parsed: unknown = JSON.parse(body);
    if (parsed !== null && typeof parsed === "object" && !Array.isArray(parsed)) {
      const message = (parsed as { message?: unknown }).message;
      if (typeof message === "string" && message.trim()) return message;
    }
  } catch {
    // not JSON: report it as it came
  }
  return body;
}

/**
 * The body of a successful answer, parsed. A 200 that is not JSON -- an edge
 * proxy's HTML error page, a truncated body -- is an answer the SDK cannot
 * read, so it is an {@link ApiError}, as in the Java SDK, rather than a bare
 * SyntaxError escaping past a caller who catches FlexemarketsError.
 */
function readBody(body: string): any {
  try {
    return JSON.parse(body);
  } catch {
    throw new ApiError("Failed to parse the response body");
  }
}

/**
 * A list answer, or {@link ApiError} if this one is not a list of objects. Valid
 * JSON of the wrong shape is as unreadable as JSON that is not valid, and a
 * caller catching FlexemarketsError is told so either way.
 */
function rows(data: unknown): JsonObject[] {
  if (!Array.isArray(data) || !data.every(isObject)) {
    throw new ApiError("Failed to parse the response body: expected a list of objects");
  }
  return data as JsonObject[];
}

function isObject(data: unknown): boolean {
  return typeof data === "object" && data !== null && !Array.isArray(data);
}

/**
 * Every parser starts here. Reading a field of null threw a TypeError past a
 * caller catching FlexemarketsError; of a number, a string or a list it read
 * undefined, and handed back an order with nothing in it.
 */
function requireObject(data: unknown): void {
  if (!isObject(data)) throw new ApiError("Failed to parse the response body: expected an object");
}

/** The `error` a failure body names, or null when it names none. */
function reasonIn(body: string): string | null {
  try {
    const parsed = JSON.parse(body) as unknown;
    const error = typeof parsed === "object" && parsed !== null ? (parsed as { error?: unknown }).error : null;
    return typeof error === "string" && error !== "" ? error : null;
  } catch {
    return null;
  }
}

/** `error`, carrying the answer it came from. */
function answered<E extends FlexemarketsError>(error: E, statusCode: number, body: string): E {
  error.statusCode = statusCode;
  error.body = body;
  error.reason = reasonIn(body);
  return error;
}

/** `error`, carrying the answer `from` carried. */
function answeredAs<E extends FlexemarketsError>(error: E, from: FlexemarketsError): E {
  error.statusCode = from.statusCode;
  error.body = from.body;
  error.reason = from.reason;
  return error;
}

function checkResponse(response: Response, body: string): void {
  const status = response.status;
  if (status >= 200 && status < 300) return;
  throw refused(status, body);
}

/**
 * The error for a refusal with this status and failure body. REST reads the
 * status off the response; the socket's ORDER-REJECTED carries it in the body.
 * One mapping, so an order refused either way throws the same thing.
 */
export function refused(status: number, body: string): FlexemarketsError {
  if (status === 400) return answered(new InvalidArgumentError("Invalid request: " + detail(body)), status, body);
  if (status === 401) return answered(new AuthenticationError("Authentication failed: " + detail(body)), status, body);
  if (status === 403) return answered(new AuthorizationError("Not permitted: " + detail(body)), status, body);
  if (status === 409) return answered(new ConflictError(body), status, body);
  if (status >= 500) return answered(new ConnectionFailedError(body), status, body);
  return answered(new HttpError(status, body), status, body);
}

/** The server's proposed alternative name, when a 409 body carries one. */
function suggestedNameIn(body: string): string | null {
  try {
    const parsed = JSON.parse(body) as { suggestedName?: string };
    return parsed.suggestedName ?? null;
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// Flexemarkets client
// ---------------------------------------------------------------------------

/** A 401 that says the token ran out, as distinct from one that is wrong. */
async function tokenExpired(resp: Response): Promise<boolean> {
  if (resp.status !== 401) return false;
  try {
    const body = JSON.parse(await resp.clone().text()) as Record<string, unknown>;
    return body.error === "ACCOUNT_TOKEN_EXPIRED";
  } catch {
    return false;
  }
}

/**
 * Whether a request failed with no answer from the server: the connection
 * refused, reset or closed before or while the response came, which fetch
 * says with a TypeError of these two messages and nothing more specific, or
 * no answer within {@link REQUEST_TIMEOUT_MS}.
 */
function exchangeLost(e: unknown): e is Error {
  return (e instanceof TypeError && (e.message === "fetch failed" || e.message === "terminated"))
    || (e instanceof Error && e.name === "TimeoutError");
}

/**
 * What a lost exchange is thrown as: an {@link ApiError} carrying it as its
 * cause, as in the Java and Python SDKs, rather than a bare TypeError escaping
 * past a caller who catches FlexemarketsError.
 */
function transportFailure(e: unknown): unknown {
  if (!exchangeLost(e)) return e;
  const why = e.cause instanceof Error ? `${e.message}: ${e.cause.message}` : e.message;
  return new ApiError(`HTTP request failed: ${why}`, { cause: e });
}

/**
 * Whether it is worth sending again: the answer was lost, as distinct from an
 * ApiError for an answer that came and could not be read.
 */
function answerLost(e: unknown): boolean {
  return e instanceof ApiError && exchangeLost(e.cause);
}

/** The body of an answer, which can be lost as well after its headers came. */
async function bodyOf(resp: Response): Promise<string> {
  try {
    return await resp.text();
  } catch (e) {
    throw transportFailure(e);
  }
}

/** How long a request may take, start to finish, before it is given up. */
export const REQUEST_TIMEOUT_MS = 30_000;

/** The timeout in force: {@link REQUEST_TIMEOUT_MS}, unless a test has shortened it. */
export const requestTimeout = { ms: REQUEST_TIMEOUT_MS };

/**
 * fetch, given up after {@link REQUEST_TIMEOUT_MS} unless the caller passed a
 * signal of its own. fetch has no timeout: a request whose answer never came
 * waited for ever, where the Python and Java SDKs give up at 30 s -- and a
 * robot stalled on one order stopped trading without a word.
 */
async function fetchWithin(url: string, init: RequestInit): Promise<Response> {
  try {
    return await fetch(url, { ...init, signal: init.signal ?? AbortSignal.timeout(requestTimeout.ms) });
  } catch (e) {
    throw transportFailure(e);
  }
}

/** A path with its numeric ids as `{id}`, so each marketplace's call is one route. */
export function supersededRoute(path: string): string {
  return path.replace(/\/\d+(?=\/|$)/g, "/{id}");
}

/** What a client says of a superseded route: since when, and its successor if a `Link` names one. */
export function supersededWarning(route: string, deprecation: string, link: string | null): string {
  let warning = `fm-server has superseded ${route}`;
  const since = /^\s*@(\d+)\s*$/.exec(deprecation);
  const date = since === null ? null : new Date(Number(since[1]) * 1000);
  if (date !== null && !Number.isNaN(date.getTime())) warning += ` since ${date.toISOString().slice(0, 10)}`;
  const successor = link === null ? null : /<([^>]*)>\s*;[^,]*\brel\s*=\s*"?successor-version"?/.exec(link);
  if (successor !== null) warning += `; its successor is ${successor[1]}`;
  return `${warning}. It answers until it is removed: upgrade fm-sdk before then.`;
}

export class Flexemarkets {
  private readonly _clientDescription: string;
  private readonly _endpoint: string;
  private readonly _baseUrl: string;
  /**
   * The sign-in this client presents, replaced whole when an expired one is
   * renewed (see {@link _renewToken}); the bearer header is derived from it,
   * so `token()` and every request agree on which token is current.
   */
  private _tokenObj: Token;
  /**
   * Kept only to sign in again when the token runs out: a password, or a
   * refresh token, which each renewal replaces with the one it hands back.
   * Null for a client given only an access token.
   */
  private _credentials: Record<string, string> | null = null;
  private _renewing: Promise<boolean> | null = null;
  /** Where the caller keeps the refresh token, in place of `_credentials`; null when it does not. */
  private _refreshTokens: RefreshTokens | null = null;
  /** Where this client's desks write what they cannot keep to themselves; see {@link Logger}. */
  _logger: Logger = console;
  /** The routes already said to be superseded, as {@link supersededRoute}s: once each. */
  private _supersededWarned = new Set<string>();
  private _account!: Account;
  private _user!: Person;
  private _eventListener: EventListener | null = null;

  private constructor(
    endpoint: string,
    baseUrl: string,
    tokenObj: Token,
    clientDescription: string,
    private readonly _orderRoute: OrderRoute = "SOCKET",
  ) {
    this._endpoint = endpoint;
    this._baseUrl = baseUrl;
    this._tokenObj = tokenObj;
    this._clientDescription = clientDescription;
  }

  /**
   * Connect to the Flexemarkets API.
   *
   * `options.orderRoute` is how {@link sendLimit} and {@link sendCancel} send
   * this client's orders, for its whole life: `"SOCKET"`, the default, or
   * `"REST"`, batches over REST for a caller that cannot hold a socket open
   * (see {@link OrderRoute}).
   *
   * `options.refreshTokens` is where a sign-in kept outside the process is
   * kept -- a login file every run of a tool shares -- in place of a
   * credential: the client renews through it at connect and each time its
   * access token runs out, so a refresh token is never presented twice (see
   * {@link RefreshTokens}). It takes the place of every credential, the
   * argument's and `~/.fm/credential`'s.
   *
   * `options.logger` is where this client's desks write what they cannot keep
   * to themselves -- a stream dropped, a sequence gap, a reseed that failed --
   * in place of `console`, the default (see {@link Logger}).
   */
  static async connect(
    credential?: string | null,
    endpoint?: string | null,
    clientDescription?: string | null,
    options: { orderRoute?: OrderRoute | string; refreshTokens?: RefreshTokens; logger?: Logger } = {},
  ): Promise<Flexemarkets> {
    const desc = clientDescription ?? "Unspecified client";
    const logger = options.logger ?? console;
    if (typeof logger.warn !== "function" || typeof logger.error !== "function") {
      throw new InvalidArgumentError("logger needs warn and error methods, as console has");
    }
    const orderRoute = (options.orderRoute ?? "SOCKET").trim().toUpperCase();
    if (orderRoute !== "SOCKET" && orderRoute !== "REST") {
      throw new InvalidArgumentError(`orderRoute is SOCKET or REST, not '${options.orderRoute}'`);
    }
    const config = loadConfig();
    const keeper = options.refreshTokens ?? null;
    if (keeper !== null && credential != null) {
      throw new ConfigurationError("refreshTokens takes the place of a credential; pass one or the other");
    }
    if (keeper !== null) {
      for (const key of ["account", "email", "password", "token", REFRESH_TOKEN_PROPERTY]) {
        delete config[key];
      }
    }

    if (credential != null) {
      // A credential the caller names replaces the one ~/.fm/credential holds,
      // whole: a refresh token left over from it would be the one the client
      // signs in with, and every client on the machine would present it (#8).
      for (const key of ["account", "email", "password", "token", REFRESH_TOKEN_PROPERTY]) {
        delete config[key];
      }
      if (credential.startsWith(REFRESH_TOKEN_PREFIX) && credential.slice(REFRESH_TOKEN_PREFIX.length).trim()) {
        config[REFRESH_TOKEN_PROPERTY] = credential.slice(REFRESH_TOKEN_PREFIX.length);
      } else if (existsSync(fromHome(credential))) {
        Object.assign(config, loadPropertiesFile(fromHome(credential)));
      } else if (isValidToken(credential)) {
        config.token = credential;
      } else {
        throw new ConfigurationError(
          `Invalid credential: '${credential}' is not a file or token.`,
        );
      }
    }

    if (endpoint != null) {
      Object.assign(config, resolveEndpoint(endpoint));
    }

    const ep = config.endpoint ?? DEFAULT_ENDPOINT;
    const baseUrl = server(ep);

    // Authenticate
    const tokenObj = keeper !== null
      ? await renewThroughKeeper(baseUrl, keeper)
      : await signIn(baseUrl, config, desc);

    const fm = new Flexemarkets(ep, baseUrl, tokenObj, desc, orderRoute);
    fm._logger = logger;
    if (keeper !== null) {
      fm._refreshTokens = keeper;
    } else if (config[REFRESH_TOKEN_PROPERTY]?.trim()) {
      // The same object, not a copy: each renewal writes the refresh token it
      // was handed back into it, and the next presents that one.
      fm._credentials = config as Record<string, string>;
    } else if (config.account && config.email && config.password && !(config.token && isValidToken(config.token))) {
      fm._credentials = { ...config } as Record<string, string>;
    }
    fm._account = tokenObj.account!;
    fm._user = tokenObj.person!;

    return fm;
  }

  // -- properties ------------------------------------------------------------

  get account(): Account {
    return this._account;
  }

  get accountId(): number {
    return this._account.id!;
  }

  get accountName(): string {
    return this._account.name!;
  }

  get user(): Person {
    return this._user;
  }

  get userId(): number {
    return this._user.id;
  }

  get endpointUrl(): string {
    return this._endpoint;
  }

  get endpointMarketplaceId(): number {
    return resourceId(this._endpoint);
  }

  // -- internal HTTP helpers -------------------------------------------------

  /** What the previous call cost, waiting to ride on the next as Client-Timing. */
  private _lastTiming: string | null = null;

  /**
   * Every call the client makes, timed: it carries what the previous call cost
   * -- `rtt=<ns>`, and `;net=<ns>` when the server's `Server-Timing: st=` said
   * its own share -- the format the Java SDK and the web app send, so a robot's
   * latency shows in the Connections view. Each figure arrives one call late,
   * since a round trip is not known until its own request has gone; taken
   * rather than read, so it is reported once; net= left out rather than zero
   * when the server's share is unknown. Measured to the response headers; a
   * call that throws records nothing. _fetch sends through this, so a resend
   * after renewing the token is timed as its own call.
   */
  private async _timedFetch(url: string, init: RequestInit): Promise<Response> {
    const headers = new Headers(init.headers);
    const timing = this._lastTiming;
    this._lastTiming = null;
    if (timing !== null) headers.set("Client-Timing", timing);
    const started = process.hrtime.bigint();
    const resp = await fetchWithin(url, { ...init, headers });
    const rtt = process.hrtime.bigint() - started;
    const served = /st=(\d+)/.exec(resp.headers.get("Server-Timing") ?? "");
    this._lastTiming = served
      ? `rtt=${rtt};net=${rtt > BigInt(served[1]) ? rtt - BigInt(served[1]) : 0n}`
      : `rtt=${rtt}`;
    return resp;
  }

  private _authHeaders(): Record<string, string> {
    return { Authorization: this._bearerToken };
  }

  /** The Authorization header for the current sign-in. */
  private get _bearerToken(): string {
    return `Bearer ${this._tokenObj.token}`;
  }

  /**
   * fetch with this client's token; if it has expired, renew it once and send
   * again. Tokens live 24 hours, so a robot that ran longer ended the first
   * time it asked for anything after that, or looped on the refusal.
   */
  private async _fetch(url: string, init: RequestInit): Promise<Response> {
    const presented = this._bearerToken;
    let resp = await this._timedFetch(url, init);
    if ((await tokenExpired(resp)) && (await this._renewToken(presented))) {
      const headers = { ...(init.headers as Record<string, string>), Authorization: this._bearerToken };
      resp = await this._timedFetch(url, { ...init, headers });
    }
    this._warnIfSuperseded(init.method ?? "GET", url, resp);
    return resp;
  }

  /**
   * Say once per route that the server has superseded it.
   *
   * fm-server marks a route it means to remove with `Deprecation` (RFC 9745)
   * and, where it can name one, a `Link` to its successor. The route answers
   * until it is removed, so this line is how a robot's owner hears of it
   * first, from their own logs rather than from a robot that stopped.
   */
  private _warnIfSuperseded(method: string, url: string, resp: Response): void {
    const deprecation = resp.headers.get("Deprecation");
    if (deprecation === null) return;
    const route = `${method.toUpperCase()} ${supersededRoute(new URL(url).pathname)}`;
    if (this._supersededWarned.has(route)) return;
    this._supersededWarned.add(route);
    this._logger.warn(supersededWarning(route, deprecation, resp.headers.get("Link")));
  }

  /**
   * Sign in again with the credentials this client was made with. False when
   * it was given a token rather than credentials, or the sign-in fails; the
   * caller then answers with the refusal it had. `presented` is the header
   * the refused request or stream connect carried: one another caller has
   * already replaced is not renewed again, and concurrent callers share one
   * sign-in.
   */
  private async _renewToken(presented: string): Promise<boolean> {
    if (this._credentials === null && this._refreshTokens === null) return false;
    if (presented !== this._bearerToken) return true;
    if (this._renewing === null) {
      this._renewing = (async () => {
        try {
          // A keeper that cannot read or keep its token fails the renewal as a refusal does.
          this._tokenObj = this._refreshTokens !== null
            ? await renewThroughKeeper(this._baseUrl, this._refreshTokens)
            : await signIn(this._baseUrl, this._credentials!, this._clientDescription);
          return true;
        } catch {
          return false;
        } finally {
          this._renewing = null;
        }
      })();
    }
    return this._renewing;
  }

  private async _get(url: string): Promise<JsonObject> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      headers: {
        ...this._authHeaders(),
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
      },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return readBody(body);
  }

  /**
   * GET helper that returns the parsed body bundled with the
   * `x-fm-as-of-seq` response header so callers (notably Desk)
   * can correlate the snapshot with the WS delta stream. Returns
   * `Snapshot.NO_SEQ` when the header is absent.
   */
  private async _getSnapshot(url: string): Promise<{ data: JsonObject; asOfSeq: number }> {
    const { data, headers } = await this._getRead(url);
    const raw = headers.get("x-fm-as-of-seq");
    const asOfSeq = raw === null ? NO_SEQ : Number.parseInt(raw, 10);
    return { data, asOfSeq: Number.isFinite(asOfSeq) ? asOfSeq : NO_SEQ };
  }

  /** GET a body the answer needs a response header beside: a snapshot's sequence, a page's next link. */
  private async _getRead(url: string): Promise<{ data: JsonObject; headers: Headers }> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      headers: {
        ...this._authHeaders(),
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
      },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return { data: readBody(body), headers: resp.headers };
  }

  /**
   * A page of a collection: `url` with `?limit=` and `?before=`, and the
   * `before` of the page after it read from the `Link: <...>; rel="next"` the
   * server sends while older rows remain.
   */
  private async _page<T>(url: string, limit: number, before: number | undefined,
                         parse: (row: JsonObject) => T): Promise<Page<T>> {
    const paged = `${url}${url.includes("?") ? "&" : "?"}limit=${limit}${before === undefined ? "" : `&before=${before}`}`;
    const { data, headers } = await this._getRead(paged);
    const next = NEXT_LINK.exec(headers.get("link") ?? "");
    return new Page(rows(data).map(parse), next === null ? null : Number.parseInt(next[1], 10));
  }

  /** PATCH with a JSON body -- the shape every session transition takes. */
  private async _patch(url: string, json: unknown): Promise<JsonObject> {
    return this._sendJson("PATCH", url, json);
  }

  /** PUT with a JSON body -- a robot parameter's configuration, say. */
  private async _put(url: string, json: unknown): Promise<JsonObject> {
    return this._sendJson("PUT", url, json);
  }

  private async _sendJson(method: string, url: string, json: unknown): Promise<JsonObject> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      method,
      headers: {
        ...this._authHeaders(),
        "Content-Type": "application/json",
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
      },
      body: JSON.stringify(json),
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return readBody(body);
  }

  /**
   * GET returning the body verbatim, for endpoints that answer with something
   * other than JSON — the holdings download is a CSV, and JSON.parse dies on
   * the header row.
   */
  private async _getText(url: string): Promise<string> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      headers: {
        ...this._authHeaders(),
        Accept: "text/csv, */*",
        "User-Agent": FM_NETWORK_CLIENT,
      },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return body;
  }

  private async _post(url: string, json: unknown, headers: Record<string, string> = {}): Promise<JsonObject> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      method: "POST",
      headers: {
        ...this._authHeaders(),
        "Content-Type": "application/json",
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
        ...headers,
      },
      body: JSON.stringify(json),
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return readBody(body);
  }

  // -- administration --------------------------------------------------------

  /*
   * Creating accounts and users, approving them, deleting them, and minting
   * one-time passcodes. fm-server's administrative surface, for the
   * tools that set up and run a class.
   *
   * Several are destructive and one issues credentials. They need an admin or
   * manager and the server answers 401/403 otherwise, which is the only
   * guard: possessing the method is not possessing the right.
   */

  /**
   * Register a new account and its owner, returning the owner's token.
   *
   * The owner's credentials go out as `ownerEmail`/`ownerPassword`. Sending
   * `email`/`password` instead creates an account with an owner the server
   * cannot sign in as.
   *
   * `accepted` names the legal documents the owner accepts, document to
   * version, as the server's legal pages show them: `{ terms: "1.0",
   * privacy: "1.1" }`. A server that publishes Terms of Service refuses a
   * sign-up without them. Nothing fills it in for the owner: an acceptance
   * sent without the person's say is not one.
   */
  async signup(
    accountName: string,
    email: string,
    password: string,
    firstName?: string | null,
    lastName?: string | null,
    accepted?: Readonly<Record<string, string>> | null,
  ): Promise<Token> {
    const url = this._v1("/accounts");
    try {
      const data = await this._post(url, {
        accountName,
        ownerEmail: email,
        ownerPassword: password,
        firstName: firstName ?? null,
        lastName: lastName ?? null,
        accepted: accepted ? { ...accepted } : null,
      });
      return parseToken(data);
    } catch (e) {
      // A taken name, with the server's proposed alternative. Raised as its
      // own type so a caller can offer the suggestion rather than parsing it
      // back out of a generic conflict.
      if (e instanceof ConflictError) {
        const suggested = suggestedNameIn(e.message);
        throw answeredAs(new AccountNameConflictError(
          `Account name '${accountName}' is taken` +
            (suggested === null ? "" : `; server suggests '${suggested}'`),
          accountName,
          suggested,
        ), e);
      }
      throw e;
    }
  }

  /**
   * Approve an account by name, returning it as it now stands.
   *
   * V1 approves an account by id; the name is looked up in the account list
   * first, so callers keep naming the account they signed up.
   */
  async approveAccount(accountName: string): Promise<Account> {
    const account = (await this.accounts()).find((a) => a.name === accountName);
    if (account === undefined) {
      throw new InvalidArgumentError(`No account named '${accountName}'`);
    }
    const data = await this._post(this._v1(`/accounts/${account.id}/approvals`), { approve: true });
    return anAccount(data.account as JsonObject);
  }

  /** One account by id. */
  async accountById(accountId: number): Promise<Account> {
    return anAccount(await this._get(this._v1(`/accounts/${accountId}`)));
  }

  /** One user by id. */
  async userById(userId: number): Promise<Person> {
    return aPerson(await this._get(this._v1(`/users/${userId}`)));
  }

  /**
   * The names of the participants a caller may target: `GET participants`,
   * names only. A row carries the user id too, for a manager; not needed here.
   */
  async identifiers(marketplaceId: number): Promise<string[]> {
    return rows(await this._get(`${this._marketplace(marketplaceId)}/participants`)).map((r) => r.name as string);
  }

  /** Delete the caller's own account. Its own route, not accounts/{yourId}. */
  async deleteMyAccount(): Promise<void> {
    await this._delete(this._v1("/accounts/me"));
  }

  /** Every account on the server. Admin-only. */
  async accounts(): Promise<Account[]> {
    const data = await this._get(this._v1("/accounts"));
    return rows(data).map(anAccount);
  }

  /**
   * A page of `accounts()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async accountsPage(limit: number, before?: number): Promise<Page<Account>> {
    return this._page(this._v1("/accounts"), limit, before, anAccount);
  }

  /** Delete an account. Destructive, and takes its users with it. */
  async deleteAccount(accountId: number): Promise<void> {
    await this._delete(this._v1(`/accounts/${accountId}`));
  }

  /** Create a user in the caller's account. */
  async createUser(
    email: string,
    password: string,
    firstName: string,
    lastName: string,
    roles: string[] = [],
  ): Promise<Person> {
    const user = { email, password, firstName, lastName, roles };
    const data = await this._create((key) => this._post(this._v1("/users"), user, key));
    return aPerson(data);
  }

  /** Delete a user. Destructive. */
  async deleteUser(userId: number): Promise<void> {
    try {
      await this._delete(this._v1(`/users/${userId}`));
    } catch (e) {
      // The user still owns orders or allotments. Deleting them would orphan
      // it, so the server refuses and the caller has to decide what happens to
      // the data first.
      if (e instanceof ConflictError) {
        throw answeredAs(new PersonHasMarketplaceDataError(
          `User ${userId} has marketplace data and cannot be deleted.`,
          userId,
        ), e);
      }
      throw e;
    }
  }

  /** Create an empty marketplace. See also {@link createMarketplaceFromJson}. */
  /** Delete a marketplace, and with it its sessions and their history. */
  async deleteMarketplace(marketplaceId: number): Promise<void> {
    await this._delete(this._marketplace(marketplaceId));
  }

  /**
   * Add a market to a marketplace.
   *
   * Both dimensions are the caller's. The server enforces units as it does
   * prices: it refuses an order that is not on the tick. Omitting `units`
   * gives 1 to 100 in steps of 1.
   */
  async createMarket(
    marketplaceId: number,
    symbol: string,
    name: string,
    price: TickGrid,
    units: TickGrid = unitGrid(),
    privateMarket = false,
  ): Promise<Market> {
    return parseMarket(await this._create((key) => this._post(`${this._marketplace(marketplaceId)}/markets`, {
      symbol,
      name,
      priceMinimum: price.minimum,
      priceMaximum: price.maximum,
      priceTick: price.tick,
      unitMinimum: units.minimum,
      unitMaximum: units.maximum,
      unitTick: units.tick,
      privateMarket,
    }, key)));
  }

  /**
   * Add a call-auction market to a marketplace: orders collect, crossed or
   * not, and a call clears them all at one price.
   *
   * Calls come from the market's schedule, every `intervalSeconds` while a
   * session is open, or from a manager's {@link clearNow}; null leaves only
   * the latter. `carry` is whether what a call leaves unfilled waits for the
   * next one rather than being cancelled. A call market cannot be private, so
   * there is no flag for it here; the server refuses the combination.
   *
   * `callBook` is what the book shows during the call:
   * {@link MARKET_CALL_BOOK_SEALED}, a participant's own orders only, or
   * {@link MARKET_CALL_BOOK_INDICATIVE}, also the price it would clear at now
   * and the volume. Left out, the server makes it sealed. Needs fm-server
   * 4.17; an older one ignores it.
   *
   * `callRationing` is who trades when the long side's last price level
   * cannot all trade: {@link MARKET_RATIONING_TIME}, the earlier order first;
   * {@link MARKET_RATIONING_PRO_RATA}, each order there by its units; or
   * {@link MARKET_RATIONING_RANDOM}, in an order drawn from a seed each call
   * records. Left out, the server rations by time. Needs fm-server 4.31; an
   * older one ignores it.
   */
  async createCallMarket(
    marketplaceId: number,
    symbol: string,
    name: string,
    price: TickGrid,
    units: TickGrid = unitGrid(),
    intervalSeconds: number | null = null,
    carry = true,
    callBook?: string,
    callRationing?: string,
  ): Promise<Market> {
    return parseMarket(await this._create((key) => this._post(`${this._marketplace(marketplaceId)}/markets`, {
      symbol,
      name,
      priceMinimum: price.minimum,
      priceMaximum: price.maximum,
      priceTick: price.tick,
      unitMinimum: units.minimum,
      unitMaximum: units.maximum,
      unitTick: units.tick,
      privateMarket: false,
      mechanism: MARKET_MECHANISM_CALL,
      callIntervalSeconds: intervalSeconds,
      callCarry: carry,
      ...(callBook === undefined ? {} : { callBook }),
      ...(callRationing === undefined ? {} : { callRationing }),
    }, key)));
  }

  /**
   * Add an LMSR market: it trades against a house that prices it on the
   * logarithmic market scoring rule, so it works with one participant. Every
   * order fills at once, a unit at a time at each unit's price on the curve, as
   * far as its limit allows, and the rest is cancelled. It opens at one half;
   * `price` must include one half, and its units are whole, from 1 to
   * `unitMaximum` in steps of 1.
   *
   * `depth` is b, 1 to 200 units: how many units bought move the price from
   * one half to about 0.73; `levels` how many of the curve's prices it shows
   * each way, 1 to 20. Left out, the server makes them 20 and 5.
   *
   * `group` makes it one outcome of a group (fm-server 4.64): the LMSR
   * markets of a marketplace with the same number above 0 are n mutually
   * exclusive outcomes priced on one curve, opening at 1/n, their prices
   * summing to one. Give every outcome the same `depth`; each one's `price`
   * must include 1/n rather than one half. Left out, or 0, it is in no group.
   * The server refuses a market joining a group with markets while a session
   * is open or paused, as it reprices the outcomes already there.
   */
  async createLmsrMarket(
    marketplaceId: number,
    symbol: string,
    name: string,
    price: TickGrid,
    unitMaximum: number,
    depth?: number,
    levels?: number,
    group?: number,
  ): Promise<Market> {
    return parseMarket(await this._create((key) => this._post(`${this._marketplace(marketplaceId)}/markets`, {
      symbol,
      name,
      priceMinimum: price.minimum,
      priceMaximum: price.maximum,
      priceTick: price.tick,
      unitMinimum: 1,
      unitMaximum,
      unitTick: 1,
      privateMarket: false,
      mechanism: MARKET_MECHANISM_LMSR,
      ...(depth === undefined ? {} : { lmsrDepth: depth }),
      ...(levels === undefined ? {} : { lmsrLevels: levels }),
      ...(group === undefined ? {} : { lmsrGroup: group }),
    }, key)));
  }

  /**
   * Mint one-time passcodes for the given users.
   *
   * These are credentials: not to be logged, not to be persisted, and
   * delivered to the person they belong to.
   */
  async managerOtpBundle(userIds: number[]): Promise<ManagerOtpBundle> {
    const url = this._v1("/otp/manager");
    const data = await this._post(url, { userIds });
    return {
      expiresAt: toInstant(data.expiresAt as string),
      otps: rows(data.otps ?? []).map((o) => ({
        userId: (o.userId as number) ?? 0,
        email: (o.email as string) ?? null,
        otp: (o.otp as string) ?? null,
      })),
    };
  }

  /** DELETE, whose answer is a status and nothing worth parsing. */
  private async _delete(url: string): Promise<void> {
    const resp = await this._fetch(url.startsWith("/") ? `${this._baseUrl}${url}` : url, {
      method: "DELETE",
      headers: { ...this._authHeaders(), Accept: "application/json" },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
  }

  /**
   * DELETE whose answer is the resource as it ended -- an order's CANCEL.
   */
  private async _deleteFor(url: string): Promise<JsonObject> {
    const resp = await this._fetch(url, {
      method: "DELETE",
      headers: { ...this._authHeaders(), Accept: "application/json", "User-Agent": FM_NETWORK_CLIENT },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return readBody(body);
  }

  /**
   * Send one CSV file as the body, `Content-Type: text/csv` -- format by
   * header, where 0.3 posted it as a multipart upload to an `/uploads`
   * segment. Bytes, not a string, so the file's own encoding survives.
   */
  /**
   * Send a create under an `Idempotency-Key`, and once more under the same key
   * if its answer was lost. A create that lost its connection may or may not
   * have landed; fm-server 4.17 answers a key it already holds with what it
   * answered the first time (its IdempotencyFilter), so the resend makes one
   * marketplace, market or call, never two. Orders do the same with their own
   * `submissionId`.
   */
  private async _create<T>(send: (key: Record<string, string>) => Promise<T>): Promise<T> {
    const key = { "Idempotency-Key": randomUUID() };
    try {
      return await send(key);
    } catch (e) {
      if (!answerLost(e)) throw e;
      return send(key);
    }
  }

  private async _sendCsv(
    method: string, url: string, filename: string, headers: Record<string, string> = {},
  ): Promise<unknown> {
    return this._sendCsvContent(method, url, readFileSync(filename), headers);
  }

  /** CSV as the request body, declared text/csv; see {@link _sendCsv}. */
  private async _sendCsvContent(
    method: string, url: string, content: RequestInit["body"], headers: Record<string, string> = {},
  ): Promise<unknown> {
    const resp = await this._fetch(url, {
      method,
      headers: {
        ...this._authHeaders(),
        "Content-Type": "text/csv",
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
        ...headers,
      },
      body: content,
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return readBody(body);
  }

  /**
   * A V1 route. 0.4 addresses every route from the server rather than through
   * the HAL root's links: the path is knowable without fetching anything
   * first, and a root that drops a link can no longer take a call with it.
   */
  private _v1(path: string): string {
    return `${this._baseUrl}/v1${path}`;
  }

  /** The V1 route of one marketplace, under which nearly everything lives. */
  private _marketplace(marketplaceId: number): string {
    return this._v1(`/marketplaces/${marketplaceId}`);
  }

  // ======================================================================
  // REST APIs
  // ======================================================================

  // -- marketplaces ----------------------------------------------------------

  async marketplaces(): Promise<Marketplace[]> {
    const data = await this._get(this._v1("/marketplaces"));
    return rows(data).map(parseMarketplace);
  }

  /**
   * A page of `marketplaces()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async marketplacesPage(limit: number, before?: number): Promise<Page<Marketplace>> {
    return this._page(this._v1("/marketplaces"), limit, before, parseMarketplace);
  }

  /**
   * Each marketplace `marketplaces()` lists that has a session, with that
   * session: one read where `session()` would be one per marketplace. A
   * marketplace that has never opened a session is left out.
   */
  async currentSessions(): Promise<CurrentSession[]> {
    const data = await this._get(this._v1("/marketplaces/current-sessions"));
    return rows(data).map(parseCurrentSession);
  }

  /**
   * A page of `currentSessions()`, paged by marketplace as `marketplacesPage()`
   * pages: the current sessions of exactly the marketplaces that page holds. One
   * with no session is left out, so a page can hold fewer rows than `limit` and
   * still have a `next`.
   */
  async currentSessionsPage(limit: number, before?: number): Promise<Page<CurrentSession>> {
    return this._page(this._v1("/marketplaces/current-sessions"), limit, before, parseCurrentSession);
  }

  async marketplace(marketplaceId: number): Promise<Marketplace> {
    return parseMarketplace(await this._get(this._marketplace(marketplaceId)));
  }

  // -- markets ---------------------------------------------------------------

  async markets(marketplaceId: number): Promise<Market[]> {
    const data = await this._get(`${this._marketplace(marketplaceId)}/markets`);
    return rows(data).map(parseMarket);
  }

  /**
   * What an indicative call market's book would clear at now: the price and
   * volume a call would make, read on subscribe. The stream then delivers
   * each change as a {@link CallIndicative}; apply those with a higher `seq`
   * for the same session.
   *
   * Only for a market that `showsIndicative()`, while a session is open; the
   * server refuses a sealed market, a continuous one, or no session.
   */
  async indicative(marketplaceId: number, marketId: number): Promise<CallIndicative> {
    return parseCallIndicative(await this._get(`${this._marketplace(marketplaceId)}/markets/${marketId}/indicative`));
  }

  /**
   * Every replication package this server's release carries, by slug: the
   * packages papers cite, each with every release's verdict on it. Public.
   */
  async replicationPackages(): Promise<ReplicationPackage[]> {
    const data = await this._get(this._v1("/replication-packages"));
    return rows(data).map(parseReplicationPackage);
  }

  /**
   * One replication package and its verdicts, newest first: what the page a
   * paper's QR code opens (`/r/<slug>`) shows. Public. The server answers 404
   * for a slug this release does not carry.
   */
  async replicationPackage(slug: string): Promise<ReplicationPackage> {
    return parseReplicationPackage(await this._get(this._v1(`/replication-packages/${encodeURIComponent(slug)}`)));
  }

  /**
   * Where an LMSR market is on its curve: its price and the next prices each
   * way, shown where a book would be, read on subscribe. The stream then
   * delivers each move as a {@link MarketCurve}; apply those with a higher
   * `seq` for the same session.
   *
   * Only for a market that `isLmsr()`, while a session is open; the server
   * refuses any other market, or no session.
   */
  async curve(marketplaceId: number, marketId: number): Promise<MarketCurve> {
    return parseMarketCurve(await this._get(`${this._marketplace(marketplaceId)}/markets/${marketId}/curve`));
  }

  /**
   * Where a posted market is in its round, with the reader's own place in the
   * shoppers' order, read on subscribe and when shopping begins. The stream
   * then delivers each change as a {@link MarketPhase}; apply those with a
   * higher `seq` for the same session.
   *
   * Only for a market that `isPosted()`; the server refuses any other market,
   * or a marketplace with no session.
   */
  async marketPhase(marketplaceId: number, marketId: number): Promise<MarketPhase> {
    return parseMarketPhase(await this._get(this._phase(marketplaceId, marketId)));
  }

  /**
   * Move a posted market on, as a manager: `MARKET_PHASE_SHOPPING` ends posting
   * and shows everyone the posts, `MARKET_PHASE_POSTING` cancels what is left of
   * them and begins the next round. For a market whose times are not set, or
   * sooner than they say.
   *
   * Only while a session is open, and only to the other phase; the server
   * refuses a step already taken.
   */
  async movePhase(marketplaceId: number, marketId: number, phase: string): Promise<MarketPhase> {
    return parseMarketPhase(await this._put(this._phase(marketplaceId, marketId), { phase }));
  }

  /**
   * End your turn in a posted market before its time is up, so the next shopper
   * can begin. The server refuses it when the turn is not yours.
   */
  async passTurn(marketplaceId: number, marketId: number): Promise<MarketPhase> {
    return parseMarketPhase(await this._post(`${this._phase(marketplaceId, marketId)}/pass`, {}));
  }

  private _phase(marketplaceId: number, marketId: number): string {
    return `${this._marketplace(marketplaceId)}/markets/${marketId}/phase`;
  }

  /**
   * The token this connection signed in with.
   *
   * Exposed so a caller can open a sibling connection on the same identity
   * without holding the password again.
   */
  token(): Token {
    return this._tokenObj;
  }

  /** Whether this connection's user holds ROLE_ADMIN. */
  isAdmin(): boolean {
    return this.hasRole("ROLE_ADMIN");
  }

  /**
   * Whether this connection's user holds ROLE_MANAGER — the role that runs a
   * study: opening and closing sessions, staging allocations, minting
   * passcodes. Python has had it since the management surface landed.
   */
  isManager(): boolean {
    return this.hasRole("ROLE_MANAGER");
  }

  hasRole(role: string): boolean {
    return (this._user?.roles ?? []).includes(role);
  }

  /** The symbols of the marketplace's markets, read from the markets themselves. */
  async symbols(marketplaceId: number): Promise<string[]> {
    return (await this.markets(marketplaceId)).map((m) => m.symbol as string);
  }

  // -- sessions --------------------------------------------------------------

  /**
   * The marketplace's sessions — all of them.
   *
   * The server has no filter by session: filter the result.
   */
  async sessions(marketplaceId: number): Promise<Session[]> {
    const url = `${this._marketplace(marketplaceId)}/sessions`;
    return rows(await this._get(url)).map(parseSession);
  }

  /**
   * A page of `sessions()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async sessionsPage(marketplaceId: number, limit: number, before?: number): Promise<Page<Session>> {
    return this._page(`${this._marketplace(marketplaceId)}/sessions`, limit, before, parseSession);
  }

  async session(marketplaceId: number): Promise<Session> {
    return parseSession(await this._get(`${this._marketplace(marketplaceId)}/sessions/current`));
  }

  // -- orders ----------------------------------------------------------------

  /**
   * Place a limit order.
   *
   * A private market matches an order only with one aimed back at its owner, so
   * an order there names its counterparty: by `ownerTargetId` when the caller
   * knows it, or by `ownerTarget`, the allotment name. The id is the
   * unambiguous one, but only a manager can learn ids -- a participant's
   * `identifiers()` are names -- so a participant has the name and nothing
   * else. Name one or the other, not both.
   *
   * `clientDescription` is this order's own reference, as the server keeps it
   * on the order; it defaults to the description this client connected with.
   *
   * `displayUnits` makes it a hidden or iceberg order: the
   * units the book shows of it at a time, at the same decimals as `units` -- 0
   * shows nothing, fewer than `units` a slice that refills as it trades. Left
   * out, every unit shows. The server refuses it where the market does not take
   * them (`Market.hiddenOrders`), on IOC or FOK, and when it is not fewer than
   * `units`.
   */
  async submitLimit(
    marketplaceId: number,
    marketId: number,
    side: string,
    units: number,
    price: number,
    options: {
      ownerTarget?: string; ownerTargetId?: number; clientDescription?: string; timeInForce?: string;
      displayUnits?: number;
    } = {},
  ): Promise<Order> {
    const order = this._limitOrder(marketplaceId, marketId, side, units, price, options);
    const url = `${this._marketplace(marketplaceId)}/orders`;
    let data: JsonObject;
    try {
      data = await this._post(url, order);
    } catch (e) {
      if (!answerLost(e)) throw e;
      data = await this._post(url, order);
    }
    return parseOrder(data);
  }

  /**
   * Place a limit order without waiting for the answer.
   *
   * The order goes over the marketplace's socket and the {@link PendingOrder}
   * this resolves to is there at once: the next order can go before this one
   * is matched, and fm-server still matches them in the order sent. Its
   * `result()` is the order, or the refusal {@link submitLimit} would have
   * thrown -- or {@link OrderOutcomeUnknownError} if the socket closed before
   * the answer came. The socket opens with the first order sent this way and
   * stays open until {@link close}; at most `MAX_IN_FLIGHT` orders are
   * unanswered at once, and this waits, in turn, while they are. The arguments
   * are {@link submitLimit}'s. See docs/SUBMIT-RATE.md.
   *
   * On a client connected with `orderRoute: "REST"` the order goes over REST
   * instead: one `POST .../orders/batch` is in flight at a time, and the orders
   * sent while it is out -- at most 64 -- go together as the next, in the order
   * sent. Its `result()` is then the order or the refusal, or
   * {@link OrderOutcomeUnknownError} if the request was sent twice without a
   * readable answer. Needs fm-server 4.19.
   */
  async sendLimit(
    marketplaceId: number,
    marketId: number,
    side: string,
    units: number,
    price: number,
    options: { ownerTarget?: string; ownerTargetId?: number; clientDescription?: string } = {},
  ): Promise<PendingOrder> {
    const order = this._limitOrder(marketplaceId, marketId, side, units, price, options);
    return (await this._orderStream(marketplaceId)).submit(order);
  }

  /**
   * Place several limit orders in one request, matched in the order given.
   *
   * One `POST .../orders/batch` of up to {@link MOST_BATCHED} orders; a longer
   * list goes as several, one after the other. Each order is matched before
   * the next, as if sent one at a time with {@link submitLimit}, for one round
   * trip instead of one each. Resolves to one {@link PendingOrder} per order,
   * in order, already answered: its `result()` is the order, or rejects with
   * what {@link submitLimit} would have thrown for it. One refusal does not
   * stop the rest.
   *
   * A request whose answer was lost is sent once more, whole: every order
   * names its submission, and fm-server answers one it already placed with the
   * order it made. A failure of the whole request -- the token, the connection
   * -- is thrown, as {@link submitLimit} throws it. Needs fm-server 4.19. See
   * docs/SUBMIT-RATE.md.
   */
  async submitLimits(marketplaceId: number, limits: readonly Limit[]): Promise<PendingOrder[]> {
    const orders = limits.map((limit) => this._limitOrder(marketplaceId, limit.marketId, limit.side, limit.units,
                                                           limit.price, limit));
    const url = `${this._marketplace(marketplaceId)}/orders/batch`;
    const answered: PendingOrder[] = [];
    for (let start = 0; start < orders.length; start += MOST_BATCHED) {
      const batch = orders.slice(start, start + MOST_BATCHED);
      const outcomes = await this._postBatch(url, batch);
      batch.forEach((order, i) => {
        const pending = new PendingOrder(order.submissionId as string);
        pending._answer(outcomes[i]);
        answered.push(pending);
      });
    }
    return answered;
  }

  /**
   * One `POST .../orders/batch`, sent once more, whole, if its answer was lost:
   * each order's placed order, or the error its refusal throws.
   */
  private async _postBatch(url: string, batch: JsonObject[]): Promise<Array<Order | FlexemarketsError>> {
    let data: unknown;
    try {
      data = await this._post(url, batch);
    } catch (e) {
      if (!answerLost(e)) throw e;
      data = await this._post(url, batch);
    }
    if (!Array.isArray(data) || data.length !== batch.length) {
      throw new ApiError(`Expected ${batch.length} answers to a batch of ${batch.length} orders`);
    }
    return rows(data).map((entry) => {
      const status = typeof entry.status === "number" ? entry.status : 0;
      return status >= 200 && status < 300
        ? parseOrder(entry.order as JsonObject)
        : refused(status, JSON.stringify(entry.failure ?? null));
    });
  }

  /** The body of a limit order, named with a fresh submission id. */
  private _limitOrder(
    marketplaceId: number,
    marketId: number,
    side: string,
    units: number,
    price: number,
    options: {
      ownerTarget?: string; ownerTargetId?: number; clientDescription?: string; timeInForce?: string;
      displayUnits?: number;
    },
  ): JsonObject {
    const { ownerTarget, ownerTargetId, clientDescription, timeInForce, displayUnits } = options;
    if (ownerTarget !== undefined && ownerTargetId !== undefined) {
      throw new InvalidArgumentError("Name the counterparty by ownerTarget or ownerTargetId, not both");
    }
    const order: JsonObject = {
      marketplaceId,
      marketId,
      type: "LIMIT",
      side,
      units,
      price,
      clientDescription: clientDescription || this._clientDescription,
    };
    // Left out rather than sent as null: a target of null is a private order
    // aimed at nobody, which the server refuses.
    if (ownerTarget !== undefined) order.ownerTarget = ownerTarget;
    if (ownerTargetId !== undefined) order.ownerTargetId = ownerTargetId;
    // Left out when not given, so a server before time-in-force reads the order
    // it always did.
    if (timeInForce !== undefined) order.timeInForce = timeInForce.trim().toUpperCase();
    // Left out when not given: an order that shows every unit is sent as it
    // always was, and an older server reads it unchanged.
    if (displayUnits !== undefined) order.displayUnits = displayUnits;
    // Named, so an order whose answer was lost can be sent again without
    // trading twice: fm-server answers a submission it already holds with the
    // order it made, not a second one. A send that lost its connection may or
    // may not have landed; reporting it as refused invited the caller to place
    // it again and double the position.
    order.submissionId = randomUUID();
    return order;
  }

  /**
   * Where the marketplace's sent orders go, by this client's {@link OrderRoute}:
   * its order socket, opened on first use (one open for concurrent first
   * callers), or its REST window.
   */
  private _orderStream(marketplaceId: number): Promise<OrderStream | RestOrderWindow> {
    let stream = this._orderStreams.get(marketplaceId);
    if (stream === undefined && this._orderRoute === "REST") {
      const url = `${this._marketplace(marketplaceId)}/orders/batch`;
      stream = Promise.resolve(new RestOrderWindow((batch) => this._postBatch(url, batch as JsonObject[]), {
        notSent: (message) => new ConnectionFailedError(message),
        outcomeUnknown: (message, submissionId) => new OrderOutcomeUnknownError(message, submissionId),
        refusedWhole: (failure) => failure instanceof FlexemarketsError
          && typeof failure.statusCode === "number" && failure.statusCode >= 400 && failure.statusCode < 500,
      }));
      this._orderStreams.set(marketplaceId, stream);
    }
    if (stream === undefined) {
      stream = OrderStream.open((callback) => this._connectEvents(marketplaceId, callback, false, RECONNECT_MAX_MS),
                                marketplaceId, {
        notSent: (message) => new ConnectionFailedError(message),
        outcomeUnknown: (message, submissionId) => new OrderOutcomeUnknownError(message, submissionId),
      });
      this._orderStreams.set(marketplaceId, stream);
      // One that could not open is forgotten, so the next order tries again.
      stream.catch(() => this._orderStreams.delete(marketplaceId));
    }
    return stream;
  }

  /**
   * Trade `units` now at whatever the book offers, and leave nothing resting:
   * one `LIMIT` with time-in-force `IOC` (fm-server 4.30), priced at a cap from
   * the book -- the worst price among others' orders it needs to fill the
   * units, or all of them when there are fewer. If the book moves first, fewer
   * units trade rather than at a worse price.
   *
   * Reads the market and the active orders first, two round trips
   * {@link submitLimit} does not make. Refused here, sending nothing, when the
   * opposite side of the market is empty.
   *
   * The answer says what traded: `filledUnits`, `averagePrice` and
   * `cancelledUnits`. A server before 4.30, or a marketplace that does not take
   * IOC, rests what does not fill; then the remainder is cancelled at once, as
   * every version before this one did, and the answer is the order as placed.
   */
  async submitMarket(
    marketplaceId: number,
    marketId: number,
    side: string,
    units: number,
  ): Promise<Order> {
    const market = await this._market(marketplaceId, marketId);
    const cap = marketCap((await this.activeOrders(marketplaceId)).body, market.id, side, units);
    if (cap === null) {
      const buy = toSide(side) === "BUY";
      throw new InvalidArgumentError(
        `Nothing to ${buy ? "buy" : "sell"} against: market ${marketId} has no ${buy ? "sells" : "buys"}`,
      );
    }
    let order: Order;
    try {
      order = await this.submitLimit(marketplaceId, marketId, side, units, cap, { timeInForce: "IOC" });
    } catch (e) {
      if (!(e instanceof InvalidArgumentError) || !String(e.message).includes("not IOC")) throw e;
      // The marketplace takes no IOC: as before, a limit and a cancel.
      return this._cancelRest(marketplaceId, marketId,
                              await this.submitLimit(marketplaceId, marketId, side, units, cap));
    }
    // A server before time-in-force placed it good till cancelled.
    return order.filledUnits === null ? this._cancelRest(marketplaceId, marketId, order) : order;
  }

  /**
   * Cancel what `limit` left resting, unconditionally: the exchange consumes a
   * cancel by itself when nothing remains, so a complete fill costs a harmless
   * round trip rather than an inspection that would race the book.
   */
  private async _cancelRest(marketplaceId: number, marketId: number, limit: Order): Promise<Order> {
    try {
      await this.submitCancel(marketplaceId, marketId, limit.id);
    } catch (e) {
      // The order is placed. Reporting only "cancel failed" would invite a
      // caller to retry the whole thing and trade twice.
      throw new FlexemarketsError(
        `Order ${limit.id} was placed but its remainder could not be cancelled; ` +
          `it may still be resting. Do not resubmit — cancel it. (${String(e)})`,
      );
    }
    return limit;
  }

  private async _market(marketplaceId: number, marketId: number): Promise<Market> {
    for (const candidate of await this.markets(marketplaceId)) {
      if (candidate.id === marketId) return candidate;
    }
    throw new InvalidArgumentError(
      `Market ${marketId} is not in marketplace ${marketplaceId}`,
    );
  }

  /**
   * DELETE the order: the server builds the CANCEL from the order's own
   * lineage and market, and answers with it. `marketId` is no longer sent --
   * the order already says which market it is in.
   */
  async submitCancel(
    marketplaceId: number,
    marketId: number,
    originalId: number,
  ): Promise<Order> {
    return parseOrder(await this._deleteFor(`${this._marketplace(marketplaceId)}/orders/${originalId}`));
  }

  /**
   * Cancel what remains of `originalId` without waiting for the answer.
   *
   * {@link submitCancel} over the marketplace's socket, as {@link sendLimit} is
   * {@link submitLimit}: the cancel goes on the same socket as the limits sent
   * there, through the same window, and fm-server takes them in the order sent
   * -- a cancel and the limit sent after it reach the book in that order. Its
   * `result()` is the CANCEL order the exchange recorded, or the refusal
   * {@link submitCancel} would have thrown -- or {@link OrderOutcomeUnknownError}
   * if the socket closed before the answer came.
   *
   * `originalId` is the order's `original`: for the order a {@link sendLimit} or
   * {@link submitLimit} answered, its `id`. Unlike {@link submitCancel}'s DELETE,
   * which looks the order up, the socket's CANCEL goes to the exchange as named,
   * and the id of a fragment a split left behind matches nothing -- the CANCEL is
   * recorded, consumed by itself, and nothing is cancelled. `marketId` goes on the
   * wire: the socket's CANCEL names its market.
   *
   * An order not yet answered has no id, but it has its
   * {@link PendingOrder.submissionId} from the moment it is sent. Given that string
   * in place of an id, which needs fm-server 4.20, the cancel names the order by it
   * alone and can go right behind its {@link sendLimit}: it goes through the same
   * window, and fm-server takes them in the order sent, on the socket and on the
   * REST route alike. A split is no concern, as fm-server finds the order and
   * cancels through its original, and `marketId` is not on the wire, as the order
   * names its own market. Only the caller's own LIMIT orders are found. One it has
   * none of in the marketplace, which includes a limit that was itself refused, is
   * refused as not found: 404 `ORDER_NOT_IN_MARKETPLACE` on either route. fm-server
   * 4.23 and earlier answer it 400 `ORDER_INVALID` on the socket.
   */
  async sendCancel(
    marketplaceId: number,
    marketId: number,
    originalId: number | string,
  ): Promise<PendingOrder> {
    if (typeof originalId === "string") {
      // By this alone, on either route: fm-server refuses a CANCEL naming its
      // order both ways, and fills in the ids and the market from what it finds.
      return (await this._orderStream(marketplaceId)).submit({
        marketplaceId,
        type: "CANCEL",
        originalSubmissionId: originalId,
        submissionId: randomUUID(),
      });
    }
    const cancel: JsonObject = {
      marketplaceId,
      marketId,
      type: "CANCEL",
      original: originalId,
      // Named, as a limit is: a cancel sent again after a reconnect is answered
      // with the one fm-server already recorded.
      submissionId: randomUUID(),
    };
    if (this._orderRoute === "REST") {
      // As a REST CANCEL has always named its order. The exchange matches it by
      // the original as given, which is why it must be one.
      cancel.id = originalId;
      cancel.supplier = originalId;
    }
    return (await this._orderStream(marketplaceId)).submit(cancel);
  }

  /**
   * The active-orders snapshot: every resting limit order on the
   * marketplace's current session, plus the `x-fm-as-of-seq` sequence
   * the snapshot was read at. Used by `Desk` seeding
   * — clients apply WS deltas whose seq is greater than the returned
   * value and skip those whose seq is less than or equal.
   */
  async activeOrders(marketplaceId: number): Promise<Snapshot<Order[]>> {
    const url = `${this._marketplace(marketplaceId)}/orders?state=ACTIVE`;
    const { data, asOfSeq } = await this._getSnapshot(url);
    const orders = ordersOf(data).map(parseOrder);
    return { body: orders, asOfSeq };
  }

  /**
   * The recent-trades snapshot, for seeding the trade-history tape.
   * Same `x-fm-as-of-seq` contract as `activeOrders`. Server caps
   * at 5000; default size is 1000.
   *
   * Ordering is the server's and has changed: up to and including fm-server
   * 4.3.1 this answered newest first, later versions answer oldest first.
   * Either way it is the newest `size` trades that come back — only their
   * order differs. `Tape` sorts what it is given, so a caller seeding a tape
   * through `Desk` is unaffected; a caller reading this list directly
   * should not assume one.
   *
   * With `marketId`, only that market's legs (`&market=`), `size` of them,
   * two to a trade. What `Desk` seeds each tape from: read for every market
   * at once, a busy market's legs fill the limit and a quiet market's tape
   * comes up empty, though it has traded.
   */
  async recentTrades(marketplaceId: number, size = 1000, marketId?: number): Promise<Snapshot<Order[]>> {
    const market = marketId === undefined ? "" : `&market=${marketId}`;
    const url = `${this._marketplace(marketplaceId)}/orders?state=TRADED${market}&limit=${size}`;
    const { data, asOfSeq } = await this._getSnapshot(url);
    const orders = ordersOf(data).map(parseOrder);
    return { body: orders, asOfSeq };
  }

  /**
   * The marketplace's orders.
   *
   * With no option, the current session's orders less every cancelled one, the
   * CANCEL that consumed it, and both legs of a self-cross -- what a study
   * ranking participants needs. Without `cancelled=false` the V1 read is the
   * raw lifecycle, which is what `sessionIds` asks for: every LIMIT and CANCEL
   * row of the named runs, as the exchange stored them. `symbol` reads one
   * market's active orders, with the symbol filled in.
   */
  async orders(
    marketplaceId: number,
    options?: { symbol?: string; sessionIds?: number[] },
  ): Promise<Order[]> {
    const base = `${this._marketplace(marketplaceId)}/orders`;
    if (options?.symbol != null) {
      const symbol = options.symbol;
      const data = await this._get(`${base}?state=ACTIVE&symbol=${encodeURIComponent(symbol)}`);
      const orders = rows(data).map(parseOrder);
      for (const o of orders) o.symbol = symbol;
      return orders;
    }
    const url = options?.sessionIds != null && options.sessionIds.length > 0
      ? `${base}?sessions=${options.sessionIds.join(",")}`
      : `${base}?cancelled=false`;
    return rows(await this._get(url)).map(parseOrder);
  }

  /**
   * A page of `orders()` with no filter -- cancellations left out, as there:
   * the newest `limit`, or of those whose id is below `before` -- a page's
   * `next`. The server answers at most 5,000.
   */
  async ordersPage(marketplaceId: number, limit: number, before?: number): Promise<Page<Order>> {
    return this._page(`${this._marketplace(marketplaceId)}/orders?cancelled=false`, limit, before, parseOrder);
  }

  /**
   * One market's traded legs, as many as the server gives in one read
   * ({@link MAX_TRADED_LEGS}), in the server's order.
   *
   * The answer carries the trade id in `original` and no symbol on the orders,
   * because the query already fixed the symbol. Both are filled in before
   * returning, which is what makes the result a trade list rather than a set of
   * half-populated orders. Sort by `lastModifiedDate` if you want time order.
   */
  async trades(marketplaceId: number, symbol: string): Promise<Order[]> {
    const url =
      `${this._marketplace(marketplaceId)}/orders?state=TRADED` +
      `&symbol=${encodeURIComponent(symbol)}&limit=${MAX_TRADED_LEGS}`;
    const data = await this._get(url);
    const orders = rows(data).map(parseOrder);
    for (const o of orders) {
      o.id = o.original;
      o.symbol = symbol;
    }
    return orders;
  }

  // -- holdings --------------------------------------------------------------

  /** Comma-separated ids, matching the server's `?sessions=` filter. */
  async holdings(
    marketplaceId: number,
    sessionIds?: number[] | null,
  ): Promise<Holding[]> {
    let url = `${this._marketplace(marketplaceId)}/holdings`;
    if (sessionIds && sessionIds.length > 0) url += `?sessions=${sessionIds.join(",")}`;
    const data = await this._get(url);
    return rows(data).map(parseHolding);
  }

  async holding(marketplaceId: number): Promise<Holding> {
    return parseHolding(await this._get(`${this._marketplace(marketplaceId)}/participants/me/holding`));
  }

  // -- connections -----------------------------------------------------------

  /**
   * Who is attached to the marketplace — all of them.
   *
   * No server-side filter, for the reason {@link sessions} gives. A connection
   * carries the session it belonged to, so "who was present in that run" is a
   * filter on the result.
   */
  async connections(marketplaceId: number): Promise<ClientConnection[]> {
    const url = `${this._marketplace(marketplaceId)}/connections`;
    return rows(await this._get(url)).map(parseConnection);
  }

  /**
   * A page of `connections()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async connectionsPage(marketplaceId: number, limit: number, before?: number): Promise<Page<ClientConnection>> {
    return this._page(`${this._marketplace(marketplaceId)}/connections`, limit, before, parseConnection);
  }

  // -- management ------------------------------------------------------------
  //
  // Running an experiment, as opposed to trading in one: set the opening
  // positions, open the session, close it, collect the result. Authorization
  // stays the server's business — these need a manager or admin, and it
  // answers 401/403 when they are not.

  /**
   * Create a marketplace from its JSON definition, returning what was made.
   *
   * Takes JSON rather than arguments because that is how the definitions
   * exist: a study keeps its marketplace as a document it can print, diff and
   * hand to someone, and the CLI's dry-run prints exactly the document that
   * would be posted. Assembling it from arguments here would mean the thing
   * printed and the thing sent were built by different code.
   *
   * Parsed before it is sent, so a malformed definition fails here rather than
   * as a 400 describing a document the caller never sees.
   */
  async createMarketplaceFromJson(definition: string): Promise<Marketplace> {
    let parsed: unknown;
    try {
      parsed = JSON.parse(definition);
    } catch (e) {
      throw new InvalidArgumentError(
        `Marketplace definition is not valid JSON: ${(e as Error).message}`,
      );
    }
    return parseMarketplace(await this._create((key) => this._post(this._v1("/marketplaces"), parsed, key)));
  }

  /** Opens the marketplace's session, returning it in its new state. */
  async openSession(marketplaceId: number): Promise<Session> {
    return this._sessionState(marketplaceId, "OPEN");
  }

  async pauseSession(marketplaceId: number): Promise<Session> {
    return this._sessionState(marketplaceId, "PAUSED");
  }

  async closeSession(marketplaceId: number): Promise<Session> {
    return this._sessionState(marketplaceId, "CLOSED");
  }

  /**
   * A session's lifecycle is its state, PATCHed. Asking for the state it is
   * already in changes nothing, and so does asking for one it cannot reach
   * from where it is -- closing or pausing a session never opened, pausing a
   * closed one: the server answers the session as it stands, so read the
   * answered state when it matters. fm-server 4.5.37 to 4.10.1 refused those
   * with 400.
   */
  private async _sessionState(marketplaceId: number, state: string): Promise<Session> {
    return parseSession(
      await this._patch(`${this._marketplace(marketplaceId)}/sessions/current`, { state }),
    );
  }

  /** Everyone in the caller's account. */
  async users(): Promise<Person[]> {
    const data = await this._get(this._v1("/users"));
    return rows(data).map(aPerson);
  }

  /**
   * A page of `users()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async usersPage(limit: number, before?: number): Promise<Page<Person>> {
    return this._page(this._v1("/users"), limit, before, aPerson);
  }

  /** The opening positions of one allocation. */
  async allotments(marketplaceId: number, allocationId: number): Promise<Allotment[]> {
    const url = `${this._marketplace(marketplaceId)}/allocations/${allocationId}/allotments`;
    const data = await this._get(url);
    return rows(data).map(parseAllotment);
  }

  /**
   * Stage the opening positions for the next session.
   *
   * Staged, not applied: an allocation lands when a *closed* session is opened,
   * and pausing and re-opening does not consume it. Calling this against a live
   * session appears to succeed and changes nobody's position.
   *
   * Takes Holdings because that is the shape a caller reads positions in and
   * computes with; the allotment encoding is applied here.
   */
  async allocate(marketplaceId: number, holdings: Holding[]): Promise<Holding[]> {
    const url = `${this._marketplace(marketplaceId)}/allocations`;
    const body = holdings.map((h) => holdingToAllotment(marketplaceId, h));
    const data = await this._create((key) => this._post(url, body, key));
    return allotmentsToHoldings(rows(data).map(parseAllotment));
  }

  /**
   * The holdings CSV, verbatim, for the current session or for given ones.
   *
   * The same route as {@link holdings}, asked for `text/csv`: the format is
   * chosen by the Accept header, not by a `/downloads` segment.
   */
  async downloadHoldings(marketplaceId: number, sessionIds?: number[] | null): Promise<string> {
    let url = `${this._marketplace(marketplaceId)}/holdings`;
    if (sessionIds && sessionIds.length > 0) url += `?sessions=${sessionIds.join(",")}`;
    return this._getText(url);
  }

  /**
   * Load opening positions from a holdings CSV. Stages the next allocation on
   * the same terms as {@link allocate}.
   */
  async uploadHoldings(marketplaceId: number, filename: string): Promise<Holding[]> {
    const url = `${this._marketplace(marketplaceId)}/allocations`;
    const data = await this._create((key) => this._sendCsv("POST", url, filename, key));
    return allotmentsToHoldings(rows(data).map(parseAllotment));
  }

  /**
   * Stage an allocation from holdings CSV text, as {@link uploadHoldings} does
   * from a file.
   *
   * For a program that builds the CSV rather than reading one -- an admin
   * robot writing back the holdings it downloaded and changed -- which
   * otherwise writes a file only to have it read again. The text is sent as it
   * is; a `# holdings -- begin` / `-- end` frame around it is accepted, as in a
   * downloaded file.
   */
  async uploadHoldingsCsv(marketplaceId: number, csv: string): Promise<Holding[]> {
    const url = `${this._marketplace(marketplaceId)}/allocations`;
    const data = await this._create((key) => this._sendCsvContent("POST", url, csv, key));
    return allotmentsToHoldings(rows(data).map(parseAllotment));
  }

  /**
   * Load per-participant private state from a CSV, returning what was stored.
   *
   * Staged on the same terms as {@link uploadHoldings}, against the allocation
   * that call staged: it lands when a closed session is opened, and the order
   * is a correctness constraint -- holdings, then state, then open. With no
   * allocation staged the server refuses.
   *
   * The file keys on an `email` column. Every other column becomes a field of
   * that name: a numeric cell is a number, otherwise text; a column whose
   * header is bracketed, `[valuations]`, holds vectors and its cells are JSON
   * arrays. An `id` column, when present, must agree with the person the email
   * resolves to. A study's existing values file needs no change.
   */
  async uploadState(marketplaceId: number, filename: string): Promise<ParticipantState[]> {
    const url = `${this._marketplace(marketplaceId)}/state`;
    const data = await this._sendCsv("PUT", url, filename);
    return rows(data).map(parseParticipantState);
  }

  /**
   * Push widgets to participants' screens, returning them as stored.
   *
   * One request for the whole list, which is what the server's rate limit is
   * shaped for: a session-open that tells sixty traders their values is one
   * push of sixty, not sixty pushes. A push to a target and key that already
   * has a widget replaces it.
   *
   * Not staged, unlike an allocation: it reaches the screen as soon as the
   * server stores it, and it is cleared when the session closes.
   *
   * The server checks the content and refuses a list with anything wrong in it
   * as an InvalidArgumentError; nothing in the list is stored. Pushing faster
   * than the server allows is answered 429, which arrives as an HttpError with
   * that status: back off and push again.
   */
  async pushWidgets(marketplaceId: number, widgets: WidgetPush[]): Promise<Widget[]> {
    const url = `${this._marketplace(marketplaceId)}/widgets`;
    const pushes = widgets.map(widgetPushJson);
    const data = await this._create((key) => this._post(url, pushes, key));
    return rows(data).map(parseWidget);
  }

  /**
   * Take down a widget: the marketplace's for `key`, or one participant's.
   *
   * True if one was removed, false if there was none to remove. With `userId`,
   * only that participant's widget goes -- `participants/{userId}/widgets/{key}`
   * -- and their marketplace widget for the same key, if any, shows again.
   *
   * An empty 404 is the server saying nothing was there. A 404 carrying a
   * failure document -- no such marketplace -- still throws, so a robot pointed
   * at the wrong marketplace does not read its clean-up as done.
   */
  async removeWidget(marketplaceId: number, key: string, userId?: number): Promise<boolean> {
    const owner = userId !== undefined && userId !== null ? `/participants/${userId}` : "";
    const url = `${this._marketplace(marketplaceId)}${owner}/widgets/${encodeURIComponent(key)}`;
    const resp = await this._fetch(url, {
      method: "DELETE",
      headers: { ...this._authHeaders(), Accept: "application/json", "User-Agent": FM_NETWORK_CLIENT },
    });
    const body = await bodyOf(resp);
    if (resp.status === 404 && body.trim() === "") return false;
    checkResponse(resp, body);
    return true;
  }

  /**
   * Every widget pushed to the marketplace and still standing, for every
   * participant -- what a manager reads to check on a robot.
   *
   * The answer is the frame every widgets read answers, `{marketplaceId,
   * snapshot, widgets, removed}`; a bare list, which `widgets/all` answered
   * and 0.4.0 to 0.11.0 expected here, is read too.
   */
  async allWidgets(marketplaceId: number): Promise<Widget[]> {
    const data: unknown = await this._get(`${this._marketplace(marketplaceId)}/widgets?participant=all`);
    requireObject(Array.isArray(data) ? {} : data);
    const widgets = Array.isArray(data) ? data : ((data as JsonObject).widgets ?? []);
    return rows(widgets).map(parseWidget);
  }

  /**
   * Clear a call-auction market now: every crossing order trades at one
   * price, the way the market's schedule would.
   *
   * Only while a session is open, and only in a call market; the server
   * refuses either otherwise. The trades arrive as orders on the stream, as
   * every trade does.
   */
  async clearNow(marketplaceId: number, marketId: number): Promise<MarketCall> {
    // Created where the calls are listed (fm-server 4.17); the market's own route is superseded.
    return parseMarketCall(await this._create((key) =>
      this._post(`${this._marketplace(marketplaceId)}/calls`, { marketId }, key)));
  }

  /**
   * Clear all: every call market of the marketplace clears now, together --
   * one transaction, one timestamp. Each call carries the same `callGroup`,
   * the id of the first; they come back in the marketplace's order.
   *
   * Only while a session is open; needs fm-server 4.48. The trades arrive as
   * orders on the stream, as every trade does.
   */
  async clearAll(marketplaceId: number): Promise<MarketCall[]> {
    // A route of its own beside .../calls, so each answers one type.
    return rows(await this._create((key) =>
      this._post(`${this._marketplace(marketplaceId)}/calls/all`, {}, key))).map(parseMarketCall);
  }

  /** Every call the marketplace's call markets have made, oldest first; one session's with `sessionId`. */
  async calls(marketplaceId: number, sessionId?: number): Promise<MarketCall[]> {
    const query = sessionId === undefined ? "" : `?sessions=${sessionId}`;
    const data = await this._get(`${this._marketplace(marketplaceId)}/calls${query}`);
    return rows(data).map(parseMarketCall);
  }

  /**
   * A page of `calls()`: the newest `limit`, or of those whose id is below
   * `before` -- a page's `next`. The server answers at most 5,000.
   */
  async callsPage(marketplaceId: number, limit: number, before?: number): Promise<Page<MarketCall>> {
    return this._page(`${this._marketplace(marketplaceId)}/calls`, limit, before, parseMarketCall);
  }

  /**
   * Every robot the marketplace's robot host offers, with whether it is
   * enabled here and how a manager has configured its parameters.
   *
   * Readable by participants as well as managers: it is what a launch form is
   * built from. Asks the robot host for its catalogue, so it fails when the
   * host cannot be reached.
   */
  async marketplaceRobots(marketplaceId: number): Promise<MarketplaceRobot[]> {
    const data = await this._get(`${this._marketplace(marketplaceId)}/robots`);
    return rows(data).map(parseMarketplaceRobot);
  }

  /**
   * Set a robot parameter's value in a marketplace, and whether participants
   * may move it, returning the configuration as stored.
   *
   * A null `control` fixes the value: participants launching the robot see it
   * read-only. A control exposes it within that range, starting at `value`,
   * which must lie inside it; one with no bounds opens a market symbol or group
   * for participants to choose. An empty `value` with a range gives no starting
   * point: each participant picks their own, and a launch without one is
   * refused, naming the range (fm-server 4.61). The server refuses a parameter
   * the robot does not declare, a platform parameter, and a range outside the
   * robot's own bounds.
   *
   * The control goes up flat beside the value, and a fixed parameter sends the
   * value alone: the server reads any bound as a control, and no bounds as
   * fixed unless the body says `open`.
   */
  async configureRobotParameter(
    marketplaceId: number,
    robotId: string,
    paramName: string,
    value: string,
    control: RobotParameterControl | null,
  ): Promise<RobotParameterConfig> {
    const body: JsonObject = { value };
    if (control !== null) {
      if (control.min === null && control.max === null && control.step === null) {
        body.open = true;
      } else {
        body.min = control.min;
        body.max = control.max;
        body.step = control.step;
      }
    }
    const url = `${this._marketplace(marketplaceId)}/robots/${encodeURIComponent(robotId)}`
      + `/parameters/${encodeURIComponent(paramName)}`;
    return parseRobotParameterConfig(await this._put(url, body));
  }

  // -- events / WebSocket ----------------------------------------------------

  private readonly _sharedViews = new Map<number, { desk: DefaultDesk; refCount: number }>();
  /** The socket each marketplace's sendLimit orders go out on, opened by the first of them. */
  private readonly _orderStreams = new Map<number, Promise<OrderStream | RestOrderWindow>>();
  private readonly _sharedViewPromises = new Map<number, Promise<DefaultDesk>>();

  /**
   * Open a stateful Desk on this marketplace. Multiple calls
   * for the same marketplaceId share a single underlying desk + WS
   * subscription + materialized state within this Flexemarkets
   * instance — each call returns a fresh handle, the handles
   * refcount, and the shared resources tear down on the last close.
   *
   * Sharing is intentionally per-Flexemarkets (i.e. per-bearer). Two
   * callers with different identities each get their own desk —
   * multi-tenant WS multiplexing is a server-side concern, not a
   * client-side one.
   *
   * `submitLimit` on the returned handle rejects, without sending, an order
   * the desk knows fm-server would refuse -- a session that is not open, a
   * side the holding does not grant -- with {@link OrderRefusedLocallyError}.
   * `{ refuseLocally: false }` sends every order and leaves the answer to the
   * server.
   */
  async desk(marketplaceId: number, options: { refuseLocally?: boolean } = {}): Promise<Desk> {
    const refuseLocally = options.refuseLocally ?? true;
    const existing = this._sharedViews.get(marketplaceId);
    if (existing !== undefined) {
      existing.refCount++;
      return new DeskHandle(existing.desk, () => this._releaseSharedView(marketplaceId), refuseLocally);
    }
    // Two concurrent desk() calls for the same marketplaceId need
    // to dedupe — JS is single-threaded but awaits introduce
    // interleaving. Cache the in-flight Promise so the second caller
    // awaits the first's construction instead of racing a duplicate
    // WS subscription into existence.
    let p = this._sharedViewPromises.get(marketplaceId);
    if (p === undefined) {
      p = DefaultDesk.open(this, marketplaceId);
      this._sharedViewPromises.set(marketplaceId, p);
    }
    let shared: DefaultDesk;
    try {
      shared = await p;
    } finally {
      this._sharedViewPromises.delete(marketplaceId);
    }
    // Another caller may have arrived during the await and registered
    // first. Re-check; if so, throw away our just-built desk and use
    // theirs.
    const registered = this._sharedViews.get(marketplaceId);
    if (registered !== undefined) {
      if (registered.desk !== shared) shared.close();
      registered.refCount++;
      return new DeskHandle(registered.desk, () => this._releaseSharedView(marketplaceId), refuseLocally);
    }
    this._sharedViews.set(marketplaceId, { desk: shared, refCount: 1 });
    return new DeskHandle(shared, () => this._releaseSharedView(marketplaceId), refuseLocally);
  }

  _releaseSharedView(marketplaceId: number): void {
    const entry = this._sharedViews.get(marketplaceId);
    if (entry === undefined) return;
    if (--entry.refCount <= 0) {
      this._sharedViews.delete(marketplaceId);
      entry.desk.close();
    }
  }

  /** Start receiving real-time events via WebSocket STOMP. */
  async listen(marketplaceId: number, callback: EventCallback): Promise<void> {
    // The stream this replaces is closed, not dropped with its socket,
    // heartbeats and reconnects still running.
    const previous = this._eventListener;
    this._eventListener = null;
    if (previous !== null) previous.close();
    const listener = await this._connectEvents(marketplaceId, callback);
    // Another listen() may have finished while this one connected.
    const raced = this._eventListener as EventListener | null;
    if (raced !== null) raced.close();
    this._eventListener = listener;
  }

  /**
   * Open an *independent* event subscription, delivering to `callback` until
   * the returned unsubscribe function is invoked.
   *
   * Unlike {@link listen}, which is one per connection and replaces itself,
   * several of these coexist: each has its own stream and its own lifetime.
   * That is what lets more than one Desk live in one connection without
   * trampling each other — the mechanism was already here for exactly that, as
   * the package-private `_connectEvents`, but a caller who wanted a second
   * stream of their own had no way to ask for one.
   *
   * Returns an unsubscribe function rather than an object with `close()`,
   * matching what Desk's `on*` handlers already return here. Java
   * returns a `Subscription`; both names describe the same lifetime.
   *
   * With `history`, the first orders update is the current session's orders
   * as this caller may see them and as fm-server's history setting keeps them:
   * every resting order, and the orders behind the marketplace's last N trades
   * (`fm.history.trades`, default 2000) -- cancelled and split ones included, a
   * counterparty's private order named from the caller's side -- stamped with
   * the `seq` it was read at, and each reconnect delivers it again. That is
   * fm-server's original subscribe, and the only history a participant can
   * read: the REST history is a manager's. Without it the first update is
   * empty and the book comes from `activeOrders`. fm-server sends a long
   * history in chunks of at most 1 MB; fm-sdk reassembles them into the one
   * update, and a drop part-way discards what had arrived, since the reconnect
   * sends the whole history again.
   */
  async subscribe(
    marketplaceId: number,
    callback: EventCallback,
    options: { history?: boolean } = {},
  ): Promise<Subscription> {
    const listener = await this._connectEvents(marketplaceId, callback, options.history ?? false);
    return () => {
      void listener.close();
    };
  }

  /**
   * Package-private helper used by {@link DefaultDesk} (Phase 2d)
   * to own its own EventListener subscription rather than clobbering
   * the singleton {@link #_eventListener}. Lets multiple
   * desk(marketplaceId) calls coexist within one Flexemarkets.
   */
  async _connectEvents(
    marketplaceId: number, callback: EventCallback, history = false, reconnectMaxPauseMs?: number,
  ): Promise<EventListener> {
    const wsUrl =
      server(this._endpoint)
        .replace("https://", "wss://")
        .replace("http://", "ws://") + "/v1/events";
    const events = new EventListener(
      wsUrl,
      () => this._bearerToken,
      marketplaceId,
      callback,
      this._clientDescription,
      parseHolding,
      parseOrder,
      (presented) => this._renewToken(presented),
      history,
      refused,
      (message) => new ApiError(message),
    );
    if (reconnectMaxPauseMs !== undefined) events.reconnectMaxPauseMs = reconnectMaxPauseMs;
    try {
      await events.start();
    } catch (e) {
      throw new ConnectionFailedError(`The event stream could not connect: ${String(e)}`, { cause: e });
    }
    return events;
  }

  /** Reconnect the WebSocket after a transport error. */
  async reconnect(): Promise<void> {
    if (this._eventListener !== null) {
      await this._eventListener.reconnect();
    }
  }

  // -- lifecycle -------------------------------------------------------------

  close(): void {
    // Before the listeners: an order still unanswered is told so, rather than
    // waiting on a socket that has gone.
    for (const stream of this._orderStreams.values()) {
      stream.then((s) => s.close(), () => {});
    }
    this._orderStreams.clear();
    if (this._eventListener !== null) {
      this._eventListener.close();
      this._eventListener = null;
    }
    // Force-close any remaining shared Desks — safety net for
    // callers who didn't close their handles first.
    for (const entry of this._sharedViews.values()) {
      try { entry.desk.close(); } catch { /* best-effort */ }
    }
    this._sharedViews.clear();
  }
}

// ---------------------------------------------------------------------------
// Authentication
// ---------------------------------------------------------------------------

/**
 * Sign in with the refresh token in `config`: fm-server takes it once, and
 * answers with an access token and the refresh token to present next time,
 * which is written back into `config` -- one presented twice ends every token
 * renewed from it.
 *
 * This is how a robot fm-server launched outlives its access token. It is
 * handed a refresh token of its own, not the participant's access token, which
 * stops working after hours while the robot runs on.
 */
async function renewWithRefreshToken(baseUrl: string, config: Record<string, string>): Promise<Token> {
  const data = await renewal(baseUrl, config[REFRESH_TOKEN_PROPERTY]!.trim());
  if (typeof data.refreshToken === "string" && data.refreshToken) {
    config[REFRESH_TOKEN_PROPERTY] = data.refreshToken;
  }
  return parseToken(data);
}

/**
 * Renew through the caller's {@link RefreshTokens}, which reads the kept
 * refresh token, has it exchanged here, and keeps the next: all three under
 * its own lock, so two processes sharing a sign-in never present one twice.
 */
async function renewThroughKeeper(baseUrl: string, keeper: RefreshTokens): Promise<Token> {
  const renewals: JsonObject[] = [];
  await keeper(async (refreshToken: string) => {
    if (renewals.length > 0) {
      throw new Error("refreshTokens exchanged twice; it must exchange once");
    }
    if (!refreshToken || !refreshToken.trim()) {
      throw new ConfigurationError("refreshTokens gave no refresh token to exchange");
    }
    const data = await renewal(baseUrl, refreshToken.trim());
    renewals.push(data);
    return typeof data.refreshToken === "string" ? data.refreshToken : "";
  });
  if (renewals.length === 0) {
    throw new ConfigurationError("refreshTokens returned without exchanging a refresh token");
  }
  return parseToken(renewals[0]!);
}

/** Present `refreshToken` once to `/tokens/renew`: a sign-in, and the next refresh token. */
async function renewal(baseUrl: string, refreshToken: string): Promise<JsonObject> {
  const resp = await fetchWithin(`${baseUrl}/v1/tokens/renew`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Accept: "application/json",
      "User-Agent": FM_NETWORK_CLIENT,
    },
    body: JSON.stringify({ refreshToken }),
  });
  const body = await bodyOf(resp);
  checkResponse(resp, body);
  return readBody(body);
}

async function signIn(
  baseUrl: string,
  config: Record<string, string>,
  clientDescription: string,
): Promise<Token> {
  if (config[REFRESH_TOKEN_PROPERTY]?.trim()) {
    return renewWithRefreshToken(baseUrl, config);
  }
  const tok = config.token ?? "";
  if (tok && isValidToken(tok)) {
    // A caller who already holds a token has no account/email/password to
    // present, so signing in is not available: POSTing /tokens with blanks is
    // rejected -- the server answers 400 MESSAGE_NOT_READABLE for an empty
    // password. Refreshing the token both validates it and returns the account
    // and person behind it. POST, as minting a token is (fm-server 4.6).
    const resp = await fetchWithin(`${baseUrl}/v1/tokens/refresh`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${tok}`,
        Accept: "application/json",
        "User-Agent": FM_NETWORK_CLIENT,
      },
    });
    const body = await bodyOf(resp);
    checkResponse(resp, body);
    return parseToken(readBody(body));
  }

  const acct = config.account ?? "";
  const email = config.email ?? "";
  const password = config.password ?? "";

  if (!acct) throw new ConfigurationError("Missing 'account' in configuration.");
  if (!email) throw new ConfigurationError("Missing 'email' in configuration.");
  if (!password) throw new ConfigurationError("Missing 'password' in configuration.");

  const authUrl = `${baseUrl}/v1/tokens`;
  const resp = await fetchWithin(authUrl, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Accept: "application/json",
      "User-Agent": FM_NETWORK_CLIENT,
    },
    body: JSON.stringify({
      username: `${acct}|${email}`,
      password,
    }),
  });
  const body = await bodyOf(resp);
  checkResponse(resp, body);
  return parseToken(readBody(body));
}
