package fm.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * May quote (fm-server#1108) is the default: a position built without naming
 * it -- by every caller written before the right existed -- may quote, and
 * only an explicit false makes its holder a taker.
 */
class SecurityCanQuoteTest {

    @Test
    void aPositionBuiltWithoutIt_mayQuote() {
        assertThat(new Security(10L, 5L, 5L, 0L, true, true).canQuote()).isTrue();
        assertThat(new Security(10L, 5L, 5L, 0L, true, true, 5L, 0L, 0L).canQuote()).isTrue();
        assertThat(new Security(10L, 5L, 5L, 0L, true, true, 5L, 0L, 0L, null).canQuote()).isTrue();
    }

    @Test
    void anExplicitFalse_isATaker() {
        assertThat(new Security(10L, 5L, 5L, 0L, true, true, 5L, 0L, 0L, false).canQuote()).isFalse();
    }
}
