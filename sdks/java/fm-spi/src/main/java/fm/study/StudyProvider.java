package fm.study;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import fm.manifest.ParameterSpec;

/**
 * A study the platform can set up for a manager: what it asks, and what it
 * produces when asked.
 *
 * <p>The contract between a study's own logic -- the group assignment, the
 * rotations, the induced values, the marketplaces it needs -- and a host
 * that runs that logic on a manager's behalf, from a form rather than a
 * command line. The study keeps the arithmetic; the host keeps the
 * accounts, the marketplaces and the sessions. Found through
 * {@code ServiceLoader}, so an implementation must have a no-argument
 * constructor and be registered under {@code META-INF/services}.
 *
 * <p>A study's command line and the host produce the same plan from the
 * same parameters, because both call {@link #setup}. That is the point:
 * one implementation of the study, however it is driven.
 *
 * <p>A multi-period study whose next allotment comes from the last close --
 * a dividend drawn and paid, shorts carried -- also overrides {@link #carry},
 * and its {@link #settle} reads what the periods carried. Contract 0.1.
 *
 * <p>A host calls {@link #carry(Map, Rotation, Close, String)} and
 * {@link #settle(Map, Rotation, Close, String)}, which hand over the
 * session's orders beside its holdings; by default they answer as the
 * holdings-only forms do, so a study that pays from holdings overrides those
 * and is unchanged. A carry may also end the run before the plan's last
 * period ({@link Carry.Next}), and a host says who is setting the run up
 * ({@link #setup(Map, List, Participant)}). Contract 0.2.
 *
 * <p>A study may need robots ({@link #robots}): its own traders, which the
 * host gives people of their own and launches for each session, or robots
 * it offers participants with parameters it fixes. A study with robots of
 * its own plans with their people ({@link #setup(Map, List, Participant, Map)}),
 * and is told at close which holdings and orders are theirs
 * ({@link Close#robots}). Contract 0.3.
 *
 * <p>A study's markets may be call auctions ({@link MarketSpec#asCall}):
 * orders collect, and a call clears them all at one price, on a schedule or
 * when a manager clears -- a frequent batch auction beside, or instead of, a
 * continuous one. Contract 0.4.
 *
 * <p>A host may create a run's marketplaces before anyone takes part
 * ({@link #marketplaces}), and plan its people once the manager has added
 * them, as they add anyone to a marketplace. Contract 0.5.
 *
 * <p>A study says what a host's pages need beyond its plan ({@link #facts}):
 * which settings it owns, whether its markets are fixed, whether the number
 * of periods is hidden, who may join late, whether the manager holds, and
 * whether results rank. A study that says nothing answers
 * {@link StudyFacts#NONE}. In the same contract a settlement may explain each
 * payoff ({@link Payoff#lines}) and reveal what was hidden
 * ({@link Settlement#reveal}); a carry may tell the room what its period did
 * ({@link Carry#event}); a study draws from the run's seed ({@link Draws}), so
 * a draw is made once and kept; and a study may ask the manager to confirm
 * values when a rotation settles ({@link #atSettle}). Contract 0.6.
 *
 * <p>A study says what a host's Create page shows before a run exists: what
 * a run makes ({@link #shape}), which section each answer fills
 * ({@link #fills}), and one line a manager should read before creating it
 * ({@link #caveat}). Contract 0.7.
 *
 * <p>A study's markets may trade with a house ({@link MarketSpec#asLmsr}):
 * the host's market maker takes every order at prices from an LMSR curve,
 * and is among the study's robots at close ({@link Close#HOUSE}).
 * Contract 0.8.
 *
 * <p>A study's LMSR markets may be the outcomes of one event
 * ({@link MarketSpec#asLmsr(Integer, Integer, Integer)}): those with the same
 * group are priced together, their prices summing to one. Contract 0.9.
 *
 * <p>A study that draws something as a period closes can say what is in the
 * urn ({@link #draw}), so that an instructor may make the draw in the room.
 * Contract 0.10.
 */
public interface StudyProvider {
    /**
     * The contract's major.minor. A host rejects a provider whose major differs
     * from its own, or whose minor is newer.
     */
    String STUDY_SPI_VERSION = "0.10";

    /**
     * The study's id, as its page and its command line name it.
     *
     * @return the id, {@code smith62} and the like
     */
    String id();

    /**
     * A short name, for a list.
     *
     * @return the name a manager sees beside the others
     */
    String name();

    /**
     * A sentence or two, for the setup page.
     *
     * @return what the study is, in the manager's terms
     */
    String description();

