package fm.manifest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * A price and a width in price were both declared {@code "unit": "price"}:
 * fm-maker's quotes and fm-flow's spread alike. A host that checked a price
 * against its market's range would refuse every spread narrower than the
 * market's lowest price, so the two are told apart.
 */
class UnitsTest {

    private static ParameterSpec unit(String unit) {
        return new ParameterSpec("p", "--p", ParameterType.OPTION, ValueType.FLOAT, "P", "", false, null,
                unit, null, null, null, null, null, List.of());
    }

    @Test
    void aPriceIsAPriceLevelAndSoIsItsEarlierSpelling() {
        assertThat(Units.isPrice(unit("price"))).isTrue();
        assertThat(Units.isPrice(unit("dollars"))).isTrue();
        assertThat(Units.isPriceWidth(unit("price"))).isFalse();
    }

    @Test
    void aWidthInPriceIsNotAPriceLevel() {
        assertThat(Units.isPriceWidth(unit("price-width"))).isTrue();
        assertThat(Units.isPrice(unit("price-width"))).isFalse();
    }

    @Test
    void anyOtherUnitIsASuffixAndNothingMore() {
        for (String suffix : new String[] {"ms", "%", "units", "orders/s", null}) {
            assertThat(Units.isPrice(unit(suffix))).as(suffix).isFalse();
            assertThat(Units.isPriceWidth(unit(suffix))).as(suffix).isFalse();
        }
    }
}
