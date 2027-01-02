"""Flexemarkets domain models."""

from __future__ import annotations

from collections.abc import Iterable
from datetime import datetime

from .decimals import Decimals
from .enums import OrderType, OrderSide, TimeInForce

from dataclasses import dataclass, field
from typing import Any


@dataclass
class Person:
    id: int = 0
    account_id: int = 0
    first_name: str | None = None
    last_name: str | None = None
    email: str | None = None
    roles: list[str] = field(default_factory=list)
    account_owner: bool = False
    created_date: "datetime | None" = None
    last_modified_date: "datetime | None" = None
    last_signed_in: "datetime | None" = None
    last_sign_in_method: str | None = None

    def display_name(self) -> "str | None":
        """The best human label this record carries: the trimmed full name, or
        the email when there is no name.

        Every consumer of :meth:`~fm.Flexemarkets.users` was writing this,
        because none of the three fields it reads can be relied on alone --
        ``first_name`` and ``last_name`` are each optional, and a person with
        neither still has to appear somewhere in a report.

        Deliberately not ``"Name <email>"``: that is a presentation choice, and
        a caller who wants it can compose one from this and ``email``.

        Returns the full name, else the email, else ``None`` -- and ``None``
        only for a record carrying neither, which fm-server does not produce
        since email is the account key.
        """
        name = f"{(self.first_name or '').strip()} {(self.last_name or '').strip()}".strip()
        if name:
            return name
        return self.email.strip() if self.email and self.email.strip() else None


@dataclass
class Account:
    id: int | None = None
    name: str | None = None
    description: str | None = None
    owner: Person | None = None
    approval: bool | None = None
    approval_description: str | None = None
    created_date: "datetime | None" = None
    last_modified_date: "datetime | None" = None

    def is_approved(self) -> bool:
        """Approved, treating "not yet decided" as not approved.

        The third state is kept on the field and folded away here, at the point
        of asking. Folding it in the parser would lose the difference between
        a pending account and a suspended one for every caller at once.
        """
        return self.approval is True


@dataclass
class Token:
    request_url: str | None = None
    person: Person | None = None
    account: Account | None = None
    token: str | None = None


@dataclass
class Approval:
    account: Account | None = None
    description: str | None = None
    approve: bool | None = None


@dataclass
class Security:
    """A position in one market, and how far short the holder may go.

    ``short_units`` is the absolute floor: the position may not fall below
    ``-short_units``, so ``available_units == units + short_units``. It reaches
    the client under two names -- fm-server's Asset emits
    ``initialShortUnits`` for a live session, the allotments path emits
    ``shortUnits`` -- and both are accepted. Requests carry ``shortUnits``.

    A live session's floor is the grant's allowance plus what a manager's
    RIGHTS adjustments have moved it by, so ``short_units`` from an Asset is
    ``initialShortUnits + adjustedShortUnits``. Reading the grant's alone left
    a robot on the old floor after a manager raised or lowered it.
    """

    market_id: int = 0
    units: int = 0
    available_units: int = 0
    short_units: int = 0
    can_buy: bool = False
    can_sell: bool = False
    # The units the session opened with. None when the response did not say:
    # "opened with none" and "nobody said" are different answers, and a
    # holdings export has to tell them apart. Never sent.
    initial_units: int | None = None
    # What a manager's adjustments have moved, net, since the open: units
    # given (+) or taken (-), and the change to the short allowance (already
    # in short_units). In ``units``, but not put there by trading, so the
    # units trading made are ``units - initial_units - adjusted_units``. None
    # when the response did not say (an allotment, or a server before 4.30,
    # which had no adjustments). Never sent.
    adjusted_units: int | None = None
    adjusted_short_units: int | None = None
    # Whether the holder's orders may rest in this market: False in a dealer
    # market for one who only takes, whose every LIMIT order the server makes
    # immediate or cancel. True when the response did not
    # say, as from a server older than the right.
    can_quote: bool = True


