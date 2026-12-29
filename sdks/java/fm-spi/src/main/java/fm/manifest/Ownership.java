package fm.manifest;

/**
 * Who supplies a parameter's value, and therefore who may see it.
 *
 * <p>A value the experiment depends on, such as the risk penalty a robot trades
 * with, must not be set by the participant it constrains. A {@link #MANAGER} parameter is fixed for
 * the marketplace before anyone launches anything; a {@link #USER} parameter is
 * the participant's to choose; a {@link #PLATFORM} parameter is neither's to
 * see.
 */
public enum Ownership {
    /**
     * Set by the marketplace manager when configuring the robot, and frozen for
     * every participant. Shown to the participant read-only, so they can see the
     * rules they are operating under without being able to change them.
     */
    MANAGER,

    /**
     * Set by the participant at launch. The only block a launch request may
     * carry values for.
     */
    USER,

    /**
     * Injected by the robot server at spawn — credentials and endpoints. Never
     * accepted from a client and never shown to one: a launch request that
     * tries to set one is rejected rather than ignored, because silently
     * dropping a credential override would hide an attempt to use someone
     * else's.
     */
    PLATFORM
}
