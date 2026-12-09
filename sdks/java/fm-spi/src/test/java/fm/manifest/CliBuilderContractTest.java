package fm.manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * The rules a host and a robot must agree on, exercised without a parser.
 *
 * <p>This artifact carries the manifest and the builder precisely so both sides
 * derive arguments the same way. What that means concretely is here: which
 * owner may supply which parameter, and the order the arguments come out in.
 *
 * <p>Fixtures are constructed rather than parsed, because reading JSON needs a
 * databind implementation and this artifact deliberately depends on annotations
 * alone. The JSON path is covered where the parser lives — fm-robots'
 * {@code CliBuilderTest} drives these same rules through {@code ManifestLoader}
 * against real manifest text, and fm-server parses the shipped manifests in
 * {@code RobotBundleTest}. Between them the wire shape is not taken on trust.
 */
class CliBuilderContractTest {

    private static ParameterSpec _option(String name, String cli, String defaultValue) {
        return new ParameterSpec(name, cli, ParameterType.OPTION, ValueType.INTEGER,
                null, null, false, defaultValue, null, null, null, null, null, null);
    }

    private static ParameterSpec _positional(String name, boolean required) {
        return new ParameterSpec(name, name.toUpperCase(java.util.Locale.ROOT), ParameterType.POSITIONAL,
                ValueType.FLOAT, null, null, required, null, null, null, null, null, null, null);
    }

    private static ParameterSpec _pairs(String name) {
        return new ParameterSpec(name, "(SYMBOL SPREAD)...", ParameterType.POSITIONAL_PAIRS,
                null, null, null, true, null, null, null, null, null, null, null);
    }

    private static ParameterSpec _platform(String name, String cli, String source) {
        return new ParameterSpec(name, cli, ParameterType.OPTION, ValueType.STRING,
                null, null, true, null, null, source, null, null, null, null);
    }

    private static Manifest _manifest() {
        return new Manifest("fm-maker-mvo", "MVO Market Maker", "0.9.0", null, null, "jar",
                new Manifest.Parameters(
                        List.of(_positional("penalty", true), _option("interval", "-i", "2000")),
                        List.of(_pairs("symbolSpreads")),
                        List.of(_platform("credential", "-C", "session-token"))));
    }

    // --- ownership --------------------------------------------------------------