@dataclass
class Holding:
    marketplace_id: int = 0
    session_id: int = 0
    allocation_id: int = 0
    owner_id: int = 0
    name: str | None = None
    cash: int = 0
    available_cash: int = 0
    securities: list[Security] = field(default_factory=list)
    # The cash the session opened with, or None when the response did not say;
    # see Security.initial_units.
    initial_cash: int | None = None
    # Cash a manager's adjustments gave (+) or took (-), net, since the open:
    # in ``cash``, but not made by trading, so the cash trading made is
    # ``cash - initial_cash - adjusted_cash``. None when the response did not
    # say; see Security.adjusted_units.
    adjusted_cash: int | None = None
    # The credit line the allotment gave: how far below zero
    # ``cash`` may go. None when the response did not say.
    initial_credit_limit: int | None = None
    # The change adjustments made to the line, net; the line is the sum, as
    # ``credit_line()``.
    adjusted_credit_limit: int | None = None

    def credit_line(self) -> int:
        """The credit line as it stands: the allotment's and the changes to it; 0 is none."""
        return (self.initial_credit_limit or 0) + (self.adjusted_credit_limit or 0)

    def __post_init__(self) -> None:
        """Positions are never None and always in market order.

        So two holdings of the same positions are equal, whatever order the
        server listed them in.
        """
        self.securities = sorted(self.securities or [], key=lambda s: s.market_id)

    def security(self, market_id: int) -> Security | None:
        """The position in one market, or ``None`` if the holder has none.

        Was ``get_security``, which raised ValueError. Having no position in a
        market is ordinary -- it is what every holding looks like before the
        first allocation -- so asking is a question, not a mistake.
        """
        for s in self.securities:
            if s.market_id == market_id:
                return s
        return None

    def units(self) -> list[int]:
        return [s.units for s in self.securities]


