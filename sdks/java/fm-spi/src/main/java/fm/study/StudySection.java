package fm.study;

/**
 * Where a host's Create page shows a study parameter: the section of the
 * marketplace or run it fills. Named by {@link StudyProvider#fills}; a
 * parameter it does not name is the study's own answer, shown with the
 * study. Contract 0.7.
 *
 * <p>The steps of the web app's Create page: the marketplace's General,
 * Markets, Screen, Order Entry, Session and Robots, then Participants and
 * Assets.
 */
public enum StudySection {
    /** The marketplace's name and symbols. */
    GENERAL,
    /** Each market's prices, units and mechanism. */
    MARKETS,
    /** What the trading screen shows. */
    SCREEN,
    /** How orders are entered. */
    ORDER_ENTRY,
    /** Periods, their length, and pauses. */
    SESSION,
    /** The robots it runs or offers. */
    ROBOTS,
    /** Who takes part, and in what groups. */
    PARTICIPANTS,
    /** What each participant holds: cash, units, values. */
    ASSETS
}
