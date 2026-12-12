package fm.study;

/**
 * One market a study's marketplace trades, in the platform's own terms:
 * prices and units in their smallest unit (cents, units), with the bounds
 * and ticks the platform enforces, and how the market trades.
 *
 * @param symbol        the ticker; a study's view names it in expressions
 * @param name          a display name
 * @param privateMarket whether participants see only their own orders
 * @param priceMinimum  the lowest price the market accepts, in cents
 * @param priceMaximum  the highest price the market accepts, in cents
 * @param priceTick     the step prices move in, in cents
 * @param unitMinimum   the smallest order, in units
 * @param unitMaximum   the largest order, in units
 * @param unitTick      the step order sizes move in, in units
 * @param mechanism     {@link #CONTINUOUS}, an order trading the moment it
 *                      crosses; {@link #CALL}, a call auction: orders
 *                      collect, and a call clears them all at one price
 *                      (contract 0.4); or {@link #LMSR}, every order trading
 *                      with the host's house at prices from Hanson's
 *                      logarithmic market scoring rule (contract 0.8)
 * @param callIntervalSeconds for a call market, the seconds between calls
 *                      while a session is open, or null for calls only when
 *                      a manager clears
 * @param callCarry     for a call market, whether what a call leaves
 *                      unfilled waits for the next one, rather than being
 *                      cancelled
 * @param lmsrDepth     for an LMSR market, b in units: how many move the
 *                      price from one half to about 0.73; null for the
 *                      host's default
 * @param lmsrLevels    for an LMSR market, how many of the house's prices
 *                      its book shows each way; null for the host's default
 * @param lmsrGroup     for an LMSR market, the outcome group it is one of
 *                      (contract 0.9): the study's LMSR markets with the same
 *                      number above 0 are n mutually exclusive outcomes
 *                      priced on one curve; null for none
 */
