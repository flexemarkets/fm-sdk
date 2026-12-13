package fm.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * An LMSR market built by the constructors, and its defaults. The wire
 * fixtures cover the JSON path; these are the paths no payload reaches.
 */
class LmsrMarketTest {

    @Test
    void aMarketBuiltBeforeLmsrIsNotOneAndHasNoCurveSettings() {
        var rationed = new Market(1, 2, "A", "", "A", false, 0, 100, 1, 1, 100, 1, Market.MECHANISM_CALL, 5, true, 2, 0,
                Market.CALL_BOOK_SEALED, Market.RATIONING_TIME);

        assertThat(rationed.isLmsr()).isFalse();
        assertThat(rationed.lmsrDepth()).isNull();
        assertThat(rationed.lmsrLevels()).isNull();
    }

    @Test
    void anLmsrMarketThatDoesNotSayTakesTheServersDefaults() {
        var lmsr = new Market(1, 2, "Rain", "", "RAIN", false, 1, 99, 1, 1, 1000, 1, Market.MECHANISM_LMSR, null, null, 2, 0,
                null, null, null, null);

        assertThat(lmsr.isLmsr()).isTrue();
        assertThat(lmsr.isCall()).isFalse();
        assertThat(lmsr.lmsrDepth()).isEqualTo(20);
        assertThat(lmsr.lmsrLevels()).isEqualTo(5);
    }

    @Test
    void aCurveWithNoPricesOneWayHasAnEmptyList() {
        var top = new MarketCurve(7, 12, 30, 92, 20, 99, null, java.util.List.of(new MarketCurve.Rung(98, 1)), 4, null);

        assertThat(top.asks()).isEmpty();
        assertThat(top.bids()).containsExactly(new MarketCurve.Rung(98, 1));
    }

    private static Market lmsr(long id, long marketplaceId, Integer group) {
        return new Market(id, marketplaceId, "M" + id, "", "M" + id, false, 1, 99, 1, 1, 1000, 1,
                Market.MECHANISM_LMSR, null, null, 2, 0, null, null, null, null, group);
    }

    @Test
    void aMarketBuiltBeforeOutcomeGroupsIsInNone() {
        var binary = new Market(1, 2, "Rain", "", "RAIN", false, 1, 99, 1, 1, 1000, 1, Market.MECHANISM_LMSR, null, null,
                2, 0, null, null, 30, 7);

        assertThat(binary.lmsrGroup()).isNull();
        assertThat(binary.lmsrDepth()).isEqualTo(30);
        assertThat(binary.outcomes(java.util.List.of(binary))).containsExactly(binary);
    }

    @Test
    void groupZeroAndAGroupOffLmsrAreNoGroup() {
        var call = new Market(1, 2, "A", "", "A", false, 0, 100, 1, 1, 100, 1, Market.MECHANISM_CALL, 5, true, 2, 0,
                null, null, null, null, 3);

        assertThat(lmsr(1, 2, 0).lmsrGroup()).as("the server's 0 is none").isNull();
        assertThat(call.lmsrGroup()).as("a group means nothing off LMSR").isNull();
        assertThat(lmsr(1, 2, 3).lmsrGroup()).isEqualTo(3);
    }

    @Test
    void theOutcomesAreTheGroupsLmsrMarketsOfItsMarketplaceById() {
        var yes = lmsr(12, 2, 1);
        var no = lmsr(11, 2, 1);
        var maybe = lmsr(13, 2, 1);
        var otherGroup = lmsr(14, 2, 2);
        var binary = lmsr(15, 2, null);
        var elsewhere = lmsr(16, 3, 1);
        var markets = java.util.List.of(yes, otherGroup, maybe, binary, no, elsewhere);

        assertThat(yes.outcomes(markets)).containsExactly(no, yes, maybe);
        assertThat(maybe.outcomes(markets)).containsExactly(no, yes, maybe);
    }

    @Test
    void aMarketAloneInItsGroupOrInNoneIsItsOnlyOutcome() {
        var alone = lmsr(14, 2, 2);
        var binary = lmsr(15, 2, null);
        var markets = java.util.List.of(alone, binary, lmsr(16, 3, 2));

        assertThat(alone.outcomes(markets)).as("a group of one is binary").containsExactly(alone);
        assertThat(binary.outcomes(markets)).containsExactly(binary);
        assertThat(alone.outcomes(java.util.List.of(binary))).as("never none, read before its marketplace's")
            .containsExactly(alone);
    }
}