    /**
     * What the manager is asked, with defaults; the host renders a form
     * from these.
     *
     * @return the parameters, in the order the form should show them
     */
    List<ParameterSpec> parameters();

    /**
     * Plan a run of the study for these participants.
     *
     * @param parameters   the manager's answers by parameter name, as text;
     *                     a missing name means the default
     * @param participants the people taking part, in the order the manager
     *                     gave them
     * @return the marketplaces to create and the rotations to run in them
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    StudyPlan setup(Map<String, String> parameters, List<Participant> participants);

    /**
     * Plan a run of the study for these participants, knowing who is setting
     * it up.
     *
     * <p>What a host calls, from contract 0.2. A study whose plan gives the
     * manager a part, such as the one counterparty of a private market,
     * overrides this one; every other study leaves it, and plans as
     * {@link #setup(Map, List)} does. The manager is not a participant: a
     * study pays them nothing.
     *
     * @param parameters   the manager's answers by parameter name, as text;
     *                     a missing name means the default
     * @param participants the people taking part, in the order the manager
     *                     gave them
     * @param manager      the person setting the run up
     * @return the marketplaces to create and the rotations to run in them
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    default StudyPlan setup(Map<String, String> parameters, List<Participant> participants, Participant manager) {
        return setup(parameters, participants);
    }

    /**
     * The robots a run needs, before it is planned: the host makes a person
     * for each of the study's own ({@link RobotSpec.Mode#OWN}) and hands
     * them to {@link #setup(Map, List, Participant, Map)}, which allots them.
     *
     * <p>From contract 0.3. A study without robots leaves the default.
     *
     * @param parameters the manager's answers by parameter name, as text;
     *                   a missing name means the default
     * @return the robots, each with a key of its own
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    default List<RobotSpec> robots(Map<String, String> parameters) {
        return List.of();
    }

    /**
     * Plan a run of the study with its own robots' people.
     *
     * <p>What a host calls, from contract 0.3. A study whose robots trade
     * from an allotment, because they hold what they sell, overrides this one and writes their rows into the rotations'
     * holdings as it writes anyone's; every other study leaves it, and plans
     * as {@link #setup(Map, List, Participant)} does. A robot is neither a
     * participant nor paid.
     *
     * @param parameters   the manager's answers by parameter name, as text;
     *                     a missing name means the default
     * @param participants the people taking part, in the order the manager
     *                     gave them
     * @param manager      the person setting the run up
     * @param robots       a person for each of {@link #robots} whose mode is
     *                     {@link RobotSpec.Mode#OWN}, by its key
     * @return the marketplaces to create and the rotations to run in them
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    default StudyPlan setup(Map<String, String> parameters, List<Participant> participants, Participant manager,
            Map<String, Participant> robots) {
        return setup(parameters, participants, manager);
    }

    /**
     * The marketplaces a run needs, before anyone takes part.
     *
     * <p>What a host calls from contract 0.5 to create a run's marketplaces
     * at setup, and plan its people later with
     * {@link #setup(Map, List, Participant, Map)}, once the manager has added
     * them the way they add anyone to a marketplace. The answer must be the
     * marketplaces that call returns, by key, whoever takes part: the host
     * creates these and stages that plan's rotations into them.
     *
     * <p>A study whose marketplaces come from its parameters alone -- every
     * study so far -- overrides this with the builder its plan uses. The
     * default plans for stand-ins, one participant and a manager and a person
     * for each of its own robots, and keeps the marketplaces; that is right
     * only for a study whose marketplaces do not depend on who takes part.
     *
     * @param parameters the manager's answers by parameter name, as text;
     *                   a missing name means the default
     * @return the marketplaces to create, each with the key the plan's
     *         rotations name
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    default List<MarketplaceSpec> marketplaces(Map<String, String> parameters) {
        return _standInPlan(parameters, robots(parameters)).marketplaces();
    }

    /** A plan for stand-ins: one participant, a manager, and a person for each of the study's own robots. */
    private StudyPlan _standInPlan(Map<String, String> parameters, List<RobotSpec> robotSpecs) {
        Map<String, Participant> robots = new LinkedHashMap<>();
        long id = -3;
        for (RobotSpec robot : robotSpecs) {
            if (robot.mode() == RobotSpec.Mode.OWN) {
                robots.put(robot.key(), new Participant(id--, robot.key() + "@stand-in.invalid", robot.key(), ""));
            }
        }
        Participant participant = new Participant(-1, "participant@stand-in.invalid", "Stand-in", "");
        Participant manager = new Participant(-2, "manager@stand-in.invalid", "Stand-in", "");
        return setup(parameters, List.of(participant), manager, robots);
    }

