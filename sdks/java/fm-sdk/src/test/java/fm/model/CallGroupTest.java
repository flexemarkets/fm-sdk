package fm.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The constructors kept from before Clear all (0.27) build a call in no group
 * and a marketplace whose call markets keep their own schedules: null, not 0,
 * which would put every call made that way in one group.
 */
class CallGroupTest {

    @Test
    void aCallBuiltTheOlderWayIsInNoGroup() {
        var withRationing = new MarketCall(1, 2, 3, 4, Instant.EPOCH, MarketCall.TRIGGER_MANUAL, 550L, 4, 7, 4, 3, 2,
                true, Market.RATIONING_RANDOM, 9L);
        var before = new MarketCall(1, 2, 3, 4, Instant.EPOCH, MarketCall.TRIGGER_MANUAL, 550L, 4, 7, 4, 3, 2, true);

        assertThat(withRationing.callGroup()).isNull();
        assertThat(withRationing.seed()).isEqualTo(9L);
        assertThat(before.callGroup()).isNull();
    }

    @Test
    void aMarketplaceBuiltTheOlderWaySharesNoSchedule() {
        assertThat(new Marketplace(1, "M", "", List.of(), 3).callIntervalSeconds()).isNull();
        assertThat(new Marketplace(1, "M", "", List.of(), 3).cashDecimals()).isEqualTo(3);
        assertThat(new Marketplace(1, "M", "", List.of()).callIntervalSeconds()).isNull();
    }
}
