package fm.model;

import fm.internal.Timestamps;
import java.time.Instant;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Where an {@link Market#MECHANISM_LMSR LMSR} market is on its curve: the
 * prices shown where a book would be. They are computed from the house's
 * position, never resting orders, so an order at an ask buys there now.
 *
 * <p>The server publishes it after each batch of orders that moved the
 * market. Two values can arrive out of order, so keep the one with the
 * highest {@code seq} for the session: read it on subscribe, then apply only
 * values with a higher {@code seq}.
 *
 * @param marketplaceId the marketplace
 * @param marketId      the market
 * @param sessionId     the session it is the curve of
 * @param q             the house's net units sold; 0 is where every market
 *                      opens, at one half
 * @param depth         b, in units: how many move the price from one half to about 0.73
 * @param price         the curve's price at q, the probability it says, on the market's tick
 * @param asks          the prices a participant buys at, nearest first, units
 *                      merged at equal prices
 * @param bids          the prices a participant sells at, nearest first
 * @param seq           rises with each move; 0 for a value read before any was published
 * @param at            when it was worked out
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MarketCurve(
    long marketplaceId,
    long marketId,
    long sessionId,
    long q,
    int depth,
    long price,
    List<Rung> asks,
    List<Rung> bids,
    long seq,
    Instant at) {

    /** Absent lists read as empty: a curve at the end of its range has nothing more that way. */
    public MarketCurve {
        asks = null == asks ? List.of() : List.copyOf(asks);
        bids = null == bids ? List.of() : List.copyOf(bids);
    }

    /**
     * One price on the curve and the units there.
     *
     * @param price the price, in the market's price steps
     * @param units the units the house trades at that price
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Rung(long price, long units) { }

    /**
     * Built from the wire, where {@code at} is a string in one of two
     * shapes. See {@link Timestamps}; a @JsonCreator rather than a
     * @JsonDeserialize so the record does not depend on one Jackson major.
     */
    @JsonCreator
    static MarketCurve fromWire(
            @JsonProperty("marketplaceId") long marketplaceId,
            @JsonProperty("marketId") long marketId,
            @JsonProperty("sessionId") long sessionId,
            @JsonProperty("q") long q,
            @JsonProperty("depth") int depth,
            @JsonProperty("price") long price,
            @JsonProperty("asks") List<Rung> asks,
            @JsonProperty("bids") List<Rung> bids,
            @JsonProperty("seq") long seq,
            @JsonProperty("at") String at) {
        return new MarketCurve(marketplaceId, marketId, sessionId, q, depth, price, asks, bids, seq,
                Timestamps.parse(at));
    }
}
