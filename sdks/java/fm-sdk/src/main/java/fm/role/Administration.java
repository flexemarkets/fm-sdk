package fm.role;

import fm.Page;
import fm.model.Account;
import fm.model.Holding;
import fm.model.ManagerOtpBundle;
import fm.model.Market;
import fm.model.Person;
import fm.model.TickGrid;
import fm.model.Token;
import fm.error.ConflictException;
import java.util.List;
import java.util.Map;


/**
 * Creating accounts and users, approving them, deleting them, and minting
 * one-time passcodes.
 *
 * <p>fm-server's administrative surface. It is in the SDK because fm-robots'
 * manager — the tool that runs a course — is built on it and had no way off
 * fm-lib-net otherwise.
 *
 * <p>Several of these are destructive and one issues credentials. Authorization
 * is the server's: they need an admin or a manager and it answers 401/403
 * otherwise. Holding this type is not holding the right, only the ability to
 * ask — which is exactly why the type is worth having separately. A signature
 * that takes {@link Reading} cannot delete an account; one that takes
 * {@code Administration} says plainly that it might.
 *
 * <p>The reads here stay here rather than joining {@link Reading}: reading every
 * account on the server is an administrative act, and a role is what an
 * implementation can do, not what shape its return value has.
 */
public interface Administration {

    /**
     * Register a new account and its owner, returning the owner's token.
     *
     * <p>Account names are unique. A clash raises {@link
     * fm.error.ConflictException}, whose {@code failure().suggestedName()}
     * carries the server's proposed alternative -- worth surfacing rather than
     * retrying blindly, since the suggestion is what the user will be known as.
     *
     * @param accountName the account to create; must not already exist
     * @param email       the owner's email, which is also their sign-in name
     * @param password    the owner's password
     * @return a token for the new account's owner, already signed in
     */
    Token signup(String accountName, String email, String password);

    /**
     * Sign up, naming the owner.
     *
     * @param accountName the account to create; must not already exist
     * @param email       the owner's email, which is also their sign-in name
     * @param password    the owner's password
     * @param firstName   the owner's given name
     * @param lastName    the owner's family name
     * @return a token for the new account's owner, already signed in
     */
    Token signup(String accountName, String email, String password,
                 String firstName, String lastName);

