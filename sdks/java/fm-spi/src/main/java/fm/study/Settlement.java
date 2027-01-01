package fm.study;

import java.util.List;

/**
 * What {@link StudyProvider#settle} produces: a payoff per participant, the
 * report a manager reads, and what the study reveals to everyone.
 *
 * <p>{@code reveal} is what the room may now be told, shown on every result
 * card and the projector: "Outcome A happened", "STK paid 1.00 a unit", the
 * values each group was given. A study that hid nothing, or says nothing,
 * leaves it empty (contract 0.6).
 *
 * <p>{@code state} is a private-state CSV, as {@link Rotation}'s is: what each
 * participant's panels read once they have been paid (contract 0.11). A study
 * whose view shows a running total gives the final one here, the last period
 * counted; {@link #withState} adds it to any settlement. A host uses it only
 * when it settles the last rotation its marketplace runs. Without one, a panel
 * that reads private state has nothing to show after the run.
 *
 * @param payoffs one per participant the rotation was for
 * @param columns the report's column headings
 * @param rows    one row per participant, in the study's own order, each
 *                as wide as {@code columns}; numbers are already text
 * @param reveal  what everyone may now be told, line by line; empty for nothing
 * @param state   the private-state CSV the panels read once everyone is paid,
 *                or null when there is none
 */
public record Settlement(List<Payoff> payoffs, List<String> columns, List<List<String>> rows, List<String> reveal,
        String state) {
    /** Every row is as wide as the columns, or the report cannot be read. */
    public Settlement {
        payoffs = payoffs == null ? List.of() : List.copyOf(payoffs);
        columns = columns == null ? List.of() : List.copyOf(columns);
        rows = rows == null ? List.of() : List.copyOf(rows);
        reveal = reveal == null ? List.of() : List.copyOf(reveal);
        state = state == null || state.isBlank() ? null : state;
        for (List<String> row : rows) {
            if (row.size() != columns.size()) {
                throw new IllegalArgumentException("a settlement row must be as wide as its columns, " + columns.size());
            }
        }
    }

    /**
     * A settlement that leaves the panels nothing to read: contract 0.6's.
     *
     * @param payoffs one per participant the rotation was for
     * @param columns the report's column headings
     * @param rows    one row per participant, each as wide as {@code columns}
     * @param reveal  what everyone may now be told, line by line; empty for nothing
     */
    public Settlement(List<Payoff> payoffs, List<String> columns, List<List<String>> rows, List<String> reveal) {
        this(payoffs, columns, rows, reveal, null);
    }

    /**
     * A settlement that reveals nothing: contract 0.5's.
     *
     * @param payoffs one per participant the rotation was for
     * @param columns the report's column headings
     * @param rows    one row per participant, each as wide as {@code columns}
     */
    public Settlement(List<Payoff> payoffs, List<String> columns, List<List<String>> rows) {
        this(payoffs, columns, rows, List.of());
    }

    /**
     * This settlement, with what the panels read once everyone is paid.
     *
     * @param csv a private-state CSV, as {@link Rotation#state}'s, or null for none
     * @return the same settlement with {@code csv} as its state
     */
    public Settlement withState(String csv) {
        return new Settlement(payoffs, columns, rows, reveal, csv);
    }
}