def tick_round(value: int, minimum: int, maximum: int, tick: int) -> int:
    """A value moved down onto a bounded tick grid.

    The server applies this rule twice, to price and to units, spelling it the
    same way both times: a value must lie within its bounds and satisfy
    ``(value - minimum) % tick``. So the grid is anchored at the *minimum*, not
    at zero: with a floor of 110 and a tick of 25 the legal values are 110, 135,
    160.

    The ceiling is the highest legal tick rather than ``maximum`` itself:
    clamping to the maximum lands off the grid when the range is not a whole
    number of ticks, which is the case this exists for.

    A tick of zero marks a fixed dimension -- the bounds are equal and there is
    one legal value.
    """
    if tick <= 0:
        return min(max(value, minimum), maximum)

    highest = minimum + ((maximum - minimum) // tick) * tick
    rounded = minimum + ((value - minimum) // tick) * tick
    return min(max(rounded, minimum), highest)


@dataclass
class TickGrid:
    """The legal values for one dimension of a market: a range, and a step.

    A market has two of these, and the server enforces both the same way -- a
    value must lie within the bounds and satisfy ``(value - minimum) % tick``.
    Naming the pair is what stops ``create_market`` taking six adjacent
    integers, where transposing the price tick and the unit minimum would post
    cleanly and produce a market nobody could trade in.

    A ``tick`` of zero marks a fixed dimension: the bounds are equal and there
    is one legal value.
    """

    minimum: int = 0
    maximum: int = 0
    tick: int = 0

    @staticmethod
    def units(unit_decimals: int = Decimals.DEFAULT_UNIT_DECIMALS) -> "TickGrid":
        """The usual unit dimension: whole units, one to a hundred, counted in
        steps of ``10**-unit_decimals``.

        Whole units, not smallest steps: at three unit decimals this is 1000 to
        100000 by 1000 -- the one to a hundred units a person means -- rather
        than 0.001 to 0.100. At the default of 0 it is 1 to 100 by 1, what
        ``create_market`` uses when given none. Raises
        ``ValueError`` for negative ``unit_decimals``, or one whose grid would
        not fit a signed 64-bit integer, as Java refuses it.
        """
        if unit_decimals < 0:
            raise ValueError(f"unit_decimals must not be negative: {unit_decimals}")
        whole = 10 ** unit_decimals
        if whole * 100 > 2 ** 63 - 1:
            raise ValueError(f"unit_decimals is too large: {unit_decimals}")
        return TickGrid(whole, whole * 100, whole)

    def round(self, value: int) -> int:
        """*value* moved down onto this grid, clamped to it."""
        return tick_round(value, self.minimum, self.maximum, self.tick)


@dataclass
class Market:
    id: int = 0
    marketplace_id: int = 0
    name: str | None = None
    description: str | None = None
    symbol: str | None = None
    private_market: bool = False
    price_minimum: int = 0
    price_maximum: int = 0
    price_tick: int = 0
    unit_minimum: int = 0
    unit_maximum: int = 0
    unit_tick: int = 0
    # How it trades: MECHANISM_CONTINUOUS, an order trading the moment it
    # crosses, or MECHANISM_CALL, a call auction -- orders collect, and a call
    # clears them all at one price. Continuous when the server does not say.
    mechanism: str = "CONTINUOUS"
    # For a call market, the seconds between calls while the session is open,
    # or None when only a manager calls it.
    call_interval_seconds: int | None = None
    # For a call market, whether what a call leaves unfilled waits for the next
    # one. True when the server does not say.
    call_carry: bool = True
    # The decimal places a price, the price tick and the price bounds carry: at
    # 2, a price of 5000 is 50.00. 2 when the server does not say; Decimals
    # converts.
    price_decimals: int = Decimals.DEFAULT_PRICE_DECIMALS
    # The decimal places units, the unit tick and the unit bounds carry, and so
    # the grants and holdings of this market's asset: at 0 units are whole. 0
    # when the server does not say.
    unit_decimals: int = Decimals.DEFAULT_UNIT_DECIMALS
    # For a call market, what it shows of its book during the call:
    # CALL_BOOK_SEALED, a participant's own orders only, or
    # CALL_BOOK_INDICATIVE, also the price it would clear at now and the
    # volume (CallIndicative). Sealed when the server does not say.
    call_book: str = "SEALED"
    # For a call market, who trades at the margin -- the one price level of the
    # long side a call cannot fill whole: RATIONING_TIME, the earlier order
    # first; RATIONING_PRO_RATA, each in proportion to its units; or
    # RATIONING_RANDOM, in an order drawn from a seed the call records. Better
    # prices always trade whole. Time when the server does not say, as every
    # call cleared before fm-server 4.31.
    call_rationing: str = "TIME"
    # For an LMSR market, b in units: how many units bought move its price
    # from one half to about 0.73. None for any other market; 20 for an LMSR
    # market that does not say.
    lmsr_depth: int | None = None
    # For an LMSR market, how many of the curve's prices it shows each way
    # (MarketCurve). None for any other market; 5 for one that does not say.
    lmsr_levels: int | None = None
    # For an LMSR market, the outcome group it is one of (fm-server 4.64):
    # the LMSR markets of a marketplace with the same number are n mutually
    # exclusive outcomes priced on one curve, their prices summing to one
    # (outcomes()). None for a market in no group (the server's 0) and for
    # any other market.
    lmsr_group: int | None = None
    # For a continuous market, who of the orders resting at one price fills
    # when an incoming order cannot take them all: ALLOCATION_TIME, the earlier
    # first; ALLOCATION_PRO_RATA, each in proportion to its units; or
    # ALLOCATION_SIZE, the largest first. Better prices always fill first.
    # Time when the server does not say, as every market matched before
    # allocation rules.
    allocation_rule: str = "TIME"
    # For a continuous market, whether it takes hidden and iceberg orders:
    # a limit order there may name display_units, the units the book shows of
    # it at a time. False when the server does not say, as no
    # market took them before.
    hidden_orders: bool = False
    # For a posted market (is_posted()), how many seconds posting lasts.
    # None when the manager ends it, and for any other market.
    posting_seconds: int | None = None
    # For a posted market, how many seconds shopping lasts, then the next round
    # begins. None when the manager begins it, and for any other market.
    shopping_seconds: int | None = None
    # For a posted market, how many seconds each shopper has alone, in a random
    # order. None when everyone shops at once, and for any other market.
    turn_seconds: int | None = None

    MECHANISM_CONTINUOUS = "CONTINUOUS"
    MECHANISM_CALL = "CALL"
    # The market trades against a house that prices it on the logarithmic
    # market scoring rule: every order fills at once, a unit
    # at a time at each unit's price on the curve, as far as its limit
    # allows, and the rest is cancelled. Nothing rests; MarketCurve shows the
    # prices where a book would be.
    MECHANISM_LMSR = "LMSR"
    # The market runs in rounds: sellers post a price each,
    # unseen; the posts are shown together and stand; buyers take them.
    # MarketPhase says where a round is.
    MECHANISM_POSTED_OFFER = "POSTED_OFFER"
    # The same with the sides swapped: buyers post, and sellers sell to them.
    MECHANISM_POSTED_BID = "POSTED_BID"
    CALL_BOOK_SEALED = "SEALED"
    CALL_BOOK_INDICATIVE = "INDICATIVE"
    # The earlier order first, the last in part.
    RATIONING_TIME = "TIME"
    # Each order at the margin by its units, in whole steps of the unit tick;
    # what whole steps leave goes a step at a time to the largest remainder,
    # then the earlier order.
    RATIONING_PRO_RATA = "PRO_RATA"
    # In an order drawn from a seed the call records (MarketCall.seed), then as
    # by time: the same book and seed clear to the same trades.
    RATIONING_RANDOM = "RANDOM"
    # At one price in a continuous market, the earlier order first, the last
    # in part: how every market matched before allocation rules.
    ALLOCATION_TIME = "TIME"
    # Each resting order at the price by its units, in whole steps of the unit
    # tick; what whole steps leave goes a step at a time to the largest
    # remainder, then the earlier order. The incoming order's owner's own
    # orders are left out.
    ALLOCATION_PRO_RATA = "PRO_RATA"
    # The order with the most units left first, the earlier on a tie, the
    # last in part.
    ALLOCATION_SIZE = "SIZE"

    def is_call(self) -> bool:
        """Whether this is a call auction, where a crossing order rests until a
        call rather than trading, and a participant sees only their own resting
        orders."""
        return self.mechanism == Market.MECHANISM_CALL

    def is_lmsr(self) -> bool:
        """Whether this market trades against an LMSR house: an order fills at
        once at the curve's prices and the rest is cancelled.
        :meth:`Flexemarkets.curve` reads where it is, and the stream delivers
        each move as a :class:`MarketCurve`."""
        return self.mechanism == Market.MECHANISM_LMSR

    def is_posted(self) -> bool:
        """Whether this market runs in rounds of posting and shopping, a posted
        offer or a posted bid. :meth:`Flexemarkets.market_phase` reads where it
        is, and the stream delivers each change as a :class:`MarketPhase`."""
        return self.mechanism in (Market.MECHANISM_POSTED_OFFER, Market.MECHANISM_POSTED_BID)

    def outcomes(self, markets: Iterable[Market]) -> list[Market]:
        """The outcomes this market is priced with, as fm-server groups them
        (fm-server 4.64): the LMSR markets of *markets* in its marketplace
        with its ``lmsr_group``, itself among them, by id. Their prices sum
        to one before rounding to the tick, and a trade in one moves them
        all. A market in no group, or alone in its group, is a binary
        contract and its only outcome, as is any market not LMSR.

        *markets* is the marketplace's markets, as
        :meth:`Flexemarkets.markets` reads them.
        """
        if self.lmsr_group is None:
            return [self]
        found = sorted(
            (m for m in markets
             if m.marketplace_id == self.marketplace_id and m.lmsr_group == self.lmsr_group),
            key=lambda m: m.id,
        )
        return found if len(found) >= 2 else [self]

    def shows_indicative(self) -> bool:
        """Whether this is a call market that publishes the price its book
        would clear at now: :meth:`Flexemarkets.indicative` reads it, and the
        stream delivers each change as a :class:`CallIndicative`."""
        return self.is_call() and self.call_book == Market.CALL_BOOK_INDICATIVE

    def price_round(self, price: int) -> int:
        """*price* moved down to the nearest price this market will accept."""
        return tick_round(price, self.price_minimum, self.price_maximum, self.price_tick)

    def unit_round(self, units: int) -> int:
        """*units* moved down to the nearest size this market will accept.

        The counterpart to :meth:`price_round`, which did not exist even though
        the server checks units on exactly the same terms and refuses with
        "units is not on a tic".
        """
        return tick_round(units, self.unit_minimum, self.unit_maximum, self.unit_tick)


@dataclass
class MarketCall:
    """One call of a call-auction market: when it was made, what made it, and
    what it cleared.

    A call trades every crossing order in the market at one price: the price at
    which the most units trade, then the one leaving the least imbalance, then
    the midpoint of the range those span. Its trades arrive as orders, as every
    trade does; this is the record of the call itself.
    """
    id: int = 0
    marketplace_id: int = 0
    market_id: int = 0
    session_id: int = 0
    called_date: "datetime | None" = None
    # TRIGGER_MANUAL, a manager's Clear now, or TRIGGER_INTERVAL, the schedule.
    trigger: str | None = None
    # The clearing price, or None when the book did not cross.
    price: int | None = None
    volume: int = 0
    # Units bid at or above the price, and offered at or below it; every bid
    # and every ask when nothing cleared.
    demand: int = 0
    supply: int = 0
    buy_orders: int = 0
    sell_orders: int = 0
    # Whether what it left unfilled waits for the next call.
    carry: bool = True
    # Who traded at the margin: one of the Market.RATIONING_* rules, the
    # market's when the call was made. Time from a server older than
    # rationing (fm-server 4.31).
    rationing: str = "TIME"
    # For a RATIONING_RANDOM call, the seed its margin was drawn with, below
    # 2^53; None for any other. The same book and seed clear to the same trades.
    seed: int | None = None
    # The id of the first call of a Clear all, on every call it made together;
    # None for a call of one market (fm-server 4.48).
    call_group: int | None = None

    TRIGGER_MANUAL = "MANUAL"
    TRIGGER_INTERVAL = "INTERVAL"


@dataclass
class CurrentSession:
    """A marketplace's current session, as ``GET /marketplaces/current-sessions``
    lists it: which session is current and its state, without the rest of the
    session."""
    marketplace_id: int = 0
    # Its current session.
    session_id: int = 0
    # That session's state: OPEN, PAUSED or CLOSED.
    state: str = ""


@dataclass
class ReplicationRelease:
    """A release of fm-server."""
    # Its version, e.g. 4.76.0.
    version: str = ""
    # Its commit, abbreviated.
    commit: str = ""


@dataclass
class ReplicationFile:
    """A replication package's zip: what it is and where it came from."""
    # The zip's SHA-256, the same as its archived copy's.
    sha256: str = ""
    bytes: int = 0
    # Its format, e.g. fm-replication-package/2.
    format: str = ""
    rounds: int = 0
    # The participants trading in them; None when not recorded.
    participants: int | None = None
    # The release its rounds were recorded on; None when not recorded.
    recorded_on: ReplicationRelease | None = None


@dataclass
class ReplicationVerdict:
    """What one release did with a replication package: it replayed the
    package on the run the release was cut from, and of its rounds this many
    reproduced -- every holding, and the tape trade for trade. Every round
    reproduced is ``reproduced == rounds``.
    """
    version: str = ""
    # Its commit, abbreviated.
    commit: str = ""
    # When it was released, as ISO date text (2026-12-22).
    date: str = ""
    # The package's rounds.
    rounds: int = 0
    # How many of them reproduced.
    reproduced: int = 0
    # The SHA-256 of the package it replayed.
    package_sha256: str = ""


@dataclass
class ReplicationPackage:
    """A replication package a paper cites, and every release's verdict on it:
    the page a paper's QR code opens (``/r/<slug>``) reads this. Public: read
    it with no account. Each fm-server release replays every package it
    carries before it is released, so the newest verdict is the release the
    server runs, and a miss can only be an older release's.
    """
    # The name in its page's address.
    slug: str = ""
    # What the page calls it.
    title: str = ""
    # The study, and what its rounds show; None when not given.
    summary: str | None = None
    # The paper's citation; None when not given.
    paper: str | None = None
    # The paper's address, None until it has one.
    paper_url: str | None = None
    # The DOI of the archived copy, None until it has one.
    archive_doi: str | None = None
    # The package itself ("package" on the wire).
    file: ReplicationFile | None = None
    # Each release's verdict, newest first; empty before any.
    verdicts: list[ReplicationVerdict] = field(default_factory=list)


@dataclass
class CallIndicative:
    """What an indicative call market's book would clear at if it were called
    now: the price and volume a call would make, and nothing of the orders
    behind them.

    The server works it out after each batch of orders that touched the
    market, and after each call, and publishes it only when it changed. Two
    values can arrive out of order, so keep the one with the highest ``seq``
    for the session: read it on subscribe, then apply only values with a
    higher ``seq``.
    """
    marketplace_id: int = 0
    market_id: int = 0
    # The session whose book it is.
    session_id: int = 0
    # The price the book would clear at, or None when nothing crosses.
    price: int | None = None
    # Units that would trade there; 0 when nothing crosses.
    volume: int = 0
    # Rises with each change in the market; 0 for a value read before any was
    # published.
    seq: int = 0
    # When it was worked out.
    at: "datetime | None" = None


@dataclass
class Rung:
    """One price on an LMSR market's curve, and the units the house trades there."""
    # The price, in the market's price steps.
    price: int = 0
    units: int = 0


@dataclass
class MarketCurve:
    """Where an LMSR market is on its curve: the prices shown where a book
    would be. They are computed from the house's position, never resting
    orders, so an order at an ask buys there now.

    The server publishes it after each batch of orders that moved the market.
    Two values can arrive out of order, so keep the one with the highest
    ``seq`` for the session: read it on subscribe, then apply only values with
    a higher ``seq``.
    """
    marketplace_id: int = 0
    market_id: int = 0
    # The session it is the curve of.
    session_id: int = 0
    # The house's net units sold; 0 is where every market opens, at one half.
    q: int = 0
    # b, in units: how many move the price from one half to about 0.73.
    depth: int = 0
    # The curve's price at q, the probability it says, on the market's tick.
    price: int = 0
    # The prices a participant buys at, nearest first, units merged at equal prices.
    asks: list[Rung] = field(default_factory=list)
    # The prices a participant sells at, nearest first.
    bids: list[Rung] = field(default_factory=list)
    # Rises with each move; 0 for a value read before any was published.
    seq: int = 0
    # When it was worked out.
    at: "datetime | None" = None


@dataclass
class MarketPhase:
    """Where a posted market (:meth:`Market.is_posted`) is in its round.
    While ``POSTING``, one side posts a price each, unseen;
    while ``SHOPPING``, the posts are shown and stand, and the other side takes
    them.

    The server publishes it at each change. Two values can arrive out of order,
    so keep the one with the highest ``seq`` for the session. The stream's says
    how many shop in turn and whose place it is, never who: read your own place
    with :meth:`Flexemarkets.market_phase` once shopping begins, and it is your
    turn when ``turn`` reaches it.
    """
    marketplace_id: int = 0
    market_id: int = 0
    # The session's original, which a pause and resume share.
    session_id: int = 0
    # 1 for the session's first.
    round: int = 0
    phase: str = ""
    # Whether the session is open, so the times count down.
    running: bool = False
    # What is left of the phase; None when it has no time set.
    remaining_ms: int | None = None
    # The place of whoever shops now; None when all shop at once, or no turn is left.
    turn: int | None = None
    # How many shop in turn; 0 when all shop at once.
    turns: int = 0
    # What is left of the turn; None when there is none.
    turn_remaining_ms: int | None = None
    # The reader's own place; None on the stream, and for someone not in the order.
    your_turn: int | None = None
    # Rises with each change.
    seq: int = 0
    # When this was so.
    at: "datetime | None" = None

    # One side posts prices, unseen by the others.
    POSTING = "POSTING"
    # The posts are shown and stand; the other side takes them.
    SHOPPING = "SHOPPING"


@dataclass
class Marketplace:
    id: int = 0
    name: str | None = None
    description: str | None = None
    markets: list[Market] = field(default_factory=list)
    # The decimal places cash, available cash, starting capital and payoffs
    # carry: at 2, cash of 5000 is 50.00. 2 when the server does not say.
    cash_decimals: int = Decimals.DEFAULT_CASH_DECIMALS
    # The schedule its call markets share, in seconds, or None when each keeps
    # its own (fm-server 4.48).
    call_interval_seconds: int | None = None


@dataclass
class Session:
    marketplace_id: int = 0
    allocation_id: int = 0
    id: int = 0
    original: int = 0
    state: str | None = None
    name: str | None = None
    description: str | None = None
    open_date: "datetime | None" = None
    close_date: "datetime | None" = None
    created_date: "datetime | None" = None
    last_modified_date: "datetime | None" = None

    STATE_INIT = "INIT"
    STATE_OPEN = "OPEN"
    STATE_PAUSED = "PAUSED"
    STATE_CLOSED = "CLOSED"


@dataclass
class Order:
    id: int = 0
    original: int = 0
    supplier: int = 0
    consumer: int | None = None
    type: "OrderType | None" = None
    side: "OrderSide | None" = None
    units: int = 0
    price: int = 0
    owner_id: int | None = None
    marketplace_id: int = 0
    session_id: int = 0
    symbol: str | None = None
    market_id: int = 0
    owner_target: str | None = None
    client_description: str | None = None
    # A private order's counterparty, by owner id: what a session's order
    # history carries in place of owner_target. None for an untargeted order,
    # and wherever the server does not send it.
    owner_target_id: int | None = None
    created_date: "datetime | None" = None
    last_modified_date: "datetime | None" = None
    # Whether the order is the reader's own, as the server judged it for the
    # connection that read it. Not derivable from owner_id: a manager viewing
    # as a participant sees that participant's orders as mine. None when the
    # response did not say.
    mine: bool | None = None
    # The session the order was first placed in, when it was carried into a
    # later one; None when the response did not say.
    original_session_id: int | None = None
    # The id the submitting client named the order with, as fm-server keeps it
    # on the order. What ties an order arriving on the stream to the one a
    # client sent over the socket; None for an order sent without one.
    submission_id: str | None = None
    # How long what did not trade at once may rest: None for good till
    # cancelled, else IOC or FOK (fm-server 4.30). IOC on a CANCEL marks the
    # one the exchange wrote for an IOC order's rest.
    time_in_force: "TimeInForce | None" = None
    # What a limit order did on arrival, on the answer to its sender only:
    # the units it traded, their average price in the market's price units
    # (None when none traded), and for IOC the units the exchange cancelled.
    # None wherever the server did not say -- every other order, a resend's
    # answer, and any server before 4.30.
    filled_units: int | None = None
    average_price: float | None = None
    cancelled_units: int | None = None
    # For a hidden or iceberg limit order, the units the book
    # shows of it at a time: 0 for a hidden order, which shows nothing. None for
    # an order that shows every unit, and wherever the server does not say --
    # it says only on the caller's own orders, or to a manager.
    display_units: int | None = None
    # Of the order's units, how many the book does not show; on a trade's leg
    # of a hidden or iceberg order, how many of its units traded came from its
    # hidden part (0 for one that took the book). None as display_units is, and
    # on every ordinary leg, whatever it traded with.
    hidden_units: int | None = None


@dataclass
class Limit:
    """A limit order to place: :meth:`~fm.client.Flexemarkets.submit_limit`'s
    arguments, as one value, for
    :meth:`~fm.client.Flexemarkets.submit_limits` to take several of. The
    marketplace is the call's, and the submission id is made when it is sent.
    """
    market_id: int
    side: str
    units: int
    price: int
    owner_target: str | None = None
    owner_target_id: int | None = None
    client_description: str | None = None



@dataclass
class Allotment:
    id: int | None = None
    allocation_id: int | None = None
    marketplace_id: int | None = None
    owner_id: int | None = None
    name: str | None = None
    assets: Assets | None = None


@dataclass
class Assets:
    id: int | None = None
    name: str | None = None
    cash: int = 0
    securities: list[Security] = field(default_factory=list)
    # The credit line; None is none.
    credit_limit: int | None = None


@dataclass
class ParticipantState:
    """One participant's private study state for one allocation, as stored.

    Private means the participant never receives it: panels that read it are
    evaluated on the server and only their rendered values travel. Keyed on
    the allocation because it is uploaded before the session that consumes
    it exists -- staged like an allotment, landing when a closed session
    opens, which is also what scopes it to that session.

    ``fields`` is open: numbers, text, or lists of numbers under the names
    the upload declared.
    """
    marketplace_id: int | None = None
    allocation_id: int | None = None
    owner_id: int | None = None
    owner_email: str | None = None
    fields: dict[str, Any] = field(default_factory=dict)


@dataclass
class WidgetTarget:
    """Who a pushed widget is for: the whole marketplace, or one participant.

    ``scope`` is ``"MARKETPLACE"`` or ``"USER"``; ``user_id`` names the
    participant for a ``USER`` widget and is None otherwise. A user-scoped
    widget outranks a marketplace one of the same key for that participant.
    """
    scope: str
    user_id: int | None = None


@dataclass
class WidgetPush:
    """One widget as a study pushes it: content for the panel naming ``key``.

    A push to the same target and key replaces the last one. ``content`` is a
    closed schema the server enforces -- ``text``, ``kv``, ``table`` or
    ``log``, each a ``kind`` plus its own fields, never markup -- and is passed
    through as a dict so the server's validator is the one place the rules
    live. ``target`` None means the marketplace; ``emphasis`` is ``normal``
    (when None), ``strong`` or ``warn``; ``ttl_seconds`` blanks the panel that
    long after the push, None for never.
    """
    key: str
    content: dict[str, Any]
    target: WidgetTarget | None = None
    title: str | None = None
    emphasis: str | None = None
    ttl_seconds: int | None = None


@dataclass
class Widget:
    """One pushed widget as the server stored it.

    Identity is the marketplace, scope, participant and key: a push to the same
    four replaces what was there. Every widget in a marketplace is cleared when
    its session closes. ``last_modified_date`` is the last push, which is what
    ``ttl_seconds`` counts from.
    """
    id: int | None = None
    marketplace_id: int | None = None
    scope: str | None = None
    user_id: int | None = None
    key: str | None = None
    title: str | None = None
    emphasis: str | None = None
    ttl_seconds: int | None = None
    content: dict[str, Any] = field(default_factory=dict)
    created_date: "datetime | None" = None
    last_modified_date: "datetime | None" = None


@dataclass
class RobotParameter:
    """One parameter a robot declares.

    ``min`` and ``max`` are the robot's hard bounds -- what is physically
    valid, not what suits a study -- and None when it declares none. A
    manager's range must sit inside them. ``default_value`` is what the robot
    runs on unless configured; the wire spells it ``default``. ``choices`` are
    the only values the parameter may take, e.g. a trader's ``buyer`` and
    ``seller``; empty when the robot declares none, as every parameter did
    before fm-server 4.61, and any value goes.
    """
    name: str = ""
    label: str | None = None
    description: str | None = None
    type: str | None = None
    value_type: str | None = None
    required: bool = False
    default_value: str | None = None
    unit: str | None = None
    min: float | None = None
    max: float | None = None
    choices: list[str] = field(default_factory=list)


@dataclass
class RobotParameters:
    """A robot's parameters, grouped by who may set them.

    A ``platform`` parameter -- a credential, an endpoint -- is never a
    manager's to configure, and the server refuses one. A group the manifest
    leaves out is empty.
    """
    manager: list[RobotParameter] = field(default_factory=list)
    user: list[RobotParameter] = field(default_factory=list)
    platform: list[RobotParameter] = field(default_factory=list)


@dataclass
class RobotManifest:
    """What a robot declares about itself: its id, version and parameters."""
    id: str = ""
    version: str | None = None
    name: str | None = None
    description: str | None = None
    parameters: RobotParameters = field(default_factory=RobotParameters)


@dataclass
class RobotParameterControl:
    """The range a manager exposes to participants for one robot parameter.

    Both ends are inclusive. ``step`` is how the participant's control moves;
    the server refuses a launch value outside the range, not one off the step.

    A control with no bounds at all (each None) is open: the parameter is not
    a number -- a market symbol, or a group such as fm-maker's SIDE SYMBOL
    PRICE rows -- and the participant chooses among what the marketplace has
    (fm-server 4.61).
    """
    min: float | None
    max: float | None
    step: float | None


@dataclass
class RobotParameterConfig:
    """How a manager has disposed of one robot parameter in one marketplace.

    ``value`` is always present. ``control`` None means the value is fixed and
    the participant's launch form shows it read-only; ``exposed`` is True
    exactly when there is a control, bounded or open.
    """
    marketplace_id: int | None = None
    robot_id: str = ""
    param_name: str = ""
    value: str = ""
    control: RobotParameterControl | None = None
    exposed: bool = False


@dataclass
class MarketplaceRobot:
    """One robot the marketplace's robot host offers, as the marketplace sees it.

    ``configuration`` holds only the parameters a manager has disposed of; a
    parameter with no entry runs on the manifest's default and is not shown to
    participants.
    """
    manifest: RobotManifest = field(default_factory=RobotManifest)
    enabled: bool = False
    configuration: list[RobotParameterConfig] = field(default_factory=list)


@dataclass
class ClientConnection:
    marketplace_id: int = 0
    connection_id: int = 0
    owner_id: int = 0
    established: "datetime | None" = None
    terminated: "datetime | None" = None
    description: str | None = None
    #: The session the connection was attached during, or None when the
    #: marketplace has never opened one. How a study works out who was present
    #: in a finished run -- which is not the same question as who is attached
    #: now, and was silently unanswerable before 0.0.11.
    session_id: int | None = None


@dataclass
class ManagerOtpEntry:
    user_id: int = 0
    email: str | None = None
    otp: str | None = None


@dataclass
class ManagerOtpBundle:
    """One-time passcodes a manager mints on behalf of their users.

    Credentials, and short-lived: ``expires_at`` is when the whole bundle
    stops working, not a per-entry deadline. This is how a classroom signs
    in without passwords being handed around, which is also why nothing
    here should be logged.
    """

    expires_at: "datetime | None" = None
    otps: list[ManagerOtpEntry] = field(default_factory=list)


@dataclass
class Version:
    version: int = 0


@dataclass
class ConflictFailure:
    status: str | None = None
    error: str | None = None
    message: str | None = None
    path: str | None = None
    suggested_name: str | None = None
