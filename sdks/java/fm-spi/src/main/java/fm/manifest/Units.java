package fm.manifest;

import java.util.Set;

/**
 * The units a host reads in a parameter's {@link ParameterSpec#unit}, and
 * checks a value against. Any other unit -- {@code ms}, {@code %},
 * {@code orders/s} -- is a suffix for the form and nothing more.
 *
 * <p>A robot reads a price as decimal text at the market's decimals
 * ({@code 4.25}) and submits it in the market's price steps, so a value typed
 * on the wrong scale -- {@code 400} for four dollars -- is refused on every
 * order it makes, and nothing tells the manager who typed it (fm-server
 * PLATFORM-ROBOTS.md §13). Declared, a host refuses it when it is saved and
 * when the robot is launched, whoever hosts the robot.
 */
public final class Units {

    /**
     * A price level, as decimal text at the market's decimals: a value, a
     * floor, a quote. A host refuses one the robot's markets cannot take. For
     * a list or groups -- {@code 9.00,8.00}, SIDE SYMBOL PRICE -- each price
     * in it.
     */
    public static final String PRICE = "price";

    /**
     * A distance in price, as decimal text at the market's decimals: a
     * spread, an edge, a threshold. A host refuses one that is negative or
     * wider than the robot's markets' price range.
     */
    public static final String PRICE_WIDTH = "price-width";

    /** One of the marketplace's market symbols. */
    public static final String SYMBOL = "symbol";

    /** Market symbols, comma-separated; none means every market. */
    public static final String SYMBOLS = "symbols";

    /**
     * {@link #PRICE} as robots released before fm-robots 0.30 spelt it,
     * which a host may still be running.
     */
    public static final String LEGACY_PRICE = "dollars";

    private static final Set<String> PRICE_LEVELS = Set.of(PRICE, LEGACY_PRICE);

    private Units() {
    }

    /**
     * Whether a parameter's values are price levels.
     *
     * @param spec the parameter
     * @return whether its unit is {@link #PRICE}, or its earlier spelling
     */
    public static boolean isPrice(ParameterSpec spec) {
        return null != spec.unit() && PRICE_LEVELS.contains(spec.unit());
    }

    /**
     * Whether a parameter's values are distances in price.
     *
     * @param spec the parameter
     * @return whether its unit is {@link #PRICE_WIDTH}
     */
    public static boolean isPriceWidth(ParameterSpec spec) {
        return PRICE_WIDTH.equals(spec.unit());
    }
}
