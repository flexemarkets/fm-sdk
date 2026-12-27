package fm;

import fm.model.Allotment;
import fm.model.Assets;
import fm.model.Holding;
import fm.model.Security;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * What {@link Assets} puts on the wire, in both directions.
 *
 * <p>The server reads a participant's opening positions from {@code grants} and
 * writes them there too. The Java component is called {@code securities} so it
 * reads the same as {@code Holding.securities}, and the two are bridged by a
 * Jackson annotation — which makes the binding easy to get half right.
 *
 * <p>It <em>was</em> half right: {@code @JsonAlias("grants")} binds only when
 * parsing. Nothing in the SDK serialized this type, so nothing noticed. The
 * moment something does — posting an allocation — the request would carry
 * {@code securities}, the server would find no {@code grants}, and it would
 * create the allocation with the cash and no positions at all. A 200, and an
 * experiment whose participants hold nothing.
 *
 * <p>Hence a test of the encoding itself rather than of a call that uses it: the
 * property is about this type, holds whoever serializes it, and is worth
 * knowing independently of any one endpoint.
 */
class AssetsWireFormatTest {

    private final JsonMapper _mapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static Assets _assets() {
        return new Assets(null, "alice", 10_000,
                List.of(new Security(10L, 50L, 50L, 0L, true, true)));
    }

    @Test
    void positionsAreWrittenAsGrants() {
        var json = _mapper.writeValueAsString(_assets());

        assertThat(json)
                .as("the server reads opening positions from 'grants'")
                .contains("\"grants\"")
                .doesNotContain("\"securities\"");
    }

    @Test
    void positionsAreReadFromGrants() {
        var parsed = _mapper.readValue(
                "{\"cash\":10000,\"grants\":[{\"marketId\":10,\"units\":50}]}", Assets.class);

        assertThat(parsed.cash()).isEqualTo(10_000L);
        assertThat(parsed.securities()).singleElement()
                .satisfies(s -> assertThat(s.marketId()).isEqualTo(10L));
    }

    /**
     * The alias is kept alongside the property so a response using the Java
     * spelling still parses. Dropping it in favour of {@code @JsonProperty}
     * alone would be a silent narrowing of what the SDK accepts.
     */
    @Test
    void positionsSpelledSecuritiesStillParse() {
        var parsed = _mapper.readValue(
                "{\"cash\":10000,\"securities\":[{\"marketId\":10,\"units\":50}]}", Assets.class);

        assertThat(parsed.securities()).singleElement()
                .satisfies(s -> assertThat(s.units()).isEqualTo(50L));
    }

    /**
     * A short allowance arrives under either name, depending on which response
     * produced the holding: fm-server's Asset emits "initialShortUnits" for a
     * live session, the allotments path emits "shortUnits".
     *
     * <p>Before 0.0.10 the field did not exist and the record ignores unknown
     * properties, so both spellings were dropped in silence -- a participant
     * permitted to short 50 read as one permitted to short nothing.
     */
    @Test
    void aShortAllowanceIsReadUnderEitherName() {
        var viaShortUnits = _mapper.readValue(
                "{\"marketId\":10,\"units\":5,\"shortUnits\":50}", Security.class);
        var viaInitial = _mapper.readValue(
                "{\"marketId\":10,\"units\":5,\"initialShortUnits\":50}", Security.class);

        assertThat(viaShortUnits.shortUnits()).isEqualTo(50L);
        assertThat(viaInitial.shortUnits()).isEqualTo(50L);
    }

    /**
     * A manager's RIGHTS adjustment moves the allowance; fm-server sends the
     * grant's and the move apart, and the floor is their sum. Reading the
     * grant's alone left a robot on the old floor. A position that already
     * says shortUnits -- the allotments path, or one written back -- holds
     * the floor as it stands, so writing a live position out and reading it
     * back does not add the move twice.
     */
    @Test
    void aLiveFloorIncludesWhatAdjustmentsMoved() {
        var live = _mapper.readValue(
                "{\"marketId\":10,\"units\":5,\"initialShortUnits\":50,\"adjustedShortUnits\":-20}",
                Security.class);
        var readBack = _mapper.readValue(_mapper.writeValueAsString(live), Security.class);
        var notSaid = _mapper.readValue("{\"marketId\":10,\"initialShortUnits\":50}", Security.class);

        assertThat(live.shortUnits()).isEqualTo(30L);
        assertThat(live.adjustedShortUnits()).isEqualTo(-20L);
        assertThat(readBack).isEqualTo(live);
        assertThat(notSaid.adjustedShortUnits()).isNull();
    }

    /** Absent means none, not null -- callers do arithmetic on this. */
    @Test
    void anAbsentShortAllowanceIsZero() {
        var parsed = _mapper.readValue("{\"marketId\":10,\"units\":5}", Security.class);

        assertThat(parsed.shortUnits()).isZero();
    }

    /** Requests carry "shortUnits", which is the name /allocations reads. */
    @Test
    void aShortAllowanceIsWrittenAsShortUnits() {
        var json = _mapper.writeValueAsString(new Security(10L, 5L, 55L, 50L, true, true));

        assertThat(json).contains("\"shortUnits\":50");
    }

    /** Same shape one level up: responses spell the nested capital either way. */
    @Test
    void allotmentAcceptsCapitalOrAssets() {
        var viaCapital = _mapper.readValue(
                "{\"ownerId\":8,\"capital\":{\"cash\":10000}}", Allotment.class);
        var viaAssets = _mapper.readValue(
                "{\"ownerId\":8,\"assets\":{\"cash\":10000}}", Allotment.class);

        assertThat(viaCapital.assets().cash()).isEqualTo(10_000L);
        assertThat(viaAssets.assets().cash()).isEqualTo(10_000L);
    }

    /** fm-server#1129: a credit line goes as creditLimit; none is left off, so an older server meets nothing new. */
    @Test
    void aCreditLineIsWrittenOnlyWhenThereIsOne() {
        assertThat(_mapper.writeValueAsString(_assets())).doesNotContain("creditLimit");
        var lent = new Assets(null, "alice", 10_000, List.of(), 500L);
        assertThat(_mapper.writeValueAsString(lent)).contains("\"creditLimit\":500");
        assertThat(_mapper.readValue("{\"cash\":1,\"creditLimit\":500}", Assets.class).creditLimit()).isEqualTo(500L);
    }

    /** The line as it stands is the allotment's and the changes to it; a holding that says nothing has none. */
    @Test
    void aHoldingsCreditLineIsTheSumOfItsTwoParts() {
        var parsed = _mapper.readValue("{\"marketplaceId\":1,\"sessionId\":1,\"allocationId\":1,\"ownerId\":8,\"availableCash\":0,\"cash\":-300,\"initialCreditLimit\":1000,\"adjustedCreditLimit\":-200}", fm.model.Holding.class);
        assertThat(parsed.creditLine()).isEqualTo(800L);
        assertThat(_mapper.readValue("{\"marketplaceId\":1,\"sessionId\":1,\"allocationId\":1,\"ownerId\":8,\"availableCash\":0,\"cash\":1}", fm.model.Holding.class).creditLine()).isZero();
    }
}
