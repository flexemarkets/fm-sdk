package fm.model;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The range a manager exposes to participants for one robot parameter.
 *
 * <p>Both ends are inclusive. {@code step} is how the participant's control
 * moves; the server refuses a launch value outside the range, not one off the
 * step.
 *
 * <p>A control with no bounds at all is open: the parameter is not a number --
 * a market symbol, or a group such as fm-maker's SIDE SYMBOL PRICE rows -- and
 * the participant chooses among what the marketplace has (fm-server 4.61).
 *
 * @param min  the lowest value a participant may choose, or null when open
 * @param max  the highest value a participant may choose, or null when open
 * @param step the control's increment, or null when open
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RobotParameterControl(BigDecimal min, BigDecimal max, BigDecimal step) {
}
