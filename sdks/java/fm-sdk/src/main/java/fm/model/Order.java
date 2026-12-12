package fm.model;

import fm.Orders;
import fm.internal.Timestamps;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
/**
 * One order, and its place among the orders it came from.
 *
 * <p>The exchange has no separate trade: a trade is a pair of orders
 * referring to each other, and a cancel is an order that consumes a resting
 * one. So most questions about an order are questions about its
 * relationships, which is why {@link Orders} takes the surrounding
 * orders rather than just this one.
 *
 * @param createdDate       when the order arrived
 * @param lastModifiedDate  when it last changed
 * @param id                the order's id
 * @param original          the order this one descends from; its own id for
 *                          a submission
 * @param supplier          the order that supplied it; its own id for a
 *                          submission
 * @param consumer          the order that consumed it: null if none has,
 *                          zero if it was split -- see
 *                          {@link Orders#isConsumed}
 * @param type              LIMIT or CANCEL, or null if the server named one
 *                          this version does not know
 * @param side              which way round it goes, or null for a cancel
 * @param units             how many units
 * @param price             the price, an integer at the market's
 *                          {@link Market#priceDecimals}
 * @param mine              whether it is the caller's own, as the server judged it for
 *                          this connection; read from the wire, never sent
 * @param ownerId           who submitted it
 * @param marketplaceId     the marketplace it was submitted to
 * @param sessionId         the session it belongs to
 * @param symbol            the market's symbol
 * @param marketId          the market's id
 * @param ownerTarget       the named counterparty, resolved server-side
 * @param clientDescription how the submitting client identified itself
 * @param ownerTargetId     the counterparty of a private order, by owner id:
 *                          what a session's order history carries in place of
 *                          {@code ownerTarget}, which only the book and trade
 *                          reads resolve to a name; null for an untargeted
 *                          order, and wherever the server does not send it
 * @param originalSessionId the session the order was first placed in, when it was
 *                          carried into a later one; null when the response did
 *                          not say
 * @param submissionId      the id the submitting client named the order with, as
 *                          fm-server keeps it: what ties an order arriving on the
 *                          stream to the one a client sent over the socket; null
 *                          for an order sent without one
 * @param timeInForce       how long what did not trade at once may rest: null for
 *                          good till cancelled, else IOC or FOK (fm-server 4.30);
 *                          IOC on a CANCEL marks the one the exchange wrote for an
 *                          IOC order's rest
 * @param filledUnits       the units a limit order traded on arrival, on the
 *                          answer to its sender only; null wherever the server
 *                          did not say -- every other order, a resend's answer,
 *                          and any server before 4.30
 * @param averagePrice      their average price, in the market's price units; null
 *                          when none traded and wherever the server did not say
 * @param cancelledUnits    for an IOC order, the units the exchange cancelled; null
 *                          otherwise
 * @param displayUnits      for a hidden or iceberg limit order (fm-server#1111),
 *                          the units the book shows of it at a time: 0 for a
 *                          hidden order, which shows nothing. Null for an order
 *                          that shows every unit, and wherever the server does
 *                          not say -- it says only on the caller's own orders,
 *                          or to a manager
 * @param hiddenUnits       of this order's units, how many the book does not
 *                          show; on a trade's leg of a hidden or iceberg order,
 *                          how many of its units traded came from its hidden
 *                          part (0 for one that took the book). Null as
 *                          {@code displayUnits} is, and on every ordinary leg,
 *                          whatever it traded with
 */

