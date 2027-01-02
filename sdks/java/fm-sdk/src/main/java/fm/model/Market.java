package fm.model;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

import fm.Decimals;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
/**
 * One market: what it is called, and what the server will accept in it.
 *
 * <p>Price and units are each a bounded grid. The server checks both as
 * {@code (value - minimum) % tick}, so the legal values are anchored at the
 * minimum rather than at zero -- on a market with {@code priceMinimum=1} and
 * {@code priceTick=2} the legal prices are odd. Round with
 * {@link #priceRound} and {@link #unitRound} rather than by hand.
 *
 * @param id             the market's id
 * @param marketplaceId  the marketplace it belongs to
 * @param name           its name
 * @param description    its description
 * @param symbol         its symbol, which is how orders name it
 * @param privateMarket  whether it is hidden from ordinary participants
 * @param priceMinimum   the lowest legal price
 * @param priceMaximum   the highest legal price
 * @param priceTick      the price step; the grid is anchored at
 *                       {@code priceMinimum}, not at zero
 * @param unitMinimum    the smallest legal size
 * @param unitMaximum    the largest legal size
 * @param unitTick       the size step, on the same terms as {@code priceTick}
 * @param mechanism      how it trades: {@link #MECHANISM_CONTINUOUS}, an order
 *                       trading the moment it crosses, or {@link #MECHANISM_CALL},
 *                       a call auction -- orders collect, and a call clears them
 *                       all at one price; continuous when the
 *                       server does not say
 * @param callIntervalSeconds for a call market, the seconds between calls while
 *                       the session is open, or null when only a manager calls it
 * @param callCarry      for a call market, whether what a call leaves unfilled
 *                       waits for the next one; true when the server does not say
 * @param priceDecimals  the decimal places a price, the price tick and the price
 *                       bounds carry: at 2, a price of 5000 is 50.00; 2 when the
 *                       server does not say. {@link Decimals} converts
 * @param unitDecimals   the decimal places units, the unit tick and the unit
 *                       bounds carry, and so the grants and holdings of this
 *                       market's asset: at 0 units are whole; 0 when the server
 *                       does not say
 * @param callBook       for a call market, what it shows of its book during the
 *                       call: {@link #CALL_BOOK_SEALED}, a participant's own
 *                       orders only, or {@link #CALL_BOOK_INDICATIVE}, also the
 *                       price it would clear at now and the volume
 *                       ({@link CallIndicative}); sealed when the server does
 *                       not say
 * @param callRationing  for a call market, who trades at the margin -- the one
 *                       price level of the long side a call cannot fill whole:
 *                       {@link #RATIONING_TIME}, the earlier order first;
 *                       {@link #RATIONING_PRO_RATA}, each in proportion to its
 *                       units; or {@link #RATIONING_RANDOM}, in an order drawn
 *                       from a seed the call records. Better prices always
 *                       trade whole. Time when the server does not say
 * @param lmsrDepth      for an {@link #MECHANISM_LMSR LMSR} market, b in units:
 *                       how many units bought move its price from one half
 *                       to about 0.73; null for any other market, and 20 for
 *                       an LMSR market that does not say
 * @param lmsrLevels     for an LMSR market, how many of the curve's prices
 *                       it shows each way ({@link MarketCurve}); null for any
 *                       other market, and 5 for one that does not say
 * @param lmsrGroup      for an LMSR market, the outcome group it is one of
 *                       (fm-server 4.64): the LMSR markets of a marketplace
 *                       with the same number are n mutually exclusive
 *                       outcomes priced on one curve, their prices summing to
 *                       one ({@link #outcomes}). Null for a market in no
 *                       group (the server's 0) and for any other market
 * @param allocationRule for a continuous market, who of the orders resting at
 *                       one price fills when an incoming order cannot take
 *                       them all: {@link #ALLOCATION_TIME}, the earlier first;
 *                       {@link #ALLOCATION_PRO_RATA}, each in proportion to its
 *                       units; or {@link #ALLOCATION_SIZE}, the largest first.
 *                       Better prices always fill first. Time when the server
 *                       does not say, as every market matched before
 *                       allocation rules
 * @param hiddenOrders   for a continuous market, whether it takes hidden and
 *                       iceberg orders: a limit order there
 *                       may name {@code displayUnits}, the units the book shows
 *                       of it at a time. False when the server does not say,
 *                       as no market took them before
 * @param postingSeconds for a {@link #isPosted posted} market, how long posting
 *                       lasts; null when the manager ends it,
 *                       and for any other market
 * @param shoppingSeconds for a posted market, how long shopping lasts, then the
 *                       next round begins; null when the manager begins it, and
 *                       for any other market
 * @param turnSeconds    for a posted market, how long each shopper has alone, in
 *                       a random order; null when everyone shops at once, and
 *                       for any other market
 */

