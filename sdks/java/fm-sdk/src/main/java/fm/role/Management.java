package fm.role;

import fm.Page;
import fm.model.Holding;
import fm.model.ParticipantState;
import fm.model.MarketCall;
import fm.model.MarketPhase;
import fm.model.Marketplace;
import fm.model.RobotParameterConfig;
import fm.model.RobotParameterControl;
import fm.model.Session;
import fm.model.Widget;
import fm.model.WidgetPush;
import java.nio.file.Path;
import java.util.List;


/**
 * Running an experiment, as opposed to trading in one: stage the opening
 * positions, open the session, close it.
 *
 * <p>Every method is abstract, so an implementation that cannot do one of these
 * does not compile, rather than refusing in the middle of a session.
 *
 * <p>Reading it back is {@link Reading}'s job: {@code allotments}, {@code
 * downloadHoldings} and the rest are reads and sit there, so this role is only
 * the things that change something.
 *
 * <p>Authorization stays the server's business. These need a manager or an
 * admin and it answers 401/403 otherwise — holding the type is not holding the
 * right, only the ability to ask.
 */
public interface Management {

    /**
     * Opens the marketplace's session, returning it in its new state.
     *
     * @param marketplaceId the marketplace whose session to open
     * @return the session, now OPEN
     */
    Session openSession(long marketplaceId);

    /**
     * Pauses the marketplace's session. A paused session can be re-opened, and
     * re-opening it does not consume a staged allocation.
     *
     * @param marketplaceId the marketplace whose session to pause
     * @return the session as it now stands: PAUSED, or unchanged when it
     *         cannot be paused from where it is (never opened, or closed)
     */
    Session pauseSession(long marketplaceId);

    /**
     * Closes the marketplace's session. Opening a <em>closed</em> session is
     * what applies a staged allocation.
     *
     * @param marketplaceId the marketplace whose session to close
     * @return the session as it now stands: CLOSED, or unchanged when it was
     *         never opened
     */
    Session closeSession(long marketplaceId);

    /**
     * Create a marketplace from its JSON definition, returning what was made.
     *
     * <p>Takes JSON rather than a builder because that is how the definitions
     * exist: a study keeps its marketplace as a file it can print, diff and
     * hand to someone, and the CLI's {@code --dry-run} prints exactly the
     * document that would be posted. A typed builder here would mean the thing
     * printed and the thing sent were assembled by different code.
     *
     * <p>The JSON is parsed before it is sent, so a malformed definition fails
     * locally rather than as a 400 from the server.
     *
     * @param json the marketplace definition, including at least one market
     * @return the marketplace as created, with server-assigned ids throughout
     */
    Marketplace createMarketplaceFromJson(String json);

    /**
     * Stage the opening positions for the next session, returning them as read
     * back from the server.
     *
     * <p><b>Staged, not applied.</b> An allocation lands when a <em>closed</em>
     * session is opened; pausing and re-opening does not consume it. So the
     * sequence is allocate, then {@link #closeSession} if one is running, then
     * {@link #openSession}. Calling this against a live session appears to
     * succeed and changes nobody's position.
     *
     * <p>Takes {@link Holding}s because that is what a caller has -- the shape
     * it reads positions in and computes with. The allotment form the endpoint
     * wants is an encoding detail and is applied here.
     *
     * @param marketplaceId the marketplace to allocate in
     * @param holdings      the opening positions, one per participant
     * @return the positions as staged, read back from the server
     */
    List<Holding> allocate(long marketplaceId, List<Holding> holdings);

    /**
     * Load opening positions from a holdings CSV, returning what was created.
     *
     * <p>Stages the next allocation on the same terms as {@link #allocate}: it
     * lands when a closed session is opened.
     *
     * <p>A {@link Path}: the file is the thing being uploaded.
     *
     * @param marketplaceId the marketplace to allocate in
     * @param csv           the holdings file to upload
     * @return the positions as staged, read back from the server
     */
    List<Holding> uploadHoldings(long marketplaceId, Path csv);