    /**
     * Settle one rotation: what each participant is paid, from what they
     * held when its session closed and the private state the rotation was
     * staged with.
     *
     * <p>The back half of a study's {@code start}: the platform stages the
     * payoffs as the next allotment -- cash only, positions zeroed, trading
     * locked -- and opens a settlement session for participants to see
     * them. A study with nothing to settle leaves the default, which says
     * so.
     *
     * @param parameters the answers the run was set up with
     * @param rotation   the rotation that just ran, with the state it was
     *                   staged with -- the study's own file, to read back
     * @param holdings   every participant's holding at close
     * @return each participant's payoff, and the report to show them
     * @throws UnsupportedOperationException when the study has no settlement
     * @throws IllegalArgumentException      for a holding the study cannot
     *                                       settle, with the reason
     */
    default Settlement settle(Map<String, String> parameters, Rotation rotation, List<ParticipantHolding> holdings) {
        throw new UnsupportedOperationException(id() + " has no settlement of its own");
    }

    /**
     * Settle one rotation, knowing what the periods before it carried.
     *
     * <p>What a host calls. A study whose payout depends on the path -- the
     * dividends each period paid on what was held through it -- overrides
     * this one; every other study leaves it, and it settles as
     * {@link #settle(Map, Rotation, List)} does.
     *
     * @param parameters the answers the run was set up with
     * @param rotation   the rotation that just ran
     * @param holdings   every participant's holding at close
     * @param carried    what the last {@link #carry} in this rotation's
     *                   marketplace kept, or null when none ran
     * @return each participant's payoff, and the report to show them
     * @throws UnsupportedOperationException when the study has no settlement
     * @throws IllegalArgumentException      for a holding the study cannot
     *                                       settle, with the reason
     */
    default Settlement settle(Map<String, String> parameters, Rotation rotation, List<ParticipantHolding> holdings,
            String carried) {
        return settle(parameters, rotation, holdings);
    }

    /**
     * Carry one period into the next: from what each participant held when
     * the rotation's session closed, the allotment the next one opens with.
     *
     * <p>The step a multi-period study takes between sessions -- draw the
     * period's dividend, pay it, carry the short allowance -- which cannot be
     * planned at setup because it starts from the close. The host calls it
     * once per closed period that has a next one in the same marketplace,
     * stages the result in place of what the plan gave that rotation, and
     * keeps {@link Carry#carried} for the next call and for {@code settle}.
     * A study whose rotations are all known at setup leaves the default, and
     * runs its plan as written.
     *
     * @param parameters the answers the run was set up with
     * @param rotation   the rotation that just ran
     * @param holdings   every participant's holding at close
     * @param carried    what the last carry in this marketplace kept, or
     *                   null before the first
     * @return the next period's holdings and state, and what to keep
     * @throws UnsupportedOperationException when the study does not carry
     * @throws IllegalArgumentException      for a holding the study cannot
     *                                       carry, with the reason
     */
    default Carry carry(Map<String, String> parameters, Rotation rotation, List<ParticipantHolding> holdings,
            String carried) {
        throw new UnsupportedOperationException(id() + " plans every period at setup and carries nothing");
    }

    /**
     * Settle one rotation from everything its session ended with: the
     * holdings at close and the session's orders.
     *
     * <p>What a host calls, from contract 0.2. A study paid from what the
     * orders say -- claims resting in a private market, each trade by who
     * sold it -- overrides this one; every other study leaves it, and it
     * settles from the holdings as {@link #settle(Map, Rotation, List, String)}
     * does.
     *
     * @param parameters the answers the run was set up with
     * @param rotation   the rotation that just ran
     * @param close      the holdings at close and the session's orders
     * @param carried    what the last {@link #carry} in this rotation's
     *                   marketplace kept, or null when none ran
     * @return each participant's payoff, and the report to show them
     * @throws UnsupportedOperationException when the study has no settlement
     * @throws IllegalArgumentException      for a close the study cannot
     *                                       settle, with the reason
     */
    default Settlement settle(Map<String, String> parameters, Rotation rotation, Close close, String carried) {
        return settle(parameters, rotation, close.holdings(), carried);
    }

