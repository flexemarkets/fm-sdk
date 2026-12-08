package fm;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * clearAll is a default, so an implementation written against 0.26 -- one
 * with no clearAll of its own, as fm-robots' fakes are -- still compiles.
 * Asked to clear all, it refuses, rather than clear nothing and answer as
 * though it had.
 */
class ClearAllDefaultTest {

    @Test
    void anImplementationWithoutItRefuses() {
        var fm = new FakeFlexemarkets(List.of(), null, null);

        assertThatThrownBy(() -> fm.clearAll(1))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("cannot clear all");
    }
}
