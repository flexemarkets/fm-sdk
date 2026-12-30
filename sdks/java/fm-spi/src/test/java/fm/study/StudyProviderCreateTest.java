package fm.study;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import fm.manifest.ParameterSpec;
import fm.study.RobotSpec.Mode;

/**
 * Contract 0.7: what a host's Create page shows before a run exists -- what a
 * run makes, which section each answer fills, and the line to read first.
 */
class StudyProviderCreateTest {

    private static final String HOLDINGS = "# holdings -- begin\nemail,name\n# holdings -- end\n";

    /** Two marketplaces, a rotation per period answered, one robot of its own and one offered. */
    private static class Periods implements StudyProvider {
        @Override public String id() { return "periods"; }
        @Override public String name() { return "Periods"; }
        @Override public String description() { return ""; }
        @Override public List<ParameterSpec> parameters() { return List.of(); }

        @Override public List<RobotSpec> robots(Map<String, String> parameters) {
            return List.of(
                new RobotSpec("good", "fm-venture-entrepreneur", "a", Mode.OWN, Map.of(), null),
                new RobotSpec("mvo", "fm-taker-mvo", "b", Mode.OFFERED, null, null));
        }

        @Override public StudyPlan setup(Map<String, String> parameters, List<Participant> participants) {
            throw new UnsupportedOperationException("a host calls the four-argument setup");
        }

        @Override public StudyPlan setup(Map<String, String> parameters, List<Participant> participants,
                Participant manager, Map<String, Participant> robots) {
            int periods = Integer.parseInt(parameters.getOrDefault("periods", "3"));
            if (periods < 1) {
                throw new IllegalArgumentException("periods must be at least 1");
            }
            List<MarketplaceSpec> marketplaces = List.of(
                new MarketplaceSpec("a", "A", "", List.of(MarketSpec.of("WDG", "Widget")), Map.of()),
                new MarketplaceSpec("b", "B", "", List.of(MarketSpec.of("GDG", "Gadget")), Map.of()));
            List<Rotation> rotations = new java.util.ArrayList<>();
            for (int i = 1; i <= periods; i++) {
                rotations.add(new Rotation(i, "Period " + i, i % 2 == 1 ? "a" : "b", HOLDINGS, null));
            }
            return new StudyPlan(marketplaces, rotations, null);
        }
    }

    @Test
    void aStudyThatSaysNothingIsShapedAsItsPlanForStandIns() {
        assertThat(new Periods().shape(Map.of("periods", "15"))).isEqualTo(new StudyShape(2, 15, false, 2));
    }

    @Test
    void theShapeFollowsTheAnswers() {
        assertThat(new Periods().shape(Map.of()).sessions()).isEqualTo(3);
        assertThat(new Periods().shape(Map.of("periods", "7")).sessions()).isEqualTo(7);
    }

    @Test
    void anAnswerTheStudyRefusesIsRefusedHereAsInItsPlan() {
        assertThatThrownBy(() -> new Periods().shape(Map.of("periods", "0")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("periods must be at least 1");
    }

    @Test
    void aStudyWhoseEndIsDrawnSaysHowManyAtMost() {
        StudyProvider drawn = new Periods() {
            @Override public StudyShape shape(Map<String, String> parameters) {
                return new StudyShape(1, 15, true, 0);
            }
        };
        assertThat(drawn.shape(Map.of()).atMost()).isTrue();
    }

    @Test
    void aShapeMakesAMarketplaceAndCountsNothingBelowZero() {
        assertThatThrownBy(() -> new StudyShape(0, 1, false, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StudyShape(1, -1, false, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StudyShape(1, 1, false, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aStudyThatSaysNothingFillsNoSectionAndHasNoCaveat() {
        assertThat(new Periods().fills()).isEmpty();
        assertThat(new Periods().caveat()).isNull();
    }

    @Test
    void aStudySaysWhichSectionEachAnswerFillsAndTheLineToReadFirst() {
        StudyProvider said = new Periods() {
            @Override public Map<String, StudySection> fills() {
                return Map.of("periodSeconds", StudySection.SESSION, "cash", StudySection.ASSETS);
            }

            @Override public String caveat() {
                return "The pool is yours, so you cannot take part as well.";
            }
        };
        assertThat(said.fills()).containsEntry("periodSeconds", StudySection.SESSION)
            .containsEntry("cash", StudySection.ASSETS);
        assertThat(said.caveat()).startsWith("The pool is yours");
    }

    @Test
    void theContractIsAtLeastSeven() {
        assertThat(new Periods().studySpiVersion()).isEqualTo(StudyProvider.STUDY_SPI_VERSION)
            .satisfies(version -> assertThat(minor(version)).isGreaterThanOrEqualTo(minor("0.7")));
    }

    /** The contract's minor, as a number: 0.10 is after 0.9. */
    private static int minor(String version) {
        return Integer.parseInt(version.split("\\.")[1]);
    }
}
