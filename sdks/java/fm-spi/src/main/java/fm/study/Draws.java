package fm.study;

import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

/**
 * A run's chance, drawn once and the same every time it is asked: a dividend, an
 * outcome, the period a study stops at. Contract 0.6.
 *
 * <p>A host keeps a seed for each run, made when the run is set up, and puts
 * it in every call's parameters under {@link #SEED}. A study draws from
 * {@link #of}, naming what the draw is for and which rotation it belongs to:
 * the same seed, purpose and index give the same numbers, so a settle that is
 * previewed and then committed pays what the preview showed, and a plan made
 * again for the same people draws what it drew before.
 *
 * <p>Parameters without a seed -- a study's own command line, or a host before
 * 0.6 -- draw afresh.
 *
 * <p>A draw may be made in the room instead ({@link StudyProvider#draw}). Its
 * result is then in the parameters, and a study that offers one asks
 * {@link #made} before it draws. Contract 0.10.
 */
public final class Draws {

    /** The parameter a host puts a run's seed under: a whole number, as text. */
    public static final String SEED = "fm.seed";

    /** The start of the parameter a host puts a draw's result under: see {@link #madeKey}. */
    public static final String MADE = "fm.draw.";

    private Draws() {
    }

    /**
     * The numbers for one draw of a run.
     *
     * @param parameters the parameters the host passed, with the run's seed
     *                   under {@link #SEED}, or without one to draw afresh
     * @param purpose    what the draw decides, "dividend" or "outcome": two
     *                   draws for one rotation do not share their numbers
     * @param index      the rotation it is for, or 0 for one made at setup
     * @return a generator, the same sequence for the same seed, purpose and index
     * @throws IllegalArgumentException when the seed is not a whole number
     */
    public static RandomGenerator of(Map<String, String> parameters, String purpose, int index) {
        String seed = parameters == null ? null : parameters.get(SEED);
        if (seed == null || seed.isBlank()) {
            return new SplittableRandom();
        }
        long value;
        try {
            value = Long.parseLong(seed.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(SEED + " must be a whole number, not '" + seed + "'", e);
        }
        long mixed = value;
        mixed = mixed * 31 + (purpose == null ? 0 : purpose.hashCode());
        mixed = mixed * 31 + index;
        return new SplittableRandom(mixed);
    }

    /**
     * The result of a draw that has been made and kept, by hand or by the host.
     *
     * @param parameters the parameters the host passed
     * @param purpose    the draw's {@link Draw#key}
     * @param index      the rotation it was made for
     * @return the {@link Draw.Ball#value} drawn, or none: the study draws from {@link #of}
     */
    public static Optional<String> made(Map<String, String> parameters, String purpose, int index) {
        return Optional.ofNullable(parameters).map(p -> p.get(madeKey(purpose, index)))
                .filter(value -> !value.isBlank()).map(String::trim);
    }

    /**
     * The parameter a host puts a draw's result under.
     *
     * @param purpose the draw's {@link Draw#key}
     * @param index   the rotation it was made for
     * @return {@code fm.draw.dividend.3}
     */
    public static String madeKey(String purpose, int index) {
        return MADE + purpose + "." + index;
    }
}
