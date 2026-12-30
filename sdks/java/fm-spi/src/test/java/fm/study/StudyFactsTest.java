package fm.study;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import fm.manifest.ParameterSpec;
import fm.study.StudyFacts.LateJoiners;
import fm.study.StudyFacts.Owner;

/**
 * A study's facts (contract 0.6): who owns the settings it writes, and how a
 * run of it is shown and joined. A study that says nothing answers
 * {@link StudyFacts#NONE}, which leaves every setting the manager's -- the
 * behaviour of every study before 0.6 -- so none has to change to keep working.
 */
class StudyFactsTest {

    /** A study that says nothing beyond its plan. */
    private static final class Quiet implements StudyProvider {
        @Override public String id() { return "quiet"; }
        @Override public String name() { return "Quiet"; }
        @Override public String description() { return ""; }
        @Override public List<ParameterSpec> parameters() { return List.of(); }
        @Override public StudyPlan setup(Map<String, String> parameters, List<Participant> participants) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void aStudyThatSaysNothingLeavesEverySettingTheManagers() {
        StudyFacts facts = new Quiet().facts(Map.of());

        assertThat(facts).isSameAs(StudyFacts.NONE);
        assertThat(facts.owned()).isEmpty();
        assertThat(facts.owner(StudyFacts.config("fm.marketplace.session.duration"))).isNull();
        assertThat(facts.marketsFixed()).isFalse();
        assertThat(facts.robotsOpen()).isTrue();
        assertThat(facts.hidesTotal()).isFalse();
        assertThat(facts.lateJoiners()).isEqualTo(LateJoiners.NEXT_ROTATION);
        assertThat(facts.managerHolds()).isFalse();
        assertThat(facts.showsRank()).isTrue();
    }

    @Test
    void settingsAreNamedByWhatTheyAre_andOwnedAsTheStudySays() {
        Map<String, Owner> owned = new HashMap<>();
        owned.put(StudyFacts.market("STK", "priceTick"), Owner.LOCKED);
        owned.put(StudyFacts.config("fm.marketplace.session.duration"), Owner.STUDY);
        owned.put(StudyFacts.robot("local:fm-maker", "interval"), Owner.LOCKED);
        StudyFacts facts = new StudyFacts(owned, true, false, true, LateJoiners.NONE, true, false);
        owned.clear();

        assertThat(facts.owned()).as("its own copy").hasSize(3);
        assertThat(facts.owner("market:STK:priceTick")).isEqualTo(Owner.LOCKED);
        assertThat(facts.owner("config:fm.marketplace.session.duration")).isEqualTo(Owner.STUDY);
        assertThat(facts.owner("robot:local:fm-maker:interval")).isEqualTo(Owner.LOCKED);
        assertThat(facts.owner("market:STK:name")).isNull();
    }

    @Test
    void aKeyThatNamesNoSettingIsRefusedWhenTheFactsAreMade() {
        assertThatThrownBy(() -> new StudyFacts(Map.of("fm.marketplace.session.duration", Owner.STUDY),
                false, true, false, LateJoiners.NONE, false, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("names no setting");
        assertThatThrownBy(() -> new StudyFacts(Map.of(), false, true, false, null, false, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("join late");
    }

    @Test
    void theContractIsAtLeastSixAndAProviderSaysSo() {
        assertThat(StudyProvider.STUDY_SPI_VERSION).satisfies(version -> assertThat(minor(version)).isGreaterThanOrEqualTo(minor("0.6")));
        assertThat(new Quiet().studySpiVersion()).isEqualTo(StudyProvider.STUDY_SPI_VERSION);
    }

    @Test
    void builtFromWhatTheStudyWrites_configurationLockedUnlessSaidOtherwise_marketsTheStudys_robotsLocked() {
        MarketplaceSpec marketplace = new MarketplaceSpec("main", "Main", null, List.of(MarketSpec.of("STK", "Stock")),
                Map.of("fm.view", "{}", "fm.marketplace.session.duration", "300"));
        RobotSpec robot = new RobotSpec("good", "local:fm-venture", "main", RobotSpec.Mode.OWN,
                Map.of("failureRate", "10"), java.util.Set.of());

        StudyFacts facts = StudyFacts.builder()
                .study("fm.marketplace.session.duration")
                .marketplaces(List.of(marketplace))
                .robots(List.of(robot))
                .robotsOpen(false).lateJoiners(LateJoiners.NONE).hidesTotal().managerHolds().showsRank(false)
                .build();

        assertThat(facts.owner(StudyFacts.config("fm.view"))).isEqualTo(Owner.LOCKED);
        assertThat(facts.owner(StudyFacts.config("fm.marketplace.session.duration")))
                .as("named as the study's, whichever was given first").isEqualTo(Owner.STUDY);
        assertThat(facts.owner(StudyFacts.market("STK", "*"))).isEqualTo(Owner.STUDY);
        assertThat(facts.owner(StudyFacts.robot("local:fm-venture", "failureRate"))).isEqualTo(Owner.LOCKED);
        assertThat(facts.marketsFixed()).isTrue();
        assertThat(facts).extracting(StudyFacts::robotsOpen, StudyFacts::hidesTotal, StudyFacts::lateJoiners,
                StudyFacts::managerHolds, StudyFacts::showsRank).containsExactly(false, true, LateJoiners.NONE, true, false);
    }

    @Test
    void aBuilderGivenNothingBuildsWhatNoneSays() {
        assertThat(StudyFacts.builder().build()).isEqualTo(StudyFacts.NONE);
    }

    /** The contract's minor, as a number: 0.10 is after 0.9. */
    private static int minor(String version) {
        return Integer.parseInt(version.split("\\.")[1]);
    }
}
