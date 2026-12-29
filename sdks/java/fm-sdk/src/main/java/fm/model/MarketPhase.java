package fm.model;

import fm.internal.Timestamps;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Where a {@link Market#isPosted posted} market is in its round.
 * While {@link #POSTING}, one side posts a price each, unseen; while {@link #SHOPPING}, the posts are shown and stand, and the
 * other side takes them.
 *
 * <p>The server publishes it at each change. Two values can arrive out of
 * order, so keep the one with the highest {@code seq} for the session. The
 * stream's says how many shop in turn and whose place it is, never who: read
 * your own place with {@link fm.role.Reading#marketPhase} once shopping begins,
 * and it is your turn when {@code turn} reaches it.
 *
 * @param marketplaceId   the marketplace
 * @param marketId        the market
 * @param sessionId       the session's original, which a pause and resume share
 * @param round           1 for the session's first
 * @param phase           {@link #POSTING} or {@link #SHOPPING}
 * @param running         whether the session is open, so the times count down
 * @param remainingMs     what is left of the phase; null when it has no time set
 * @param turn            the place of whoever shops now; null when all shop at
 *                        once, or no turn is left
 * @param turns           how many shop in turn; 0 when all shop at once
 * @param turnRemainingMs what is left of the turn; null when there is none
 * @param yourTurn        the reader's own place; null on the stream, and for
 *                        someone not in the order
 * @param seq             rises with each change
 * @param at              when this was so
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MarketPhase(
    long marketplaceId,
    long marketId,
    long sessionId,
    int round,
    String phase,
    boolean running,
    Long remainingMs,
    Integer turn,
    int turns,
    Long turnRemainingMs,
    Integer yourTurn,
    long seq,
    Instant at) {

    /** One side posts prices, unseen by the others. */
    public static final String POSTING = "POSTING";

    /** The posts are shown and stand; the other side takes them. */
    public static final String SHOPPING = "SHOPPING";

    /**
     * Built from the wire, where {@code at} is a string in one of two
     * shapes. See {@link Timestamps}.
     */
    @JsonCreator
    static MarketPhase fromWire(
            @JsonProperty("marketplaceId") long marketplaceId,
            @JsonProperty("marketId") long marketId,
            @JsonProperty("sessionId") long sessionId,
            @JsonProperty("round") int round,
            @JsonProperty("phase") String phase,
            @JsonProperty("running") boolean running,
            @JsonProperty("remainingMs") Long remainingMs,
            @JsonProperty("turn") Integer turn,
            @JsonProperty("turns") int turns,
            @JsonProperty("turnRemainingMs") Long turnRemainingMs,
            @JsonProperty("yourTurn") Integer yourTurn,
            @JsonProperty("seq") long seq,
            @JsonProperty("at") String at) {
        return new MarketPhase(marketplaceId, marketId, sessionId, round, phase, running, remainingMs, turn, turns,
                turnRemainingMs, yourTurn, seq, Timestamps.parse(at));
    }
}