    /**
     * Load opening positions from holdings CSV text, as {@link #uploadHoldings}
     * does from a file.
     *
     * <p>For a program that builds the CSV rather than reading one -- an admin
     * robot writing back the holdings it downloaded and changed -- which would
     * otherwise write a file only to have it read again. The text is sent as it
     * is; a {@code # holdings -- begin} / {@code -- end} frame around it is
     * accepted, as in a downloaded file.
     *
     * @param marketplaceId the marketplace to allocate in
     * @param csv           the holdings CSV
     * @return the positions as staged, read back from the server
     */
    List<Holding> uploadHoldingsCsv(long marketplaceId, String csv);

    /**
     * Load per-participant private state from a CSV, returning what was
     * stored.
     *
     * <p>Staged on the same terms as {@link #uploadHoldings}, against the
     * allocation that call staged: it lands when a closed session is opened,
     * and the order is a correctness constraint rather than a habit --
     * holdings, then state, then open. With no allocation staged there is
     * nothing to attach the state to, and the server refuses.
     *
     * <p>The file keys on an {@code email} column, as a holdings file does.
     * Every other column becomes a field of that name: a cell that reads as
     * a number is a number, otherwise it is text; a column whose header is
     * bracketed, {@code [valuations]}, holds vectors and its cells are JSON
     * arrays. An {@code id} column, when present, must agree with the person
     * the email resolves to, so a file generated without ids fails here
     * rather than at settlement. A study's existing values file needs no
     * change to be uploaded.
     *
     * @param marketplaceId the marketplace to stage state in
     * @param csv           the state file to upload
     * @return the state as stored, one row per participant
     */
    List<ParticipantState> uploadState(long marketplaceId, Path csv);

    /**
     * Push widgets to participants' screens, returning them as stored.
     *
     * <p>One request for the whole list, which is what the server's rate limit
     * is shaped for: a session-open that tells sixty traders their values is
     * one push of sixty, not sixty pushes. A push to a target and key that
     * already has a widget replaces it.
     *
     * <p>Unlike an allocation this is not staged -- it reaches the screen as
     * soon as the server stores it, and it is cleared when the session closes.
     *
     * <p>The server checks the content and refuses a list with anything wrong
     * in it, as an {@link fm.error.InvalidArgumentException} naming the
     * problem; nothing in the list is stored. Pushing faster than the server
     * allows is answered 429, which arrives as an
     * {@link fm.error.HttpException} with that status: back off and push again.
     *
     * @param marketplaceId the marketplace to push to
     * @param widgets       the widgets, at least one
     * @return the widgets as stored, in the order they were pushed
     */
    List<Widget> pushWidgets(long marketplaceId, List<WidgetPush> widgets);

    /**
     * Take down the marketplace's widget for a key.
     *
     * @param marketplaceId the marketplace to remove it from
     * @param key           the widget's key
     * @return true if a widget was removed, false if there was none to remove
     */
    boolean removeWidget(long marketplaceId, String key);

    /**
     * Take down one participant's widget for a key. Their marketplace widget
     * for the same key, if there is one, is left alone and shows again.
     *
     * @param marketplaceId the marketplace to remove it from
     * @param key           the widget's key
     * @param userId        the participant it was pushed to
     * @return true if a widget was removed, false if there was none to remove
     */
    boolean removeWidget(long marketplaceId, String key, long userId);

    /**
     * Every widget pushed to the marketplace and still standing, for every
     * participant -- what a manager reads to check on a robot.
     *
     * @param marketplaceId the marketplace to read
     * @return the widgets, marketplace-scoped and user-scoped alike
     */
    List<Widget> allWidgets(long marketplaceId);

    /**
     * Clear a call-auction market now: every crossing order trades at one
     * price, the way the market's schedule would.
     *
     * <p>Only while a session is open, and only in a call market; the server
     * refuses either otherwise. The trades arrive as orders on the stream, as
     * every trade does.
     *
     * @param marketplaceId the marketplace
     * @param marketId      the call market to clear
     * @return the call: its price, or none when the book did not cross, and what it traded
     */
    MarketCall clearNow(long marketplaceId, long marketId);

