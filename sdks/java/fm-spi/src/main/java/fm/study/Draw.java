package fm.study;

import java.util.List;

/**
 * A draw a study makes as a period closes, which an instructor may make in the
 * room instead: what is in the urn, and the ball the run's seed gives.
 * Contract 0.10.
 *
 * <p>A study answers with one from {@link StudyProvider#draw}. A host that
 * draws automatically uses {@code drawn}. One that draws in the room shows the
 * balls, and takes the value the instructor drew. Either way it keeps the
 * value, and hands it to every later {@link StudyProvider#carry} and
 * {@link StudyProvider#settle} in their parameters, where the study reads it
 * with {@link Draws#made}.
 *
 * @param key   what is drawn, {@code dividend}: the purpose the study passes
 *              to {@link Draws#made}. A period's draws each have their own
 * @param label what the room is told is being drawn: "the dividend for period 3"
 * @param balls what is in the urn, in the order it is shown
 * @param drawn the value the run's seed gives, one of the balls'. A host shows
 *              it to nobody, the instructor included, until it is used
 */
public record Draw(String key, String label, List<Ball> balls, String drawn) {

    /**
     * One kind of ball.
     *
     * @param value what it means to the study, as {@link Draws#made} gives it back
     * @param label how it is written for the room: "$0.25"
     * @param count how many of them are in the urn
     */
    public record Ball(String value, String label, int count) {
        /** A ball means something, says so, and is in the urn. */
        public Ball {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("a ball needs a value");
            }
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("ball '" + value + "' needs a label");
            }
            if (count < 1) {
                throw new IllegalArgumentException("ball '" + value + "' needs to be in the urn at least once");
            }
        }
    }

    /** An urn has balls, each value once, and what is drawn is one of them. */
    public Draw {
        if (key == null || !key.matches("[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("a draw's key is lower-case letters, digits and -, not '" + key + "'");
        }
        if (label == null || label.isBlank()) {
            throw new IllegalArgumentException("draw '" + key + "' needs a label");
        }
        balls = balls == null ? List.of() : List.copyOf(balls);
        if (balls.isEmpty()) {
            throw new IllegalArgumentException("draw '" + key + "' needs something in its urn");
        }
        if (balls.stream().map(Ball::value).distinct().count() < balls.size()) {
            throw new IllegalArgumentException("draw '" + key + "' names a value twice: give one ball a count");
        }
        if (!has(balls, drawn)) {
            throw new IllegalArgumentException("draw '" + key + "' gives '" + drawn + "', which is not in its urn");
        }
    }

    /**
     * Whether a value is one of the balls'.
     *
     * @param value the value somebody drew
     * @return true when the urn holds it
     */
    public boolean has(String value) {
        return has(balls, value);
    }

    private static boolean has(List<Ball> balls, String value) {
        return balls.stream().anyMatch(ball -> ball.value().equals(value));
    }
}
