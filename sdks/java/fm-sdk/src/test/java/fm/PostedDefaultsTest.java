package fm;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import fm.model.MarketPhase;

/**
 * An implementation of the roles written before posted markets still
 * compiles, and says so when asked for one rather than answering wrongly.
 */
class PostedDefaultsTest {

    private final Flexemarkets older = new FakeFlexemarkets(List.of(), null, null);

    @Test
    void anOlderImplementationRefusesEachCall() {
        assertThatThrownBy(() -> older.marketPhase(1, 15))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("posted markets");
        assertThatThrownBy(() -> older.movePhase(1, 15, MarketPhase.SHOPPING))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("posted market");
        assertThatThrownBy(() -> older.passTurn(1, 15))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("pass a turn");
    }
}
