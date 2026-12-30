package fm.study;

import java.util.Map;

/**
 * What {@link StudyProvider#carry} produces when a period closes: what the
 * next period is staged with, what the study keeps for the periods after,
 * and whether there are any.
 *
 * <p>{@code holdings} and {@code state} are the next rotation's files, as
 * {@link Rotation}'s are: a holdings CSV and a private-state CSV. They take
 * the place of the ones the plan gave that rotation, which a study whose
 * allotments come from the last close can only guess at setup.
 *
 * <p>{@code carried} is the study's own, between periods: the dividends drawn
 * so far, what each person has earned, the allowance shorts are measured
 * against. Nobody else reads it. The host keeps it on the run and hands it
 * back to the next {@code carry} and to {@link StudyProvider#settle}, so a
 * payout that depends on the path can be computed at the end of it.
 *
 * <p>{@code next} says whether the run goes on. Most studies run the periods
 * they planned; one whose end depends on what participants do -- Credit
 * Bubble, liquidated when the claims outrun the pool -- ends sooner, and the
 * periods the plan had left are not run. Contract 0.2.
 *
 * <p>{@code event} is the line the manager and the room are told when the
 * period closes: "Period 3 paid 0.28 a unit". Null when the study says
 * nothing (contract 0.6); {@link #withEvent} adds one to any carry.
 *
 * <p>{@code lines} say what the period did for each participant, by their id:
 * "You held 3 units: $0.75". Only the study can say it, since a change in cash
 * is not always what the period paid. A host shows a participant their own and
 * nobody else's. Empty when the study says nothing (contract 0.10);
 * {@link #withLines} adds them to any carry.
 *
 * @param holdings the holdings CSV to stage for the next period; null when
 *                 {@code next} is {@link Next#SETTLE}
 * @param state    the private-state CSV to stage, or null when there is none
 * @param carried  the study's state after this period, or null for none
 * @param next     what follows the period this carry stages
 * @param event    what the room is told of the period just closed, or null
 * @param lines    what each participant is told of it, by their id; empty for nothing
 */
public record Carry(String holdings, String state, String carried, Next next, String event, Map<Long, String> lines) {

    /** What comes after a carry. */
    public enum Next {
        /** Stage the next period; more may follow it, as the plan has them. */
        PERIOD,
        /** Stage the next period, and settle once it has run: it is the last. */
        LAST,
        /** Stage nothing: the run is over, and the period just closed is settled. */
        SETTLE
    }

    /** A period to stage has to be staged with something; a run that is over stages nothing. */
    public Carry {
        next = next == null ? Next.PERIOD : next;
        event = event == null || event.isBlank() ? null : event;
        lines = lines == null ? Map.of() : Map.copyOf(lines);
        if (next == Next.SETTLE) {
            if (holdings != null || state != null) {
                throw new IllegalArgumentException("a carry that settles stages nothing");
            }
        } else if (holdings == null || holdings.isBlank()) {
            throw new IllegalArgumentException("a carry needs the next period's holdings");
        }
    }

    /**
     * A carry that tells nobody anything of their own: contract 0.6's.
     *
     * @param holdings the holdings CSV to stage for the next period
     * @param state    the private-state CSV to stage, or null when there is none
     * @param carried  the study's state after this period, or null for none
     * @param next     what follows the period this carry stages
     * @param event    what the room is told of the period just closed, or null
     */
    public Carry(String holdings, String state, String carried, Next next, String event) {
        this(holdings, state, carried, next, event, Map.of());
    }

    /**
     * A carry that tells the room nothing: contract 0.2's.
     *
     * @param holdings the holdings CSV to stage for the next period
     * @param state    the private-state CSV to stage, or null when there is none
     * @param carried  the study's state after this period, or null for none
     * @param next     what follows the period this carry stages
     */
    public Carry(String holdings, String state, String carried, Next next) {
        this(holdings, state, carried, next, null);
    }

    /**
     * The next period, with more to follow as the plan has them: contract
     * 0.1's carry.
     *
     * @param holdings the holdings CSV to stage for the next period
     * @param state    the private-state CSV to stage, or null when there is none
     * @param carried  the study's state after this period, or null for none
     */
    public Carry(String holdings, String state, String carried) {
        this(holdings, state, carried, Next.PERIOD);
    }

    /**
     * The next period, and the last: once it has run, it is settled.
     *
     * @param holdings the holdings CSV to stage for it
     * @param state    the private-state CSV to stage, or null when there is none
     * @param carried  the study's state after this period, or null for none
     * @return the carry
     */
    public static Carry last(String holdings, String state, String carried) {
        return new Carry(holdings, state, carried, Next.LAST);
    }

    /**
     * No next period: the run is over, and the period just closed is
     * settled. The host hands {@code settle} the same close this carry read,
     * with {@code carried}; a study that counted something in that close here
     * says so in {@code carried}, and does not count it again there.
     *
     * @param carried the study's state after this period, or null for none
     * @return the carry
     */
    public static Carry settle(String carried) {
        return new Carry(null, null, carried, Next.SETTLE);
    }

    /**
     * This carry, telling the room what the period just closed did.
     *
     * @param line "Period 3 paid 0.28 a unit", or null for nothing
     * @return the same carry with {@code line} as its event
     */
    public Carry withEvent(String line) {
        return new Carry(holdings, state, carried, next, line, lines);
    }

    /**
     * This carry, telling each participant what the period just closed did for them.
     *
     * @param own "You held 3 units: $0.75", by the participant's id
     * @return the same carry with {@code own} as its lines
     */
    public Carry withLines(Map<Long, String> own) {
        return new Carry(holdings, state, carried, next, event, own);
    }
}