    /**
     * Sign up, naming the owner and the legal documents the owner accepts.
     *
     * <p>A server that publishes Terms of Service refuses a sign-up that does
     * not accept them, and records the versions an account's owner accepted.
     * Pass what the owner was shown and agreed to, read from the server's
     * legal pages (for example {@code /legal/terms}), as document to version:
     * {@code Map.of("terms", "1.0", "privacy", "1.1")}. Nothing here fills it
     * in for them: an acceptance sent without the person's say is not one.
     *
     * <p>The other two {@code signup} methods accept nothing, and such a
     * server refuses them.
     *
     * @param accountName the account to create; must not already exist
     * @param email       the owner's email, which is also their sign-in name
     * @param password    the owner's password
     * @param firstName   the owner's given name, or null
     * @param lastName    the owner's family name, or null
     * @param accepted    each document the owner accepts, by its key
     *                    ({@code terms}, {@code privacy}), to the version accepted
     * @return a token for the new account's owner, already signed in
     * @throws UnsupportedOperationException from a client that cannot sign up
     */
    default Token signup(String accountName, String email, String password,
                         String firstName, String lastName, Map<String, String> accepted) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot sign up with accepted documents");
    }

    /**
     * Approve an account by name, returning it as it now stands.
     *
     * @param accountName the account to approve
     * @return the account, with {@link Account#isApproved()} now true
     */
    Account approveAccount(String accountName);

    /**
     * One account by id.
     *
     * <p>Named {@code accountById} rather than overloading {@code account()},
     * which answers a different question — who this connection is signed in as.
     * Two methods a character apart meaning "me" and "whoever you name" is the
     * kind of distinction a reader has to hold in their head, and both Python
     * and TypeScript had already renamed around it.
     *
     * @param accountId the account's id
     * @return the account
     */
    Account accountById(long accountId);

    /**
     * One user by id. See {@link #accountById} on the name.
     *
     * @param userId the user's id
     * @return the user
     */
    Person userById(long userId);

    /**
     * The marketplace's private-trader identifiers.
     *
     * @param marketplaceId the marketplace
     * @return the identifiers, empty when the marketplace has no private markets
     */
    List<String> identifiers(long marketplaceId);

    /** Delete the caller's own account. Destructive, and not undoable. */
    void deleteMyAccount();

    /**
     * Every account on the server. Admin-only.
     *
     * @return every account
     */
    List<Account> accounts();

    /**
     * The newest {@code limit} accounts: the first page of {@link #accounts}.
     *
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #accountsPage(int, Long)
     */
    default Page<Account> accountsPage(int limit) {
        return accountsPage(limit, null);
    }

    /**
     * A page of {@link #accounts}: {@code GET /accounts} with {@code ?limit=} and
     * {@code ?before=}.
     *
     * <p>By default, the whole collection read and cut as fm-server cuts it
     * ({@link Page#of}), so an implementation that reads only whole
     * collections pages the same way; the HTTP client asks the server for the
     * page.
     *
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @param before        only those whose id is below this -- a page's
     *                      {@link Page#next()} -- or null for the newest
     * @return the page, with {@link Page#next()} set while older ones remain
     */
    default Page<Account> accountsPage(int limit, Long before) {
        return Page.of(accounts(), account -> account.id(), limit, before);
    }

    /**
     * Delete an account. Destructive, and takes its users with it.
     *
     * @param accountId the account to delete
     */
    void deleteAccount(long accountId);

    /**
     * Create a user in the caller's account. Roles are optional.
     *
     * @param email     the user's email, which is also their sign-in name
     * @param password  the user's initial password
     * @param firstName the user's given name
     * @param lastName  the user's family name
     * @param roles     the roles to grant; none for an ordinary participant
     * @return the user as created, with its server-assigned id
     */
    Person createUser(String email, String password, String firstName,
                      String lastName, String... roles);

    /**
     * Delete a user. Destructive.
     *
     * @param userId the user to delete
     */
    void deleteUser(long userId);

    /**
     * Delete a marketplace, and with it its sessions and their history.
     *
     * <p>There is no {@code createMarketplace(name, description)} to pair with
     * this. It existed and could not succeed: the server requires at least one
     * market -- {@code MARKETPLACE_INVALID: At least one market is required} --
     * and that method sent only a name and a description, so every call was a
     * 400. Use {@link Management#createMarketplaceFromJson}, which is what the
     * studies have always used.
     *
     * @param marketplaceId the marketplace to delete
     */
    void deleteMarketplace(long marketplaceId);

    /**
     * Add a market to a marketplace.
     *
     * <p>Both dimensions are the caller's. Unit bounds used to be fixed at
     * 1/100/1 with no way to say otherwise, and the javadoc sent anyone
     * needing other sizes off to build the whole marketplace from JSON — for a
     * market whose price grid this same call would happily set. The server
     * enforces the two identically, so the API offers them identically;
     * {@link TickGrid#units()} is the old default for callers who wanted it.
     *
     * @param marketplaceId the marketplace to add the market to
     * @param symbol        the market's ticker symbol, unique within the marketplace
     * @param name          the market's display name
     * @param price         the legal prices: bounds and tick
     * @param units         the legal order sizes; {@link TickGrid#units()} for the usual 1/100/1
     * @param privateMarket whether the market is restricted to named traders
     * @return the market as created, with its server-assigned id
     */
    Market createMarket(long marketplaceId, String symbol, String name,
                        TickGrid price, TickGrid units, boolean privateMarket);

    /**
     * Add a call-auction market to a marketplace: orders collect, crossed or
     * not, and a call clears them all at one price.
     *
     * <p>Calls come from the market's schedule, every {@code intervalSeconds}
     * while a session is open, or from a manager's {@link Management#clearNow}.
     * A call market cannot be private, so there is no flag for it here; the
     * server refuses the combination.
     *
     * @param marketplaceId   the marketplace to add the market to
     * @param symbol          the market's ticker symbol, unique within the marketplace
     * @param name            the market's display name
     * @param price           the legal prices: bounds and tick
     * @param units           the legal order sizes; {@link TickGrid#units()} for the usual 1/100/1
     * @param intervalSeconds the seconds between calls while a session is open,
     *                        or null for calls only when a manager clears
     * @param carry           whether what a call leaves unfilled waits for the
     *                        next one, rather than being cancelled
     * @return the market as created, with its server-assigned id
     * @see #createCallMarket(long, String, String, TickGrid, TickGrid, Integer, boolean, String)
     */
    default Market createCallMarket(long marketplaceId, String symbol, String name,
                                    TickGrid price, TickGrid units, Integer intervalSeconds, boolean carry) {
        return createCallMarket(marketplaceId, symbol, name, price, units, intervalSeconds, carry,
                Market.CALL_BOOK_SEALED);
    }

    /**
     * Add a call-auction market whose book shows what {@code callBook} says
     * during the call: {@link Market#CALL_BOOK_SEALED}, a participant's own
     * orders only, as {@link #createCallMarket(long, String, String, TickGrid,
     * TickGrid, Integer, boolean)} makes, or {@link Market#CALL_BOOK_INDICATIVE},
     * also the price it would clear at now and the volume. Needs fm-server
     * 4.17; an older one ignores it and makes the market sealed.
     *
     * @param marketplaceId   the marketplace to add the market to
     * @param symbol          the market's ticker symbol, unique within the marketplace
     * @param name            the market's display name
     * @param price           the legal prices: bounds and tick
     * @param units           the legal order sizes; {@link TickGrid#units()} for the usual 1/100/1
     * @param intervalSeconds the seconds between calls while a session is open,
     *                        or null for calls only when a manager clears
     * @param carry           whether what a call leaves unfilled waits for the
     *                        next one, rather than being cancelled
     * @param callBook        {@link Market#CALL_BOOK_SEALED} or
     *                        {@link Market#CALL_BOOK_INDICATIVE}; the server's
     *                        default, sealed, when null
     * @return the market as created, with its server-assigned id
     */
    Market createCallMarket(long marketplaceId, String symbol, String name,
                            TickGrid price, TickGrid units, Integer intervalSeconds, boolean carry,
                            String callBook);

    /**
     * Add a call-auction market that shares its margin by {@code callRationing}:
     * who trades when the long side's last price level cannot all trade.
     * {@link Market#RATIONING_TIME}, the earlier order first, is what every
     * other form makes; {@link Market#RATIONING_PRO_RATA} gives each order there
     * its share by units; {@link Market#RATIONING_RANDOM} draws their order from
     * a seed each call records. Needs fm-server 4.31; an older one ignores it
     * and rations by time.
     *
     * <p>A default so that an implementation written against 0.22 still
     * compiles: it makes the market by time through the eight-argument form,
     * and refuses any other rule rather than make a market that clears
     * differently from the one asked for. The SDK's own client overrides it.
     *
     * @param marketplaceId   the marketplace to add the market to
     * @param symbol          the market's ticker symbol, unique within the marketplace
     * @param name            the market's display name
     * @param price           the legal prices: bounds and tick
     * @param units           the legal order sizes; {@link TickGrid#units()} for the usual 1/100/1
     * @param intervalSeconds the seconds between calls while a session is open,
     *                        or null for calls only when a manager clears
     * @param carry           whether what a call leaves unfilled waits for the
     *                        next one, rather than being cancelled
     * @param callBook        {@link Market#CALL_BOOK_SEALED} or
     *                        {@link Market#CALL_BOOK_INDICATIVE}; the server's
     *                        default, sealed, when null
     * @param callRationing   {@link Market#RATIONING_TIME},
     *                        {@link Market#RATIONING_PRO_RATA} or
     *                        {@link Market#RATIONING_RANDOM}; the server's
     *                        default, time, when null
     * @return the market as created, with its server-assigned id
     * @throws UnsupportedOperationException when an implementation that does
     *         not override this is asked for a rule other than time
     */
    default Market createCallMarket(long marketplaceId, String symbol, String name,
                                    TickGrid price, TickGrid units, Integer intervalSeconds, boolean carry,
                                    String callBook, String callRationing) {
        if (null != callRationing && !Market.RATIONING_TIME.equals(callRationing)) {
            throw new UnsupportedOperationException(getClass().getName()
                    + " makes call markets rationed by time only, not " + callRationing);
        }
        return createCallMarket(marketplaceId, symbol, name, price, units, intervalSeconds, carry, callBook);
    }

    /**
     * Add an LMSR market (fm-server#1109): it trades against a house that
     * prices it on the logarithmic market scoring rule, so it works with one
     * participant. Every order fills at once, a unit at a time at each
     * unit's price on the curve, as far as its limit allows, and the rest is
     * cancelled. It opens at one half; its range must include one half, and
     * its units are whole, from 1 to {@code unitMaximum} in steps of 1.
     *
     * <p>A default so that an implementation written before LMSR markets
     * still compiles; the SDK's own client overrides it.
     *
     * @param marketplaceId the marketplace to add the market to
     * @param symbol        the market's ticker symbol, unique within the marketplace
     * @param name          the market's display name
     * @param price         the legal prices: bounds and tick, including one half
     * @param unitMaximum   the largest order, in whole units
     * @param depth         b, 1 to 200 units: how many units bought move the
     *                      price from one half to about 0.73; the server's
     *                      default, 20, when null
     * @param levels        how many of the curve's prices it shows each way,
     *                      1 to 20; the server's default, 5, when null
     * @return the market as created, with its server-assigned id
     * @throws UnsupportedOperationException from an implementation that does not override it
     */
    default Market createLmsrMarket(long marketplaceId, String symbol, String name, TickGrid price,
                                    long unitMaximum, Integer depth, Integer levels) {
        throw new UnsupportedOperationException(getClass().getName() + " does not make LMSR markets");
    }

    /**
     * Add an LMSR market that is one outcome of a group (fm-server 4.64):
     * the LMSR markets of a marketplace with the same {@code group} are n
     * mutually exclusive outcomes priced on one curve, opening at 1/n, their
     * prices summing to one. A market alone in its group is a binary
     * contract, as {@link #createLmsrMarket(long, String, String, TickGrid,
     * long, Integer, Integer)} makes. The outcomes of a group share one
     * depth, so give each the same one, and each one's range must include
     * 1/n, where it opens, rather than one half. The server refuses a market
     * that joins a group with markets while a session is open or paused, as
     * it reprices the outcomes already there.
     *
     * <p>A default so that an implementation written before outcome groups
     * still compiles: with no group it makes the market as the seven-argument
     * call does, and with one it refuses. The SDK's own client overrides it.
     *
     * @param marketplaceId the marketplace to add the market to
     * @param symbol        the market's ticker symbol, unique within the marketplace
     * @param name          the market's display name
     * @param price         the legal prices: bounds and tick, including 1/n
     * @param unitMaximum   the largest order, in whole units
     * @param depth         b, 1 to 200 units, the same for every outcome of the
     *                      group; the server's default, 20, when null
     * @param levels        how many of the curve's prices it shows each way,
     *                      1 to 20; the server's default, 5, when null
     * @param group         the outcome group, a number above 0; null or 0 for none
     * @return the market as created, with its server-assigned id
     * @throws UnsupportedOperationException from an implementation that does
     *         not override it, asked for a group
     */
    default Market createLmsrMarket(long marketplaceId, String symbol, String name, TickGrid price,
                                    long unitMaximum, Integer depth, Integer levels, Integer group) {
        if (null != group && group != 0) {
            throw new UnsupportedOperationException(getClass().getName() + " does not make LMSR outcome groups");
        }
        return createLmsrMarket(marketplaceId, symbol, name, price, unitMaximum, depth, levels);
    }

    /**
     * Mint one-time passcodes for the given users.
     *
     * <p>These are credentials. They are how a classroom signs in without
     * passwords being handed around, and they should be treated like
     * passwords: not logged, not persisted, and delivered to the person they
     * belong to.
     *
     * @param userIds the users to mint passcodes for
     * @return the passcodes and the instant they expire
     */
    ManagerOtpBundle managerOtpBundle(List<Long> userIds);
}
