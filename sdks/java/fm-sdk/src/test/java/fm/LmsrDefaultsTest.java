package fm;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import fm.model.TickGrid;

/**
 * An implementation of the roles written before LMSR markets still compiles,
 * and says so when asked for one rather than answering wrongly.
 */
class LmsrDefaultsTest {

    private final Flexemarkets older = new FakeFlexemarkets(List.of(), null, null);

    @Test
    void anOlderImplementationRefusesToReadACurve() {
        assertThatThrownBy(() -> older.curve(1, 12))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("LMSR curves");
    }

    @Test
    void anOlderImplementationRefusesToMakeAnLmsrMarket() {
        assertThatThrownBy(() -> older.createLmsrMarket(1, "RAIN", "Rain", new TickGrid(1, 99, 1), 1000, 20, 5))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("LMSR markets");
    }

    @Test
    void anOlderImplementationRefusesAnOutcomeGroup() {
        assertThatThrownBy(() -> older.createLmsrMarket(1, "RAIN", "Rain", new TickGrid(1, 99, 1), 1000, 20, 5, 1))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("outcome groups");
    }

    @Test
    void anOlderImplementationAskedForNoGroupMakesTheMarketAsBefore() {
        assertThatThrownBy(() -> older.createLmsrMarket(1, "RAIN", "Rain", new TickGrid(1, 99, 1), 1000, 20, 5, 0))
            .as("the seven-argument call, which this implementation does not override either")
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("LMSR markets");
    }
}