@JsonIgnoreProperties(ignoreUnknown = true)
public record Market(
    long id,
    long marketplaceId,
    String name,
    String description,
    String symbol,
    boolean privateMarket,
    long priceMinimum,
    long priceMaximum,
    long priceTick,
    long unitMinimum,
    long unitMaximum,
    long unitTick,
    String mechanism,
    Integer callIntervalSeconds,
    Boolean callCarry,
    Integer priceDecimals,
    Integer unitDecimals,
    String callBook,
    String callRationing,
    Integer lmsrDepth,
    Integer lmsrLevels,
    Integer lmsrGroup,
    String allocationRule,
    boolean hiddenOrders,
    Integer postingSeconds,
    Integer shoppingSeconds,
    Integer turnSeconds) {

    /** The market trades continuously: an order trades when it crosses. */
    public static final String MECHANISM_CONTINUOUS = "CONTINUOUS";

    /** The market is a call auction: orders collect, and a call clears them together. */
    public static final String MECHANISM_CALL = "CALL";

    /**
     * The market trades against a house that prices it on the logarithmic
     * market scoring rule: every order fills at once, a unit at a time at each
     * unit's price on the curve, as far as its limit allows, and the rest is
     * cancelled. Nothing rests; {@link MarketCurve} shows the prices where a
     * book would be.
     */
    public static final String MECHANISM_LMSR = "LMSR";

    /**
     * The market runs in rounds: sellers post a price each,
     * unseen; the posts are shown together and stand; buyers take them.
     * {@link MarketPhase} says where a round is.
     */
    public static final String MECHANISM_POSTED_OFFER = "POSTED_OFFER";

    /** As {@link #MECHANISM_POSTED_OFFER}, with the sides swapped: buyers post, and sellers sell to them. */
    public static final String MECHANISM_POSTED_BID = "POSTED_BID";

    /** A call market's book shows nothing of others' orders until a call trades them. */
    public static final String CALL_BOOK_SEALED = "SEALED";

    /** A call market also publishes the price its book would clear at now, and the volume. */
    public static final String CALL_BOOK_INDICATIVE = "INDICATIVE";

    /**
     * A call's margin goes by time: the earlier order first, the last in part.
     * How every call market cleared before fm-server 4.31.
     */
    public static final String RATIONING_TIME = "TIME";

    /**
     * A call's margin goes to each order there in proportion to its units, in
     * whole steps of the unit tick; what whole steps leave goes a step at a
     * time to the largest remainder, then the earlier order.
     */
    public static final String RATIONING_PRO_RATA = "PRO_RATA";

    /**
     * A call's margin goes in an order drawn from a seed the call records
     * ({@link MarketCall#seed()}), then as by time: the same book and seed
     * clear to the same trades.
     */
    public static final String RATIONING_RANDOM = "RANDOM";

    /**
     * At one price in a continuous market, the earlier order fills first, the
     * last in part: how every market matched before allocation rules.
     */
    public static final String ALLOCATION_TIME = "TIME";

    /**
     * At one price in a continuous market, each resting order fills in
     * proportion to its units, in whole steps of the unit tick; what whole
     * steps leave goes a step at a time to the largest remainder, then the
     * earlier order. The incoming order's owner's own orders are left out.
     */
    public static final String ALLOCATION_PRO_RATA = "PRO_RATA";

    /**
     * At one price in a continuous market, the order with the most units left
     * fills first, the earlier on a tie, the last in part.
     */
    public static final String ALLOCATION_SIZE = "SIZE";

    /**
     * The server's defaults, settled here once: a market from a server older
     * than call auctions, or one that leaves the fields out, is continuous,
     * and a call market that does not say carries. One from a server older
     * than per-market decimals counts cents and whole units, one older
     * than the indicative price is sealed, and one older than rationing
     * (fm-server 4.31) rations by time, as every call did then.
     */
    public Market {
        mechanism = null == mechanism ? MECHANISM_CONTINUOUS : mechanism;
        callCarry = null == callCarry || callCarry;
        priceDecimals = null == priceDecimals ? Decimals.DEFAULT_PRICE_DECIMALS : priceDecimals;
        unitDecimals = null == unitDecimals ? Decimals.DEFAULT_UNIT_DECIMALS : unitDecimals;
        callBook = null == callBook ? CALL_BOOK_SEALED : callBook;
        callRationing = null == callRationing ? RATIONING_TIME : callRationing;
        allocationRule = null == allocationRule ? ALLOCATION_TIME : allocationRule;
        if (MECHANISM_LMSR.equals(mechanism)) {
            lmsrDepth = null == lmsrDepth ? 20 : lmsrDepth;
            lmsrLevels = null == lmsrLevels ? 5 : lmsrLevels;
        }
        // As fm-server reads its own: 0 is no group, and a group means nothing off LMSR.
        lmsrGroup = !MECHANISM_LMSR.equals(mechanism) || null == lmsrGroup || lmsrGroup <= 0 ? null : lmsrGroup;
    }

    /**
     * A continuous market: the shape before call auctions, kept so code
     * built against it still compiles.
     *
     * @param id            the market's id
     * @param marketplaceId the marketplace it belongs to
     * @param name          its name
     * @param description   its description
     * @param symbol        its symbol
     * @param privateMarket whether it is hidden from ordinary participants
     * @param priceMinimum  the lowest legal price
     * @param priceMaximum  the highest legal price
     * @param priceTick     the price step
     * @param unitMinimum   the smallest legal size
     * @param unitMaximum   the largest legal size
     * @param unitTick      the size step
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, MECHANISM_CONTINUOUS, null, true);
    }

    /**
     * A market at the default scales, cents and whole units: the shape before
     * per-market decimals, kept so code built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, null, null);
    }

    /**
     * A sealed market: the shape before the indicative price, kept so code
     * built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, null);
    }

    /**
     * A market rationed by time: the shape before rationing, kept so code
     * built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            what a call market shows of its book; sealed when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, null);
    }

    /**
     * A market before LMSR: the shape with rationing, kept so code built
     * against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            for a call market, sealed or indicative; sealed when null
     * @param callRationing       for a call market, who trades at the margin; time when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook, String callRationing) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, callRationing, null, null, null, null);
    }

    /**
     * A market before LMSR outcome groups: the shape with an LMSR market's
     * depth and levels, kept so code built against it still compiles. Its
     * market is in no group.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            for a call market, sealed or indicative; sealed when null
     * @param callRationing       for a call market, who trades at the margin; time when null
     * @param lmsrDepth           for an LMSR market, b in units; 20 when null
     * @param lmsrLevels          for an LMSR market, the prices shown each way; 5 when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook, String callRationing, Integer lmsrDepth, Integer lmsrLevels) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, callRationing, lmsrDepth, lmsrLevels, null, null);
    }

    /**
     * A market before allocation rules: it matches by time.
     * Kept so code built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            for a call market, sealed or indicative; sealed when null
     * @param callRationing       for a call market, who trades at the margin; time when null
     * @param lmsrDepth           for an LMSR market, b in units; 20 when null
     * @param lmsrLevels          for an LMSR market, the prices shown each way; 5 when null
     * @param lmsrGroup           for an LMSR market, its outcome group; none when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook, String callRationing, Integer lmsrDepth, Integer lmsrLevels, Integer lmsrGroup) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, callRationing, lmsrDepth, lmsrLevels, lmsrGroup, null);
    }

    /**
     * A market before hidden and iceberg orders: it takes
     * none. Kept so code built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            for a call market, sealed or indicative; sealed when null
     * @param callRationing       for a call market, who trades at the margin; time when null
     * @param lmsrDepth           for an LMSR market, b in units; 20 when null
     * @param lmsrLevels          for an LMSR market, the curve's prices shown each way; 5 when null
     * @param lmsrGroup           for an LMSR market, its outcome group; none when null
     * @param allocationRule      for a continuous market, who at one price fills first; time when null
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook, String callRationing, Integer lmsrDepth, Integer lmsrLevels, Integer lmsrGroup,
            String allocationRule) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, callRationing, lmsrDepth, lmsrLevels, lmsrGroup, allocationRule, false);
    }

    /**
     * A market before posted offers: it has no posting,
     * shopping or turn times. Kept so code built against it still compiles.
     *
     * @param id                  the market's id
     * @param marketplaceId       the marketplace it belongs to
     * @param name                its name
     * @param description         its description
     * @param symbol              its symbol
     * @param privateMarket       whether it is hidden from ordinary participants
     * @param priceMinimum        the lowest legal price
     * @param priceMaximum        the highest legal price
     * @param priceTick           the price step
     * @param unitMinimum         the smallest legal size
     * @param unitMaximum         the largest legal size
     * @param unitTick            the size step
     * @param mechanism           how it trades; continuous when null
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether what a call leaves
     *                            unfilled waits for the next one; true when null
     * @param priceDecimals       the decimal places a price carries; 2 when null
     * @param unitDecimals        the decimal places units carry; 0 when null
     * @param callBook            for a call market, sealed or indicative; sealed when null
     * @param callRationing       for a call market, who trades at the margin; time when null
     * @param lmsrDepth           for an LMSR market, b in units; 20 when null
     * @param lmsrLevels          for an LMSR market, the curve's prices shown each way; 5 when null
     * @param lmsrGroup           for an LMSR market, its outcome group; none when null
     * @param allocationRule      for a continuous market, who at one price fills first; time when null
     * @param hiddenOrders        for a continuous market, whether it takes hidden and iceberg orders
     */
    public Market(long id, long marketplaceId, String name, String description, String symbol,
            boolean privateMarket, long priceMinimum, long priceMaximum, long priceTick,
            long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, Boolean callCarry, Integer priceDecimals, Integer unitDecimals,
            String callBook, String callRationing, Integer lmsrDepth, Integer lmsrLevels, Integer lmsrGroup,
            String allocationRule, boolean hiddenOrders) {
        this(id, marketplaceId, name, description, symbol, privateMarket, priceMinimum, priceMaximum, priceTick,
                unitMinimum, unitMaximum, unitTick, mechanism, callIntervalSeconds, callCarry, priceDecimals,
                unitDecimals, callBook, callRationing, lmsrDepth, lmsrLevels, lmsrGroup, allocationRule, hiddenOrders,
                null, null, null);
    }

    /**
     * Whether this is a call auction, where a crossing order rests until a
     * call rather than trading, and a participant sees only their own resting
     * orders.
     *
     * @return true for a call market
     */
    @JsonIgnore
    public boolean isCall() {
        return MECHANISM_CALL.equals(mechanism);
    }

    /**
     * Whether this is a call market that publishes the price its book would
     * clear at now: {@link fm.role.Reading#indicative} reads it, and the
     * stream delivers each change as a {@link CallIndicative}.
     *
     * @return true for an indicative call market
     */
    @JsonIgnore
    public boolean showsIndicative() {
        return isCall() && CALL_BOOK_INDICATIVE.equals(callBook);
    }

    /**
     * Whether this market runs in rounds of posting and shopping, a posted
     * offer or a posted bid: {@link fm.role.Reading#marketPhase} reads where it
     * is, and the stream delivers each change as a {@link MarketPhase}.
     *
     * @return true for a posted offer or posted bid market
     */
    @JsonIgnore
    public boolean isPosted() {
        return MECHANISM_POSTED_OFFER.equals(mechanism) || MECHANISM_POSTED_BID.equals(mechanism);
    }

    /**
     * Whether this market trades against an LMSR house: an order fills at
     * once at the curve's prices and the rest is cancelled.
     * {@link fm.role.Reading#curve} reads where it is, and the stream
     * delivers each move as a {@link MarketCurve}.
     *
     * @return true for an LMSR market
     */
    @JsonIgnore
    public boolean isLmsr() {
        return MECHANISM_LMSR.equals(mechanism);
    }

    /**
     * The outcomes this LMSR market is priced with, as fm-server groups
     * them (fm-server 4.64): the LMSR markets of {@code markets} in its
     * marketplace with its {@link #lmsrGroup}, itself among them, by id.
     * Their prices sum to one before rounding to the tick, and a trade in
     * one moves them all. A market in no group, or alone in its group, is a
     * binary contract and its only outcome, as is any market not LMSR.
     *
     * @param markets the marketplace's markets, as {@code markets(marketplaceId)} reads them
     * @return every outcome of its group, two or more, by id; or this market alone
     */
    public List<Market> outcomes(Collection<Market> markets) {
        if (null == lmsrGroup) {
            return List.of(this);
        }
        List<Market> outcomes = markets.stream()
            .filter(m -> m.marketplaceId == marketplaceId && lmsrGroup.equals(m.lmsrGroup))
            .sorted(Comparator.comparingLong(Market::id))
            .toList();
        return outcomes.size() < 2 ? List.of(this) : outcomes;
    }

    /**
     * {@code price} moved down to the nearest price this market will accept.
     *
     * @param price the price to round
     * @return the largest legal price not greater than {@code price}, clamped
     *         into the market's bounds
     */
    public long priceRound(long price) {
        return TickGrid.round(price, priceMinimum, priceMaximum, priceTick);
    }

    /**
     * {@code units} moved down to the nearest size this market will accept.
     *
     * <p>The counterpart to {@link #priceRound}, which did not exist even
     * though the server checks units on exactly the same terms and refuses
     * with "units is not on a tic". A caller rounding a price and passing raw
     * units had half a guard.
     *
     * @param units the size to round
     * @return the largest legal size not greater than {@code units}, clamped
     *         into the market's bounds
     */
    public long unitRound(long units) {
        return TickGrid.round(units, unitMinimum, unitMaximum, unitTick);
    }

}
