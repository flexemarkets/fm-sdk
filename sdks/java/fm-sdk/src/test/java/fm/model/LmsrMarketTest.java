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
}
