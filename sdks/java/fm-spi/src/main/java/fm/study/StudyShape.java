package fm.study;

/**
 * What a run of a study makes, for a host's page to say before it is
 * created: "2 marketplaces, 15 periods, 3 robots". Answered by
 * {@link StudyProvider#shape}, for the answers the manager has given.
 * Contract 0.7.
 *
 * @param marketplaces   how many marketplaces it creates, at least one
 * @param sessions       how many sessions it runs: its rotations, or its
 *                       periods; the most it may run when {@code atMost}
 * @param atMost         whether the run may end before {@code sessions}: a
 *                       study whose end is drawn, as Lucas's is
 * @param robots         how many robots it runs or offers
 */
public record StudyShape(int marketplaces, int sessions, boolean atMost, int robots) {

    /** Counts are what a run makes, so none is negative and there is a marketplace. */
    public StudyShape {
        if (marketplaces < 1) {
            throw new IllegalArgumentException("a study makes at least one marketplace, not " + marketplaces);
        }
        if (sessions < 0 || robots < 0) {
            throw new IllegalArgumentException("sessions and robots are counts: " + sessions + ", " + robots);
        }
    }
}
