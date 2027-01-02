/** Flexemarkets TypeScript SDK. */

// Types
export type {
  Person,
  Account,
  Allotment,
  Assets,
  ManagerOtpBundle,
  Token,
  Security,
  Holding,
  Market,
  MarketCall,
  CallIndicative,
  ReplicationPackage,
  ReplicationFile,
  ReplicationRelease,
  ReplicationVerdict,
  MarketCurve,
  MarketPhase,
  Rung,
  CurrentSession,
  Marketplace,
  Session,
  Order,
  Limit,
  OrderRoute,
  ParticipantState,
  Widget,
  WidgetPush,
  WidgetTarget,
  MarketplaceRobot,
  RobotManifest,
  RobotParameter,
  RobotParameterConfig,
  RefreshTokens,
  Logger,
  RobotParameterControl,
  RobotParameters,
  ClientConnection,
  TickGrid,
  Version,
  ConflictFailure,
} from "./types.js";

export {
  OrderSide,
  OrderType,
  TimeInForce,
  toSide,
  toOrderType,
  toTimeInForce,
  SESSION_STATE_INIT,
  SESSION_STATE_OPEN,
  SESSION_STATE_PAUSED,
  SESSION_STATE_CLOSED,
  getSecurity,
  isApproved,
  orderedSecurities,
  holdingUnits,
  creditLine,
  priceRound,
  unitRound,
  isCall,
  showsIndicative,
  isLmsr, isPosted,
  outcomes,
  MARKET_MECHANISM_CONTINUOUS,
  MARKET_MECHANISM_CALL,
  MARKET_MECHANISM_LMSR, MARKET_MECHANISM_POSTED_OFFER, MARKET_MECHANISM_POSTED_BID, MARKET_PHASE_POSTING, MARKET_PHASE_SHOPPING,
  MARKET_CALL_BOOK_SEALED,
  MARKET_CALL_BOOK_INDICATIVE,
  MARKET_RATIONING_TIME,
  MARKET_RATIONING_PRO_RATA,
  MARKET_RATIONING_RANDOM,
  MARKET_ALLOCATION_TIME,
  MARKET_ALLOCATION_PRO_RATA,
  MARKET_ALLOCATION_SIZE,
  MARKET_CALL_TRIGGER_MANUAL,
  MARKET_CALL_TRIGGER_INTERVAL,
  tickRound,
  gridRound,
  unitGrid,
  displayName,
} from "./types.js";

// Client
export {
  Flexemarkets,
  FlexemarketsError,
  AuthenticationError,
  AuthorizationError,
  InvalidArgumentError,
  OrderRefusedLocallyError,
  OrderOutcomeUnknownError,
  ConnectionFailedError,
  ConfigurationError,
  ConflictError,
  HttpError,
  ApiError,
  AccountNameConflictError,
  PersonHasMarketplaceDataError,
} from "./client.js";

export { toInstant } from "./timestamps.js";

// Amounts as decimal text, exactly -- the one place a power of ten is applied.
export { Decimals } from "./decimals.js";

// Order utils -- what can only be worked out from a set of orders together.
//
// isBuy, isSell, isCancel and isLimit are deliberately not here. They became
// one-line comparisons the moment side and type became enums: OrderSide.BUY ===
// order.side says the same thing as isBuy(order), reads the same way, and is
// one fewer name to know. Java deleted them outright; they survive here only
// because this SDK's own code uses them, where Java's did not.
//
// contra stays: OrderSide is a string union in TypeScript, so unlike Java and
// Python it cannot carry the method that replaced this.
export {
  contra,
  findOrder,
  isAvailable,
  isConsumed,
  isConsumedOrSplit,
  isResting,
  isSplit,
  isSubmit,
  isSupplier,
  isSymbol,
  limit,
} from "./order-utils.js";

// Order book
export { Book } from "./orderbook.js";

// Tape
export { Tape, tradeOf } from "./trades.js";
export type { Trade } from "./trades.js";

// Events
export type {
  StompFrame,
  StreamDropped,
  StreamReconnected,
  FrameUnreadable,
  OrderAccepted,
  OrderRejected,
  FmEvent,
  EventCallback,
} from "./stomp.js";

// Orders sent without waiting
export { PendingOrder } from "./order-stream.js";

// Desk
export type { Desk, Subscription, GapEvent, DeskRecovery } from "./desk.js";
export type { Snapshot } from "./snapshot.js";
export { Page } from "./page.js";
export { NO_SEQ } from "./stomp.js";
export type { OrdersUpdate } from "./stomp.js";
