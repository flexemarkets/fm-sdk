"""Flexemarkets Python SDK."""

from .client import Flexemarkets, Logger, RefreshTokens
from .enums import OrderRoute, OrderType, OrderSide, TimeInForce
from .events import (NO_SEQ, OrdersUpdate, FrameUnreadable, StreamReconnected, StreamDropped,
                     OrderAccepted, OrderRejected)
from .order_stream import PendingOrder
from .page import Page
from .snapshot import Snapshot
from .decimals import Decimals
from .exceptions import (
    AccountNameConflictError,
    ApiError,
    AuthenticationError,
    AuthorizationError,
    ConfigurationError,
    ConflictError,
    ConnectionFailedError,
    FlexemarketsError,
    HttpError,
    InvalidArgumentError,
    OrderOutcomeUnknownError,
    OrderRefusedLocallyError,
    PersonHasMarketplaceDataError,
)
# fm.Desk is what Flexemarkets.desk() returns, as it is in Java and TypeScript:
# the handle on a shared desk. fm.desk.Desk is that shared desk, which a caller
# never holds, so annotating a robot's `desk: Desk` with it was a type error.
from .desk import DeskHandle as Desk
from .desk import GapEvent, DeskRecovery, Subscription
from .orderbook import Book
from .trades import Trade, Tape
from .types import (
    ConflictFailure,
    ManagerOtpBundle,
    Account,
    Allotment,
    Assets,
    CallIndicative,
    ReplicationFile,
    ReplicationPackage,
    ReplicationRelease,
    ReplicationVerdict,
    MarketCurve,
    MarketPhase,
    Rung,
    CurrentSession,
    ClientConnection,
    Holding,
    Limit,
    Market,
    MarketCall,
    Marketplace,
    Order,
    ParticipantState,
    Person,
    Security,
    Session,
    TickGrid,
    Version,
    Token,
    Widget,
    WidgetPush,
    WidgetTarget,
    MarketplaceRobot,
    RobotManifest,
    RobotParameter,
    RobotParameterConfig,
    RobotParameterControl,
    RobotParameters,
)

__all__ = [
    "Flexemarkets",
    "RefreshTokens",
    "Logger",
    # amounts as decimal text, exactly
    "Decimals",
    # side and order type
    "OrderSide",
    "OrderRoute",
    "OrderType",
    "TimeInForce",
    # types
    "Account",
    "Allotment",
    "Assets",
    "CallIndicative",
    "ReplicationFile",
    "ReplicationPackage",
    "ReplicationRelease",
    "ReplicationVerdict",
    "MarketCurve",
    "MarketPhase",
    "Rung",
    "CurrentSession",
    "ClientConnection",
    "Holding",
    "Market",
    "MarketCall",
    "Marketplace",
    "Order",
    "ParticipantState",
    "Person",
    "Security",
    "Session",
    "TickGrid",
    "Widget",
    "WidgetPush",
    "WidgetTarget",
    "MarketplaceRobot",
    "RobotManifest",
    "RobotParameter",
    "RobotParameterConfig",
    "RobotParameterControl",
    "RobotParameters",
    "ConflictFailure",
    "ManagerOtpBundle",
    "Token",
    # orderbook & trades
    "Book",
    "Tape",
    "Trade",
    "Version",
    # market desk
    "Desk",
    "Subscription",
    "GapEvent",
    "DeskRecovery",
    # events
    "StreamDropped",
    "FrameUnreadable",
    "StreamReconnected",
    "OrdersUpdate",
    "OrderAccepted",
    "OrderRejected",
    # orders sent without waiting
    "PendingOrder",
    "Limit",
    # snapshot
    "Snapshot",
    "NO_SEQ",
    # page
    "Page",
    # exceptions
    "FlexemarketsError",
    "AuthenticationError",
    "AuthorizationError",
    "InvalidArgumentError",
    "OrderRefusedLocallyError",
    "OrderOutcomeUnknownError",
    "AccountNameConflictError",
    "ApiError",
    "HttpError",
    "PersonHasMarketplaceDataError",
    "ConflictError",
    "ConnectionFailedError",
    "ConfigurationError",
]
