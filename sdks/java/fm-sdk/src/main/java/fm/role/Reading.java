package fm.role;

import fm.Flexemarkets;
import fm.Tape;
import fm.Desk;
import fm.Page;
import fm.Snapshot;
import fm.model.Allotment;
import fm.model.CallIndicative;
import fm.model.MarketCurve;
import fm.model.MarketPhase;
import fm.model.ClientConnection;
import fm.model.CurrentSession;
import fm.model.Holding;
import fm.model.Market;
import fm.model.Marketplace;
import fm.model.MarketplaceRobot;
import fm.model.Order;
import fm.model.Person;
import fm.model.ReplicationPackage;
import fm.model.Session;
import java.util.List;


/**
 * Everything a connection can be asked, and nothing it can change.
 *
 * <p>The role a caller narrows to when it only observes: a settlement report, a
 * dashboard, a robot deciding what to quote. Declaring {@code Reading} rather
 * than {@link Flexemarkets} says in the signature that the method cannot place
 * an order or open a session, which no comment has to be trusted for.
 *
 * <p>Every read is abstract. An implementation that cannot answer a read has
 * no business claiming this role — the point of the split is that possessing
 * the type means the calls work. The defaults are computed from those reads:
 * the {@code ...Page} reads cut the whole collection as the server would, so
 * they work wherever the read they page does.
 */
public interface Reading {

    /**
     * Every marketplace the caller can see.
     *
     * @return the visible marketplaces, empty if there are none
     */
    List<Marketplace> marketplaces();

    /**
     * The newest {@code limit} marketplaces: the first page of {@link #marketplaces}.
     *
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #marketplacesPage(int, Long)
     */
    default Page<Marketplace> marketplacesPage(int limit) {
        return marketplacesPage(limit, null);
    }

    /**
     * A page of {@link #marketplaces}: {@code GET /marketplaces} with {@code ?limit=} and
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
    default Page<Marketplace> marketplacesPage(int limit, Long before) {
        return Page.of(marketplaces(), Marketplace::id, limit, before);
    }

    /**
     * Each marketplace {@link #marketplaces} lists that has a session, with
     * that session: {@code GET /marketplaces/current-sessions}. One read
     * where {@link #session} would be one per marketplace; a marketplace that
     * has never opened a session is left out.
     *
     * <p>By default, {@link #session} of each marketplace, which is the answer
     * the server gives; the HTTP client asks it once.
     *
     * @return the current sessions, in the order {@link #marketplaces} lists the marketplaces
     */
    default List<CurrentSession> currentSessions() {
        return marketplaces().stream()
                .map(marketplace -> {
                    Session session = session(marketplace.id());
                    return null == session ? null
                            : new CurrentSession(marketplace.id(), session.id(), session.state());
                })
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    /**
     * The current sessions of the newest {@code limit} marketplaces: the
     * first page of {@link #currentSessions}.
     *
     * @param limit how many marketplaces, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older marketplaces remain
     * @see #currentSessionsPage(int, Long)
     */
    default Page<CurrentSession> currentSessionsPage(int limit) {
        return currentSessionsPage(limit, null);
    }

    /**
     * A page of {@link #currentSessions}, paged by marketplace as
     * {@link #marketplacesPage(int, Long)} pages: the current sessions of
     * exactly the marketplaces that page holds. A marketplace on it with no
     * session is left out, so a page can hold fewer rows than {@code limit}
     * and still have a {@link Page#next()} (fm-server P3).
     *
     * <p>By default, {@link #marketplacesPage(int, Long)} and {@link #session}
     * of each marketplace on it; the HTTP client asks the server for the page.
     *
     * @param limit  how many marketplaces, 1 or more; the server answers at most 5,000
     * @param before only marketplaces whose id is below this -- a page's
     *               {@link Page#next()} -- or null for the newest
     * @return the page, with {@link Page#next()} set while older marketplaces remain
     */
    default Page<CurrentSession> currentSessionsPage(int limit, Long before) {
        Page<Marketplace> marketplaces = marketplacesPage(limit, before);
        List<CurrentSession> rows = marketplaces.rows().stream()
                .map(marketplace -> {
                    Session session = session(marketplace.id());
                    return null == session ? null
                            : new CurrentSession(marketplace.id(), session.id(), session.state());
                })
                .filter(java.util.Objects::nonNull)
                .toList();
        return new Page<>(rows, marketplaces.next());
    }

    /**
     * One marketplace by id, with its markets.
     *
     * @param marketplaceId the marketplace to read
     * @return the marketplace
     */
    Marketplace marketplace(long marketplaceId);

    /**
     * The marketplace's markets.
     *
     * @param marketplaceId the marketplace to read
     * @return its markets, in the order the server lists them
     */
    List<Market> markets(long marketplaceId);

    /**
     * The marketplace's market symbols.
     *
     * @param marketplaceId the marketplace to read
     * @return the symbols, one per market
     */
    List<String> symbols(long marketplaceId);

    /**
     * What an indicative call market's book would clear at now: the price and
     * volume a call would make, read on subscribe. The stream then delivers
     * each change as a {@link CallIndicative}; apply those with a higher
     * {@code seq} for the same session.
     *
     * <p>Only for a market that {@link Market#showsIndicative() shows it},
     * while a session is open; the server refuses a sealed market, a
     * continuous one, or no session.
     *
     * @param marketplaceId the marketplace
     * @param marketId      the call market
     * @return the price it would clear at now, or a null price when nothing crosses
     */
    CallIndicative indicative(long marketplaceId, long marketId);

    /**
     * Every replication package this server's release carries, by slug: the
     * packages papers cite, each with every release's verdict on it. Public.
     *
     * <p>A default for implementations that predate it, which refuses.
     *
     * @return the packages, empty if the release carries none
     * @throws UnsupportedOperationException from an implementation that predates it
     */
    default List<ReplicationPackage> replicationPackages() {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " reads no replication packages");
    }

