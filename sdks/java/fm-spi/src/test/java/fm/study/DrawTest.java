package fm.study;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DrawTest {
    private static final Draw.Ball LOW = new Draw.Ball("0", "$0.00", 1);
    private static final Draw.Ball HIGH = new Draw.Ball("25", "$0.25", 3);

    @Test
    void anUrnHoldsItsBalls() {
        var draw = new Draw("dividend", "the dividend for period 3", List.of(LOW, HIGH), "25");

        assertThat(draw.has("0")).isTrue();
        assertThat(draw.has("50")).isFalse();
        assertThat(draw.has(null)).isFalse();
    }

    @Test
    void anUrnThatCannotBeDrawnFrom_isRefused() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", "it", List.of(), "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", "it", null, "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", "it", List.of(LOW, LOW), "0"))
                .withMessageContaining("twice");
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", "it", List.of(LOW), "25"))
                .withMessageContaining("not in its urn");
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("a.b", "it", List.of(LOW), "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw(null, "it", List.of(LOW), "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", " ", List.of(LOW), "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw("dividend", null, List.of(LOW), "0"));
    }

    @Test
    void aBallMeansSomethingAndIsInTheUrn() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw.Ball(" ", "$0", 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw.Ball(null, "$0", 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw.Ball("0", "", 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw.Ball("0", null, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Draw.Ball("0", "$0", 0));
    }

    @Test
    void aDrawMade_isReadBackForItsPurposeAndRotation() {
        assertThat(Draws.madeKey("dividend", 3)).isEqualTo("fm.draw.dividend.3");
        var parameters = Map.of(Draws.madeKey("dividend", 3), " 25 ", Draws.madeKey("dividend", 4), "");

        assertThat(Draws.made(parameters, "dividend", 3)).contains("25");
        assertThat(Draws.made(parameters, "dividend", 4)).isEmpty();
        assertThat(Draws.made(parameters, "ends", 3)).isEmpty();
        assertThat(Draws.made(null, "dividend", 3)).isEmpty();
    }

    @Test
    void aCarryTellsEachParticipantTheirOwn() {
        var carry = new Carry("csv", null, null, Carry.Next.PERIOD, "Period 3 paid $0.25 a unit");

        assertThat(carry.lines()).isEmpty();
        var told = carry.withLines(Map.of(7L, "You held 3 units: $0.75")).withEvent("again");
        assertThat(told.lines()).containsEntry(7L, "You held 3 units: $0.75");
        assertThat(told.event()).isEqualTo("again");
        assertThat(told.holdings()).isEqualTo("csv");
        assertThat(new Carry("csv", null, null, null, null, null).lines()).isEmpty();
    }
}