public record MarketSpec(
        String symbol,
        String name,
        boolean privateMarket,
        long priceMinimum,
        long priceMaximum,
        long priceTick,
        long unitMinimum,
        long unitMaximum,
        long unitTick,
        String mechanism,
        Integer callIntervalSeconds,
        boolean callCarry,
        Integer lmsrDepth,
        Integer lmsrLevels,
        Integer lmsrGroup) {

    /** The market trades continuously: an order trades when it crosses. */
    public static final String CONTINUOUS = "CONTINUOUS";

    /** The market is a call auction: orders collect, and a call clears them together. */
    public static final String CALL = "CALL";

    /**
     * The market trades with a house: every order trades at once with the
     * host's market maker, at prices from its LMSR cost curve, or not at all.
     */
    public static final String LMSR = "LMSR";

    /**
     * A market as contract 0.4 to 0.7 described it, with no LMSR curve: kept
     * so a study built against fm-spi 0.0.18 to 0.0.20 still loads and runs.
     *
     * @param symbol              the ticker
     * @param name                a display name
     * @param privateMarket       whether participants see only their own orders
     * @param priceMinimum        the lowest price, in cents
     * @param priceMaximum        the highest price, in cents
     * @param priceTick           the price step, in cents
     * @param unitMinimum         the smallest order, in units
     * @param unitMaximum         the largest order, in units
     * @param unitTick            the size step, in units
     * @param mechanism           CONTINUOUS or CALL
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether unfilled orders wait
     */
    public MarketSpec(String symbol, String name, boolean privateMarket, long priceMinimum, long priceMaximum,
            long priceTick, long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, boolean callCarry) {
        this(symbol, name, privateMarket, priceMinimum, priceMaximum, priceTick, unitMinimum, unitMaximum, unitTick,
                mechanism, callIntervalSeconds, callCarry, null, null);
    }

    /**
     * A market as contract 0.8 described it, with no outcome group: kept so a
     * study built against fm-spi 0.0.21 still loads and runs.
     *
     * @param symbol              the ticker
     * @param name                a display name
     * @param privateMarket       whether participants see only their own orders
     * @param priceMinimum        the lowest price, in cents
     * @param priceMaximum        the highest price, in cents
     * @param priceTick           the price step, in cents
     * @param unitMinimum         the smallest order, in units
     * @param unitMaximum         the largest order, in units
     * @param unitTick            the size step, in units
     * @param mechanism           CONTINUOUS, CALL or LMSR
     * @param callIntervalSeconds for a call market, the seconds between calls
     * @param callCarry           for a call market, whether unfilled orders wait
     * @param lmsrDepth           for an LMSR market, b in units, or null for the host's default
     * @param lmsrLevels          for an LMSR market, the prices shown each way, or null for the host's default
     */
    public MarketSpec(String symbol, String name, boolean privateMarket, long priceMinimum, long priceMaximum,
            long priceTick, long unitMinimum, long unitMaximum, long unitTick, String mechanism,
            Integer callIntervalSeconds, boolean callCarry, Integer lmsrDepth, Integer lmsrLevels) {
        this(symbol, name, privateMarket, priceMinimum, priceMaximum, priceTick, unitMinimum, unitMaximum, unitTick,
                mechanism, callIntervalSeconds, callCarry, lmsrDepth, lmsrLevels, null);
    }

    /** A market that does not say how it trades is continuous. */
    public MarketSpec {
        mechanism = null == mechanism ? CONTINUOUS : mechanism;
    }

    /**
     * A continuous market: the shape before contract 0.4, kept so a study
     * built against an earlier fm-spi still loads and runs on this host.
     *
     * @param symbol        the ticker
     * @param name          a display name
     * @param privateMarket whether participants see only their own orders
     * @param priceMinimum  the lowest price, in cents
     * @param priceMaximum  the highest price, in cents
     * @param priceTick     the price step, in cents
     * @param unitMinimum   the smallest order, in units
     * @param unitMaximum   the largest order, in units
     * @param unitTick      the size step, in units
     */
    public MarketSpec(String symbol, String name, boolean privateMarket, long priceMinimum, long priceMaximum,
            long priceTick, long unitMinimum, long unitMaximum, long unitTick) {
        this(symbol, name, privateMarket, priceMinimum, priceMaximum, priceTick, unitMinimum, unitMaximum, unitTick,
                CONTINUOUS, null, true);
    }

    /**
     * A public market with the platform's usual bounds: 0.00-100.00 by a
     * cent, 1-1000 units.
     *
     * @param symbol the ticker
     * @param name   a display name
     * @return the market, public, with those bounds
     */
    public static MarketSpec of(String symbol, String name) {
        return new MarketSpec(symbol, name, false, 0, 10_000, 1, 1, 1_000, 1);
    }

    /**
     * The same market, private: a participant sees only their own orders.
     *
     * @return a copy with {@code privateMarket} set, and continuous, since a
     *         call market cannot be private
     */
    public MarketSpec asPrivate() {
        return new MarketSpec(symbol, name, true, priceMinimum, priceMaximum, priceTick, unitMinimum, unitMaximum,
                unitTick);
    }

    /**
     * The same market as a call auction (contract 0.4): orders collect,
     * crossed or not, and a call clears them all at one price -- every
     * {@code intervalSeconds} while a session is open, as a frequent batch
     * auction does, or when a manager clears.
     *
     * <p>A call market cannot be private; the host refuses the combination
     * when it sets the study up.
     *
     * @param intervalSeconds the seconds between calls, or null for calls only
     *                        when a manager clears
     * @param carry           whether what a call leaves unfilled waits for the
     *                        next one, rather than being cancelled
     * @return a copy that is a call market
     */
    public MarketSpec asCall(Integer intervalSeconds, boolean carry) {
        return new MarketSpec(symbol, name, privateMarket, priceMinimum, priceMaximum, priceTick, unitMinimum,
                unitMaximum, unitTick, CALL, intervalSeconds, carry);
    }

    /**
     * The same market traded with a house (contract 0.8): the host makes a
     * market maker of its own, allots it enough to trade the whole curve,
     * and every order trades with it at once, a unit at a time at the
     * curve's price, or is cancelled. Every market opens at one half, so it
     * suits a contract paying one if an event happens: its price reads as
     * the event's chance.
     *
     * <p>An LMSR market is public, trades whole units at a unit tick of 1,
     * and its prices run from above 0 to below one contract's payment with
     * one half between; the host refuses anything else when it sets the
     * study up. The house is one of the study's robots at close
     * ({@link Close#HOUSE}).
     *
     * @param depth  b, in units: how many move the price from one half to
     *               about 0.73; null for the host's default (20)
     * @param levels how many of the house's prices the book shows each way;
     *               null for the host's default (5)
     * @return a copy that is an LMSR market
     */
    public MarketSpec asLmsr(Integer depth, Integer levels) {
        return asLmsr(depth, levels, null);
    }

    /**
     * The same market traded with a house, as one outcome of a group
     * (contract 0.9): the study's LMSR markets with the same {@code group}
     * are n mutually exclusive outcomes of one event, priced together on one
     * curve (fm-server 4.64, docs/LMSR-NATIVE.md "n outcomes"). They open at
     * 1/n rather than one half, and their prices sum to one, so a study can
     * ask which of three or more things happens.
     *
     * <p>The outcomes of a group share one depth, and each one's range must
     * include 1/n; the host refuses anything else when it sets the study up.
     * A market alone in its group is a binary contract, as
     * {@link #asLmsr(Integer, Integer)} makes.
     *
     * @param depth  b, in units, the same for every outcome of the group;
     *               null for the host's default (20)
     * @param levels how many of the house's prices the book shows each way;
     *               null for the host's default (5)
     * @param group  the outcome group, a number above 0; null for none
     * @return a copy that is an LMSR market, in {@code group}
     */
    public MarketSpec asLmsr(Integer depth, Integer levels, Integer group) {
        return new MarketSpec(symbol, name, false, priceMinimum, priceMaximum, priceTick, unitMinimum, unitMaximum,
                unitTick, LMSR, null, true, depth, levels, group);
    }
}