    /**
     * The reason this class is in the contract artifact. A host that decided for
     * itself who may set what would be a second implementation of the rule,
     * differing from the first only where it was wrong.
     */
    @Test
    void aParticipantCannotSupplyAManagerParameter() {
        assertThatThrownBy(() -> CliBuilder.merge(_manifest(),
                Map.of(), Map.of("interval", "1"), Map.of()))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class);
    }

    /**
     * The ordinary case, and the one this refused until fm-spi 0.0.11.
     *
     * <p>{@code symbolSpreads} is declared in the user block, which says only
     * that it <em>may</em> face a participant. Until a manager exposes it, the
     * manager sets it — that is what a freshly configured robot looks like, so
     * this is the common path rather than an edge case, and refusing it made
     * every robot with a user block impossible to launch.
     */
    @Test
    void aManagerMaySupplyAUserEligibleParameterTheyHaveNotExposed() {
        Map<String, String> merged = CliBuilder.merge(_manifest(),
                Map.of("penalty", "0.03", "symbolSpreads", "AAPL 0.5"),
                Map.of(),
                Map.of("credential", "a-token"));

        assertThat(merged)
                .as("eligibility is the robot's; disposition is the manager's (§5.1)")
                .containsEntry("symbolSpreads", "AAPL 0.5");
    }

    /** The rule itself, stated as a table, since only PLATFORM is absolute. */
    @Test
    void onlyPlatformIsAbsolute() {
        assertThat(CliBuilder.maySupply(Ownership.USER, Ownership.MANAGER))
                .as("a manager may fix what they have not exposed").isTrue();
        assertThat(CliBuilder.maySupply(Ownership.MANAGER, Ownership.USER))
                .as("a participant may never set a manager parameter").isFalse();
        assertThat(CliBuilder.maySupply(Ownership.PLATFORM, Ownership.MANAGER))
                .as("a credential is not the manager's either").isFalse();
        assertThat(CliBuilder.maySupply(Ownership.USER, Ownership.PLATFORM))
                .as("the platform supplies platform parameters and nothing else").isFalse();
        assertThat(CliBuilder.maySupply(Ownership.PLATFORM, Ownership.PLATFORM)).isTrue();
        assertThat(CliBuilder.maySupply(Ownership.USER, Ownership.USER)).isTrue();
        assertThat(CliBuilder.maySupply(Ownership.MANAGER, Ownership.MANAGER)).isTrue();
    }

    @Test
    void nobodyButThePlatformSuppliesAPlatformParameter() {
        assertThatThrownBy(() -> CliBuilder.merge(_manifest(),
                Map.of("credential", "stolen"), Map.of(), Map.of()))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class);
    }

    @Test
    void eachOwnerSuppliesItsOwnAndTheyCombine() {
        Map<String, String> merged = CliBuilder.merge(_manifest(),
                Map.of("penalty", "0.03"),
                Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token"));

        assertThat(merged)
                .containsEntry("penalty", "0.03")
                .containsEntry("symbolSpreads", "AAPL 0.5")
                .containsEntry("credential", "a-token");
    }

    /** A declared default applies when nobody supplies a value. */
    @Test
    void aDeclaredDefaultFillsIn() {
        assertThat(CliBuilder.merge(_manifest(),
                Map.of("penalty", "0.03"), Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token")))
                .containsEntry("interval", "2000");
    }

    // --- ordering ----------------------------------------------------------------

    /**
     * Options, then positionals, then repeating groups. The groups must come
     * last: a trailing {@code (SYMBOL SPREAD)...} swallows whatever follows it,
     * so a different order silently feeds a robot the wrong arguments rather
     * than failing.
     */
    @Test
    void argumentsComeOutOptionsThenPositionalsThenGroups() {
        List<String> arguments = CliBuilder.arguments(_manifest(),
                Map.of("penalty", "0.03", "interval", "5000"),
                Map.of("symbolSpreads", "AAPL 0.5 MSFT 0.25"),
                Map.of("credential", "a-token"));

        assertThat(arguments.subList(arguments.size() - 4, arguments.size()))
                .containsExactly("AAPL", "0.5", "MSFT", "0.25");
        assertThat(arguments).containsSequence("-i", "5000");
        assertThat(arguments.indexOf("0.03"))
                .as("the positional precedes the groups")
                .isLessThan(arguments.indexOf("AAPL"));
    }

    @Test
    void platformValuesAreSpeltAsTheManifestDeclares() {
        assertThat(CliBuilder.arguments(_manifest(),
                Map.of("penalty", "0.03"), Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token")))
                .containsSequence("-C", "a-token");
    }

    /** Half a pair is a typo, not an argument list. */
    @Test
    void anIncompleteGroupIsRefused() {
        assertThatThrownBy(() -> CliBuilder.arguments(_manifest(),
                Map.of("penalty", "0.03"), Map.of("symbolSpreads", "AAPL 0.5 MSFT"),
                Map.of("credential", "a-token")))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class)
                .hasMessageContaining("groups of 2");
    }

    // --- hard bounds ---------------------------------------------------------------

    /**
     * Bounds a robot declares about itself, which a manager's range must sit
     * inside. They live here rather than in a host because they are part of what
     * a robot says about itself -- the schema has carried them since
     * PLATFORM-ROBOTS.md §5.3, and fm-server was reading them through a second
     * manifest type of its own for want of them in the contract.
     */
    @Test
    void aValueOutsideTheRobotsOwnBoundsIsNotWithinThem() {
        ParameterSpec bounded = new ParameterSpec("penalty", "PENALTY", ParameterType.POSITIONAL,
                ValueType.FLOAT, null, null, true, null, null, null, null, null,
                new BigDecimal("0"), new BigDecimal("1"));

        assertThat(bounded.withinHardBounds(new BigDecimal("0.5"))).isTrue();
        assertThat(bounded.withinHardBounds(new BigDecimal("0"))).as("inclusive").isTrue();
        assertThat(bounded.withinHardBounds(new BigDecimal("1"))).as("inclusive").isTrue();
        assertThat(bounded.withinHardBounds(new BigDecimal("-0.1"))).isFalse();
        assertThat(bounded.withinHardBounds(new BigDecimal("1.1"))).isFalse();
        assertThat(bounded.withinHardBounds(null)).as("nothing is not a value in range").isFalse();
        assertThat(bounded.hardBoundsDescription()).isEqualTo("0 to 1");
    }

    /**
     * No robot declares bounds yet, so the common case is both absent, and it
     * must admit everything rather than nothing.
     */
    @Test
    void anUndeclaredBoundAdmitsEverything() {
        ParameterSpec unbounded = _positional("penalty", true);

        assertThat(unbounded.withinHardBounds(new BigDecimal("-1e9"))).isTrue();
        assertThat(unbounded.withinHardBounds(new BigDecimal("1e9"))).isTrue();
        assertThat(unbounded.hardBoundsDescription()).isEqualTo("unbounded to unbounded");
    }

    // --- choices -----------------------------------------------------------------

    /** A trader's role: buyer or seller, as fm-zi, fm-zip, fm-gd and fm-aa declare it. */
    private static Manifest _trader() {
        ParameterSpec role = new ParameterSpec("role", "--role", ParameterType.OPTION, ValueType.STRING,
                "Role", null, true, null, null, null, null, null, null, null, List.of("buyer", "seller"));
        return new Manifest("fm-zi", "ZI-C Trader", "0.9.0", null, null, "jar",
                new Manifest.Parameters(List.of(), List.of(role), List.of()));
    }

    /** The bounds' twin for text: every host refuses a role the robot does not have. */
    @Test
    void aValueThatIsNotADeclaredChoiceIsRefused_byWhoeverSuppliesIt() {
        assertThat(CliBuilder.merge(_trader(), Map.of(), Map.of("role", "seller"), Map.of()))
                .containsEntry("role", "seller");
        assertThatThrownBy(() -> CliBuilder.merge(_trader(), Map.of("role", "maker"), Map.of(), Map.of()))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class)
                .hasMessageContaining("must be one of buyer, seller, got: maker");
        assertThatThrownBy(() -> CliBuilder.merge(_trader(), Map.of(), Map.of("role", "Buyer"), Map.of()))
                .as("compared exactly, as the robot reads it")
                .isInstanceOf(CliBuilder.InvalidLaunchException.class);
    }

    @Test
    void aSpecWithoutChoicesAcceptsAnyValue_andTheOldConstructorDeclaresNone() {
        ParameterSpec free = _option("interval", "-i", "2000");

        assertThat(free.choices()).isEmpty();
        assertThat(free.accepts("anything")).isTrue();
    }

    @Test
    void aRequiredParameterWithNoValueIsRefused() {
        assertThatThrownBy(() -> CliBuilder.arguments(_manifest(),
                Map.of(), Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token")))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class)
                .hasMessageContaining("penalty");
    }

    private static Manifest _bounded() {
        ParameterSpec penalty = new ParameterSpec("penalty", "PENALTY", ParameterType.POSITIONAL,
                ValueType.FLOAT, null, null, true, null, null, null, null, null,
                new BigDecimal("0"), new BigDecimal("1"));
        return new Manifest("fm-maker-mvo", "MVO Market Maker", "0.9.0", null, null, "jar",
                new Manifest.Parameters(List.of(penalty), List.of(_pairs("symbolSpreads")),
                        List.of(_platform("credential", "-C", "session-token"))));
    }

    /**
     * Launching refuses a value outside the robot's own bounds, in every host
     * that builds its command line here -- not only in the one that thought to
     * check, which let a container launched directly take what fm-server refused.
     */
    @Test
    void aValueOutsideTheRobotsOwnBoundsIsRefusedAtLaunch() {
        assertThatThrownBy(() -> CliBuilder.arguments(_bounded(),
                Map.of("penalty", "1.5"), Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token")))
                .isInstanceOf(CliBuilder.InvalidLaunchException.class)
                .hasMessageContaining("'penalty' must be within 0 to 1, got: 1.5");
    }

    @Test
    void aValueWithinTheRobotsOwnBoundsIsLaunched() {
        assertThat(CliBuilder.arguments(_bounded(),
                Map.of("penalty", "0.25"), Map.of("symbolSpreads", "AAPL 0.5"),
                Map.of("credential", "a-token")))
                .contains("0.25");
    }

    /**
     * A float the robot could not compare with its bounds is refused as a
     * launch error, as any value of the wrong type is -- not thrown out of the
     * bounds check as a NumberFormatException, which a host answers with 500.
     */
    @Test
    void aFloatThatIsNoDecimalIsRefusedAsTheWrongType() {
        for (String notADecimal : List.of("NaN", "Infinity", "0.5d", "0x1p-1")) {
            assertThatThrownBy(() -> CliBuilder.arguments(_bounded(),
                    Map.of("penalty", notADecimal), Map.of("symbolSpreads", "AAPL 0.5"),
                    Map.of("credential", "a-token")))
                    .as(notADecimal)
                    .isInstanceOf(CliBuilder.InvalidLaunchException.class)
                    .hasMessageContaining("'penalty' expects float");
        }
    }
}