    /**
     * Carry one period into the next from everything its session ended with:
     * the holdings at close and the session's orders.
     *
     * <p>What a host calls, from contract 0.2. A study whose next period
     * depends on the orders overrides this one; every other study leaves it,
     * and it carries from the holdings as
     * {@link #carry(Map, Rotation, List, String)} does. Its {@link Carry#next}
     * may end the run: the host then settles, and does not run the periods
     * the plan had left.
     *
     * @param parameters the answers the run was set up with
     * @param rotation   the rotation that just ran
     * @param close      the holdings at close and the session's orders
     * @param carried    what the last carry in this marketplace kept, or
     *                   null before the first
     * @return the next period's holdings and state, what to keep, and
     *         whether the run goes on
     * @throws UnsupportedOperationException when the study does not carry
     * @throws IllegalArgumentException      for a close the study cannot
     *                                       carry, with the reason
     */
    default Carry carry(Map<String, String> parameters, Rotation rotation, Close close, String carried) {
        return carry(parameters, rotation, close.holdings(), carried);
    }

    /**
     * The next draw to make at this close, or none once every one is made
     * (contract 0.10): SSW's dividend, which decides what {@link #carry} or
     * {@link #settle} then pays.
     *
     * <p>A host asks before it carries or settles the rotation, and asks
     * again with each result in the parameters until nothing is left, so a
     * second draw may depend on the first. The study says which are made by
     * asking {@link Draws#made}, and its {@code carry} and {@code settle} use
     * the same result. A study that offers no draw leaves the default, and
     * draws from {@link Draws#of} alone.
     *
     * @param parameters the answers the run was set up with, and the draws made
     * @param rotation   the rotation that just ran
     * @param close      the holdings at close and the session's orders
     * @param carried    what the last carry in this marketplace kept, or
     *                   null before the first
     * @return the next draw to make, or none
     */
    default Optional<Draw> draw(Map<String, String> parameters, Rotation rotation, Close close, String carried) {
        return Optional.empty();
    }

    /**
     * What a host's pages need to know about a run of this study with these
     * answers: who owns each setting it writes, and how the run is shown and
     * joined (contract 0.6). The answers matter where they decide a setting,
     * a period count the study hides, say, or a market the answers add.
     *
     * @param parameters the answers, as {@link #setup} takes them
     * @return the study's facts; {@link StudyFacts#NONE} unless overridden
     */
    default StudyFacts facts(Map<String, String> parameters) {
        return StudyFacts.NONE;
    }

    /**
     * The values the manager confirms or enters when a rotation is settled
     * (contract 0.6), such as a dividend rolled in the room, each defaulting
     * to the answer. The host passes each confirmed value to {@link #settle} in its
     * parameters, under the value's {@link SettleValue#key}; a study reads it
     * there and falls back to its answers when it is absent.
     *
     * @param parameters the answers the run was set up with
     * @return the values to confirm, in the order the settle page asks them;
     *         none unless overridden
     */
    default List<SettleValue> atSettle(Map<String, String> parameters) {
        return List.of();
    }

    /**
     * What a run makes, for the answers given (contract 0.7): its
     * marketplaces, sessions and robots, which a host's Create page shows
     * before anything is created.
     *
     * <p>The default counts what a plan for stand-ins makes, as
     * {@link #marketplaces} does: its marketplaces, its rotations and
     * {@link #robots}. A study whose run may end early, or whose rotations
     * depend on who takes part, overrides it.
     *
     * @param parameters the manager's answers by parameter name, as text;
     *                   a missing name means the default
     * @return what a run of it makes
     * @throws IllegalArgumentException for a parameter the study refuses,
     *                                  with the reason in the message
     */
    default StudyShape shape(Map<String, String> parameters) {
        List<RobotSpec> robots = robots(parameters);
        StudyPlan plan = _standInPlan(parameters, robots);
        return new StudyShape(plan.marketplaces().size(), plan.rotations().size(), false, robots.size());
    }

    /**
     * Which section of a host's Create page each of the study's parameters
     * fills, by parameter name (contract 0.7): a session length fills
     * {@link StudySection#SESSION}, an endowment {@link StudySection#ASSETS}.
     * A parameter not named is the study's own answer, shown with the study.
     *
     * @return sections by parameter name; none unless overridden
     */
    default Map<String, StudySection> fills() {
        return Map.of();
    }

    /**
     * One line a manager should read before creating a run (contract 0.7),
     * shown on the study's card: "The pool is yours, so you cannot take part
     * as well."
     *
     * @return the line, or null for none, the default
     */
    default String caveat() {
        return null;
    }

    /**
     * The contract this provider was built against.
     *
     * @return {@link #STUDY_SPI_VERSION}, unless a provider has reason to
     *         say otherwise
     */
    default String studySpiVersion() {
        return STUDY_SPI_VERSION;
    }
}