@JsonIgnoreProperties(ignoreUnknown = true)
public record Order(
    Instant createdDate,
    Instant lastModifiedDate,
    long id,
    long original,
    long supplier,
    Long consumer,
    OrderType type,
    OrderSide side,
    long units,
    long price,
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    Boolean mine,
    Long ownerId,
    long marketplaceId,
    long sessionId,
    String symbol,
    long marketId,
    String ownerTarget,
    String clientDescription,
    Long ownerTargetId,
    Long originalSessionId,
    String submissionId,
    TimeInForce timeInForce,
    Long filledUnits,
    Double averagePrice,
    Long cancelledUnits,
    Long displayUnits,
    Long hiddenUnits) {


    /**
     * Built from the wire, where a timestamp is a string in one of two shapes.
     * See {@link Timestamps}; a @JsonCreator rather than a @JsonDeserialize so
     * the record does not depend on one Jackson major.
     */
    @JsonCreator
    static Order fromWire(
            @JsonProperty("createdDate") String createdDate,
            @JsonProperty("lastModifiedDate") String lastModifiedDate,
            @JsonProperty("id") Long id,
            @JsonProperty("original") long original,
            @JsonProperty("supplier") long supplier,
            @JsonProperty("consumer") Long consumer,
            @JsonProperty("type") OrderType type,
            @JsonProperty("side") OrderSide side,
            @JsonProperty("units") long units,
            @JsonProperty("price") long price,
            @JsonProperty("mine") Boolean mine,
            @JsonProperty("ownerId") Long ownerId,
            @JsonProperty("marketplaceId") long marketplaceId,
            @JsonProperty("sessionId") long sessionId,
            @JsonProperty("symbol") String symbol,
            @JsonProperty("marketId") long marketId,
            @JsonProperty("ownerTarget") String ownerTarget,
            @JsonProperty("clientDescription") String clientDescription,
            @JsonProperty("ownerTargetId") Long ownerTargetId,
            @JsonProperty("originalSessionId") Long originalSessionId,
            @JsonProperty("submissionId") String submissionId,
            @JsonProperty("timeInForce") String timeInForce,
            @JsonProperty("filledUnits") Long filledUnits,
            @JsonProperty("averagePrice") Double averagePrice,
            @JsonProperty("cancelledUnits") Long cancelledUnits,
            @JsonProperty("displayUnits") Long displayUnits,
            @JsonProperty("hiddenUnits") Long hiddenUnits) {
        // Every other field has a default, so an answer naming no order read as
        // order 0, which a robot then kept as resting or cancelled.
        if (id == null) {
            throw new IllegalArgumentException("an order with no id");
        }
        return new Order(Timestamps.parse(createdDate), Timestamps.parse(lastModifiedDate), id, original, supplier, consumer, type, side, units, price, mine, ownerId, marketplaceId, sessionId, symbol, marketId, ownerTarget, clientDescription, ownerTargetId, originalSessionId, submissionId,
                         TimeInForce.of(timeInForce), filledUnits, averagePrice, cancelledUnits, displayUnits,
                         hiddenUnits);
    }

    /**
     * An order that shows every unit, as every caller that builds one by hand
     * did before hidden and iceberg orders (fm-server#1111).
     *
     * @param createdDate       when it was submitted
     * @param lastModifiedDate  when it last changed
     * @param id                the order's id
     * @param original          the order it was split from, or its own id
     * @param supplier          the order whose units it took
     * @param consumer          the order that consumed it, 0 for a split, null while it stands
     * @param type              LIMIT or CANCEL
     * @param side              BUY or SELL
     * @param units             how many units
     * @param price             the price
     * @param mine              whether it is the caller's own
     * @param ownerId           who submitted it
     * @param marketplaceId     the marketplace it was submitted to
     * @param sessionId         the session it belongs to
     * @param symbol            the market's symbol
     * @param marketId          the market's id
     * @param ownerTarget       the named counterparty
     * @param clientDescription how the submitting client identified itself
     * @param ownerTargetId     the counterparty of a private order, by owner id
     * @param originalSessionId the session it was first placed in, or null
     * @param submissionId      the id the submitting client named it with, or null
     * @param timeInForce       how long what did not trade at once may rest, or null
     * @param filledUnits       the units it traded on arrival, or null
     * @param averagePrice      their average price, or null
     * @param cancelledUnits    for an IOC order, the units cancelled, or null
     */
    public Order(Instant createdDate, Instant lastModifiedDate, long id, long original, long supplier, Long consumer,
                 OrderType type, OrderSide side, long units, long price, Boolean mine, Long ownerId,
                 long marketplaceId, long sessionId, String symbol, long marketId, String ownerTarget,
                 String clientDescription, Long ownerTargetId, Long originalSessionId, String submissionId,
                 TimeInForce timeInForce, Long filledUnits, Double averagePrice, Long cancelledUnits) {
        this(createdDate, lastModifiedDate, id, original, supplier, consumer, type, side, units, price, mine, ownerId,
             marketplaceId, sessionId, symbol, marketId, ownerTarget, clientDescription, ownerTargetId,
             originalSessionId, submissionId, timeInForce, filledUnits, averagePrice, cancelledUnits, null, null);
    }

    /**
     * An order with no time-in-force and nothing said of what it filled, as
     * every caller that builds one by hand did before fm-server 4.30.
     *
     * @param createdDate       when it was submitted
     * @param lastModifiedDate  when it last changed
     * @param id                the order's id
     * @param original          the order it was split from, or its own id
     * @param supplier          the order whose units it took
     * @param consumer          the order that consumed it, 0 for a split, null while it stands
     * @param type              LIMIT or CANCEL
     * @param side              BUY or SELL
     * @param units             how many units
     * @param price             the price
     * @param mine              whether it is the caller's own
     * @param ownerId           who submitted it
     * @param marketplaceId     the marketplace it was submitted to
     * @param sessionId         the session it belongs to
     * @param symbol            the market's symbol
     * @param marketId          the market's id
     * @param ownerTarget       the named counterparty
     * @param clientDescription how the submitting client identified itself
     * @param ownerTargetId     the counterparty of a private order, by owner id
     * @param originalSessionId the session it was first placed in, or null
     * @param submissionId      the id the submitting client named it with, or null
     */
    public Order(Instant createdDate, Instant lastModifiedDate, long id, long original, long supplier, Long consumer,
                 OrderType type, OrderSide side, long units, long price, Boolean mine, Long ownerId,
                 long marketplaceId, long sessionId, String symbol, long marketId, String ownerTarget,
                 String clientDescription, Long ownerTargetId, Long originalSessionId, String submissionId) {
        this(createdDate, lastModifiedDate, id, original, supplier, consumer, type, side, units, price, mine, ownerId,
             marketplaceId, sessionId, symbol, marketId, ownerTarget, clientDescription, ownerTargetId,
             originalSessionId, submissionId, null, null, null, null);
    }

    /**
     * An order sent without a submission id, as every caller that builds one
     * by hand did before that was parsed.
     *
     * @param createdDate       when it was submitted
     * @param lastModifiedDate  when it last changed
     * @param id                the order's id
     * @param original          the order it was split from, or its own id
     * @param supplier          the order whose units it took
     * @param consumer          the order that consumed it, 0 for a split, null while it stands
     * @param type              LIMIT or CANCEL
     * @param side              BUY or SELL
     * @param units             how many units
     * @param price             the price
     * @param mine              whether it is the caller's own
     * @param ownerId           who submitted it
     * @param marketplaceId     the marketplace it was submitted to
     * @param sessionId         the session it belongs to
     * @param symbol            the market's symbol
     * @param marketId          the market's id
     * @param ownerTarget       the named counterparty
     * @param clientDescription how the submitting client identified itself
     * @param ownerTargetId     the counterparty of a private order, by owner id
     * @param originalSessionId the session it was first placed in, or null
     */
    public Order(Instant createdDate, Instant lastModifiedDate, long id, long original, long supplier, Long consumer,
                 OrderType type, OrderSide side, long units, long price, Boolean mine, Long ownerId,
                 long marketplaceId, long sessionId, String symbol, long marketId, String ownerTarget,
                 String clientDescription, Long ownerTargetId, Long originalSessionId) {
        this(createdDate, lastModifiedDate, id, original, supplier, consumer, type, side, units, price, mine, ownerId,
             marketplaceId, sessionId, symbol, marketId, ownerTarget, clientDescription, ownerTargetId,
             originalSessionId, null);
    }

    /**
     * An order not known to have been carried from an earlier session, as
     * every caller that builds one by hand did before that was parsed.
     *
     * @param createdDate       when it was submitted
     * @param lastModifiedDate  when it last changed
     * @param id                the order's id
     * @param original          the order it was split from, or its own id
     * @param supplier          the order whose units it took
     * @param consumer          the order that consumed it, 0 for a split, null while it stands
     * @param type              LIMIT or CANCEL
     * @param side              BUY or SELL
     * @param units             how many units
     * @param price             the price
     * @param mine              whether it is the caller's own
     * @param ownerId           who submitted it
     * @param marketplaceId     the marketplace it was submitted to
     * @param sessionId         the session it belongs to
     * @param symbol            the market's symbol
     * @param marketId          the market's id
     * @param ownerTarget       the named counterparty
     * @param clientDescription how the submitting client identified itself
     * @param ownerTargetId     the counterparty of a private order, by owner id
     */
    public Order(Instant createdDate, Instant lastModifiedDate, long id, long original, long supplier, Long consumer,
                 OrderType type, OrderSide side, long units, long price, Boolean mine, Long ownerId,
                 long marketplaceId, long sessionId, String symbol, long marketId, String ownerTarget,
                 String clientDescription, Long ownerTargetId) {
        this(createdDate, lastModifiedDate, id, original, supplier, consumer, type, side, units, price, mine, ownerId,
             marketplaceId, sessionId, symbol, marketId, ownerTarget, clientDescription, ownerTargetId, null, null);
    }

}