    /**
     * Clear all: every call market of the marketplace clears now, together --
     * one transaction, one timestamp. Each call carries the same
     * {@link MarketCall#callGroup()}, the id of the first.
     *
     * <p>Only while a session is open; needs fm-server 4.48. The trades arrive
     * as orders on the stream, as every trade does. An implementation of your
     * own inherits a default that throws, so it still compiles (0.27).
     *
     * @param marketplaceId the marketplace
     * @return the calls, one per call market, in the marketplace's order
     * @throws UnsupportedOperationException from an implementation that has not
     *         added it
     */
    default List<MarketCall> clearAll(long marketplaceId) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot clear all");
    }

    /**
     * Move a posted market on: {@link MarketPhase#SHOPPING} ends posting and
     * shows everyone the posts, {@link MarketPhase#POSTING} cancels what is
     * left of them and begins the next round. For a market whose times are not
     * set, or sooner than they say.
     *
     * <p>Only while a session is open, and only to the other phase; the server
     * refuses a step already taken.
     *
     * <p>A default so that an implementation written before posted markets
     * still compiles; the SDK's own client overrides it.
     *
     * @param marketplaceId the marketplace
     * @param marketId      the posted market
     * @param phase         the phase to begin
     * @return where the market is now
     * @throws UnsupportedOperationException from an implementation that does not override it
     */
    default MarketPhase movePhase(long marketplaceId, long marketId, String phase) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot move a posted market on");
    }

    /**
     * Every call the marketplace's call markets have made, oldest first.
     *
     * @param marketplaceId the marketplace to read
     * @return the calls, every session's
     */
    List<MarketCall> calls(long marketplaceId);

    /**
     * The newest {@code limit} calls, every session's: the first page of {@link #calls}.
     *
     * @param marketplaceId the marketplace to read
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #callsPage(long, int, Long)
     */
    default Page<MarketCall> callsPage(long marketplaceId, int limit) {
        return callsPage(marketplaceId, limit, null);
    }

    /**
     * A page of {@link #calls}: {@code GET /marketplaces/{id}/calls} with {@code ?limit=} and
     * {@code ?before=}.
     *
     * <p>By default, the whole collection read and cut as fm-server cuts it
     * ({@link Page#of}), so an implementation that reads only whole
     * collections pages the same way; the HTTP client asks the server for the
     * page.
     *
     * @param marketplaceId the marketplace to read
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @param before        only those whose id is below this -- a page's
     *                      {@link Page#next()} -- or null for the newest
     * @return the page, with {@link Page#next()} set while older ones remain
     */
    default Page<MarketCall> callsPage(long marketplaceId, int limit, Long before) {
        return Page.of(calls(marketplaceId), MarketCall::id, limit, before);
    }

    /**
     * One session's calls, oldest first.
     *
     * @param marketplaceId the marketplace to read
     * @param sessionId     the session
     * @return the calls made in that session
     */
    List<MarketCall> calls(long marketplaceId, long sessionId);

    /**
     * Set a robot parameter's value in a marketplace, and whether participants
     * may move it.
     *
     * <p>A null {@code control} fixes the value: participants launching the
     * robot see it read-only and cannot change it. A control exposes it within
     * that range, starting at {@code value}, which must lie inside it. An
     * empty {@code value} with a range gives no starting point: each
     * participant picks their own, and a launch without one is refused,
     * naming the range (fm-server 4.61). The server refuses a parameter the
     * robot does not declare, a platform parameter, and a range outside the
     * robot's own bounds.
     *
     * @param marketplaceId the marketplace to configure
     * @param robotId       the robot, e.g. {@code fm-maker-mvo}
     * @param paramName     the parameter, e.g. {@code penalty}
     * @param value         the value, as the robot reads it; empty, with a
     *                      range, for no starting value
     * @param control       the range participants may choose within, one with
     *                      no bounds to open a market symbol or group for them
     *                      to choose, or null to fix the value
     * @return the parameter's configuration as stored
     */
    RobotParameterConfig configureRobotParameter(long marketplaceId, String robotId, String paramName,
                                                 String value, RobotParameterControl control);
}