    /**
     * One replication package and its verdicts, newest first: what the page a
     * paper's QR code opens ({@code /r/<slug>}) shows. Public. Every round
     * reproduced is {@code reproduced == rounds} on a verdict.
     *
     * @param slug the name in its page's address
     * <p>A default for implementations that predate it, which refuses.
     *
     * @return the package; the server answers 404 for a slug this release does not carry
     * @throws UnsupportedOperationException from an implementation that predates it
     */
    default ReplicationPackage replicationPackage(String slug) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " reads no replication packages");
    }

    /**
     * Where an LMSR market is on its curve: its price and the next prices
     * each way, shown where a book would be, read on subscribe. The stream
     * then delivers each move as a {@link MarketCurve}; apply those with a
     * higher {@code seq} for the same session.
     *
     * <p>Only for a market that {@link Market#isLmsr() is LMSR}, while a
     * session is open; the server refuses any other market, or no session.
     *
     * <p>A default so that an implementation written before LMSR markets
     * still compiles; the SDK's own client overrides it.
     *
     * @param marketplaceId the marketplace
     * @param marketId      the LMSR market
     * @return where the market is on its curve now
     * @throws UnsupportedOperationException from an implementation that does not override it
     */
    default MarketCurve curve(long marketplaceId, long marketId) {
        throw new UnsupportedOperationException(getClass().getName() + " does not read LMSR curves");
    }

    /**
     * Where a posted market is in its round, with the reader's own place in
     * the shoppers' order, read on subscribe and when shopping begins. The
     * stream then delivers each change as a {@link MarketPhase}; apply those
     * with a higher {@code seq} for the same session.
     *
     * <p>Only for a market that {@link Market#isPosted() is posted}; the server
     * refuses any other market, or a marketplace with no session.
     *
     * <p>A default so that an implementation written before posted markets
     * still compiles; the SDK's own client overrides it.
     *
     * @param marketplaceId the marketplace
     * @param marketId      the posted market
     * @return where the market is now
     * @throws UnsupportedOperationException from an implementation that does not override it
     */
    default MarketPhase marketPhase(long marketplaceId, long marketId) {
        throw new UnsupportedOperationException(getClass().getName() + " does not read posted markets");
    }

    /**
     * The marketplace's sessions.
     *
     * <p>All of them: there is no server-side filter. {@code GET
     * /marketplaces/{id}/sessions} takes no filter -- only paging, which
     * {@link #sessionsPage} sends. Filter the result.
     *
     * @param marketplaceId the marketplace to read
     * @return every session it has ever had, oldest first
     */
    List<Session> sessions(long marketplaceId);

    /**
     * The newest {@code limit} sessions: the first page of {@link #sessions}.
     *
     * @param marketplaceId the marketplace to read
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #sessionsPage(long, int, Long)
     */
    default Page<Session> sessionsPage(long marketplaceId, int limit) {
        return sessionsPage(marketplaceId, limit, null);
    }

    /**
     * A page of {@link #sessions}: {@code GET /marketplaces/{id}/sessions} with {@code ?limit=} and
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
    default Page<Session> sessionsPage(long marketplaceId, int limit, Long before) {
        return Page.of(sessions(marketplaceId), Session::id, limit, before);
    }

    /**
     * The current session, or null when the marketplace has never opened one.
     *
     * @param marketplaceId the marketplace to read
     * @return the current session, or null if there has never been one
     */
    Session session(long marketplaceId);

    /**
     * Orders in the current session.
     *
     * @param marketplaceId the marketplace to read
     * @return the current session's orders, empty if it has none
     */
    List<Order> orders(long marketplaceId);

    /**
     * The newest {@code limit} orders, by order id: the first page of {@link #orders}.
     *
     * @param marketplaceId the marketplace to read
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #ordersPage(long, int, Long)
     */
    default Page<Order> ordersPage(long marketplaceId, int limit) {
        return ordersPage(marketplaceId, limit, null);
    }

    /**
     * A page of {@link #orders}: {@code GET /marketplaces/{id}/orders?cancelled=false} with {@code ?limit=} and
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
    default Page<Order> ordersPage(long marketplaceId, int limit, Long before) {
        return Page.of(orders(marketplaceId), Order::id, limit, before);
    }

    /**
     * Orders from particular sessions, rather than the current one.
     *
     * <p>Answered by a different route from {@link #orders(long)} -- the
     * current-session collection cannot be filtered -- so a study reading a
     * finished run's orders needs this one.
     *
     * @param marketplaceId the marketplace to read
     * @param sessionIds    the sessions to read; empty answers nothing
     * @return their orders
     */
    List<Order> orders(long marketplaceId, List<Long> sessionIds);

    /**
     * Orders in one market, by symbol.
     *
     * <p>The symbol-keyed route answers without the symbol on each order,
     * because the query already fixed it; it is filled in before returning.
     * Unlike {@link #trades(long, String)} the ids are left alone -- an order
     * has its own id, and only a trade carries it in {@code original}.
     *
     * @param marketplaceId the marketplace to read
     * @param symbol        the market's symbol
     * @return that market's orders, each carrying the symbol
     */
    List<Order> orders(long marketplaceId, String symbol);

    /**
     * Trades in one market, in ascending order id.
     *
     * <p>Answered by a symbol-keyed route, so the orders come back without the
     * symbol on them and with the trade id in {@code original}; both are filled
     * in before returning, which is what makes the result usable as a trade
     * list rather than a set of half-populated orders.
     *
     * <p>This is the FM-3 surface ({@code /api/orders-json/symbol-trades}) and
     * its order is the server's, which sorts by order id and nothing else. It
     * is neither chronological by trade time nor most-recent-first, which this
     * said it was: the first element is the lowest id, not the latest trade.
     * Sort by {@code lastModifiedDate} if you want time order.
     *
     * @param marketplaceId the marketplace to read
     * @param symbol        the market's symbol
     * @return that market's trades, in ascending order id
     */
    List<Order> trades(long marketplaceId, String symbol);

    /**
     * Every participant's holding in the current session.
     *
     * @param marketplaceId the marketplace to read
     * @return the current session's holdings
     */
    List<Holding> holdings(long marketplaceId);

    /**
     * Holdings as they stood in particular sessions, rather than now.
     *
     * <p>What a settlement report reads: a finished run's positions are a
     * property of its session, and {@link #holdings(long)} only ever answers
     * for the current one.
     *
     * @param marketplaceId the marketplace to read
     * @param sessionIds    the sessions to read; empty answers nothing
     * @return the holdings as those sessions left them
     */
    List<Holding> holdings(long marketplaceId, List<Long> sessionIds);

    /**
     * The caller's own holding in {@code marketplaceId}.
     *
     * @param marketplaceId the marketplace to read
     * @return the caller's holding
     */
    Holding holding(long marketplaceId);

    /**
     * The holdings CSV, verbatim, as the server renders it.
     *
     * @param marketplaceId the marketplace to export
     * @return the CSV text, unparsed
     */
    String downloadHoldings(long marketplaceId);

    /**
     * The same CSV for particular sessions — a finished run's export, rather
     * than the current one's.
     *
     * @param marketplaceId the marketplace to export
     * @param sessionIds    the sessions to export; empty answers nothing
     * @return the CSV text, unparsed
     */
    String downloadHoldings(long marketplaceId, List<Long> sessionIds);

    /**
     * The opening positions of one allocation.
     *
     * @param marketplaceId the marketplace to read
     * @param allocationId  the allocation whose opening positions to read
     * @return the allotments making up that allocation
     */
    List<Allotment> allotments(long marketplaceId, long allocationId);

    /**
     * Everyone in the caller's account.
     *
     * @return the account's people
     */
    List<Person> users();

    /**
     * The newest {@code limit} people: the first page of {@link #users}.
     *
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #usersPage(int, Long)
     */
    default Page<Person> usersPage(int limit) {
        return usersPage(limit, null);
    }

    /**
     * A page of {@link #users}: {@code GET /users} with {@code ?limit=} and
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
    default Page<Person> usersPage(int limit, Long before) {
        return Page.of(users(), person -> person.id(), limit, before);
    }

    /**
     * Who is attached to the marketplace.
     *
     * <p>All of them, for the reason {@link #sessions} gives: {@code GET
     * /marketplaces/{id}/connections} takes no filter.
     *
     * <p>A connection carries the session it belonged to, so "who was present
     * in that run" is a filter on the result.
     *
     * @param marketplaceId the marketplace to read
     * @return every connection it has recorded
     */
    List<ClientConnection> connections(long marketplaceId);

    /**
     * The newest {@code limit} connections: the first page of {@link #connections}.
     *
     * @param marketplaceId the marketplace to read
     * @param limit         how many, 1 or more; the server answers at most 5,000
     * @return the page, with {@link Page#next()} set while older ones remain
     * @see #connectionsPage(long, int, Long)
     */
    default Page<ClientConnection> connectionsPage(long marketplaceId, int limit) {
        return connectionsPage(marketplaceId, limit, null);
    }

    /**
     * A page of {@link #connections}: {@code GET /marketplaces/{id}/connections} with {@code ?limit=} and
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
    default Page<ClientConnection> connectionsPage(long marketplaceId, int limit, Long before) {
        return Page.of(connections(marketplaceId), ClientConnection::connectionId, limit, before);
    }

    /**
     * Every robot the marketplace's robot host offers, with whether it is
     * enabled here and how a manager has configured its parameters.
     *
     * <p>Readable by participants as well as managers: it is what a launch
     * form is built from. Asks the robot host for its catalogue, so it fails
     * when the host cannot be reached.
     *
     * @param marketplaceId the marketplace to read
     * @return each robot the host offers, enabled here or not
     */
    List<MarketplaceRobot> marketplaceRobots(long marketplaceId);

    /**
     * Resting orders, with the sequence number they were correct as of.
     *
     * <p>The sequence lets a caller reconcile this snapshot against the deltas
     * arriving on the event stream, applying only those newer than the
     * snapshot.
     *
     * @param marketplaceId the marketplace to read
     * @return the resting orders, and the sequence they were correct as of
     */
    Snapshot<List<Order>> activeOrders(long marketplaceId);

    /**
     * The most recent trades, with the sequence they were correct as of.
     *
     * <p>Ordering is the server's and has changed: up to and including
     * fm-server 4.3.1 this answered newest first, later versions answer oldest
     * first. Either way it is the newest {@code size} trades that come back —
     * only their order differs. {@link Tape} sorts what it is given, so a
     * caller seeding a tape through {@link Desk} is unaffected; a caller
     * reading this list directly should not assume one.
     *
     * @param marketplaceId the marketplace to read
     * @param size          how many trades to ask for
     * @return the trades, in the server's order, and their sequence
     */
    Snapshot<List<Order>> recentTrades(long marketplaceId, int size);

    /**
     * The most recent trades, in the server's default quantity.
     *
     * <p>Ordering is the server's and has changed: up to and including
     * fm-server 4.3.1 this answered newest first, later versions answer oldest
     * first. Either way it is the newest {@code size} trades that come back —
     * only their order differs. {@link Tape} sorts what it is given, so a
     * caller seeding a tape through {@link Desk} is unaffected; a caller
     * reading this list directly should not assume one.
     *
     * @param marketplaceId the marketplace to read
     * @return the trades, in the server's order, and their sequence
     */
    Snapshot<List<Order>> recentTrades(long marketplaceId);

    /**
     * One market's most recent trade legs, oldest first, with the sequence
     * they were correct as of: {@code orders?state=TRADED&market=}.
     *
     * <p>What {@link Desk} seeds each tape from. Read for every market at
     * once, a busy market's legs fill the limit and a quiet market's tape
     * comes up empty, though it has traded.
     *
     * @param marketplaceId the marketplace to read
     * @param marketId      the market
     * @param size          how many legs to ask for, two to a trade
     * <p>The default narrows the marketplace-wide read to the market, which
     * answers right for an implementation that holds every trade -- an
     * in-process one -- and lets those that predate this method keep
     * compiling. The HTTP client asks the server for the market's own.
     *
     * @return the legs and their sequence
     */
    default Snapshot<List<Order>> recentTrades(long marketplaceId, long marketId, int size) {
        var all = recentTrades(marketplaceId, size);
        return new Snapshot<>(all.body().stream().filter(o -> o.marketId() == marketId).toList(), all.asOfSeq());
    }
}
