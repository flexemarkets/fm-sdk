package fm;

import fm.role.Management;
import fm.role.Reading;
import fm.model.Allotment;
import fm.model.Assets;
import fm.model.ClientConnection;
import fm.model.Holding;
import fm.model.Market;
import fm.model.Marketplace;
import fm.model.Order;
import fm.model.Person;
import fm.model.Security;
import fm.model.Session;
import fm.model.MarketplaceRobot;
import fm.model.RobotParameterConfig;
import fm.model.RobotParameterControl;
import fm.model.Widget;
import fm.model.WidgetPush;
import fm.model.WidgetTarget;
import fm.error.ApiException;
import fm.error.HttpException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The management surface: opening and closing sessions, setting opening
 * positions, and reading them back.
 *
 * <p>This is what running an experiment consists of, as opposed to trading in
 * one, and it is the half of {@code fm-lib-net} the SDK did not have. Every
 * study in fm-robots drives this sequence, which is why they were all still on
 * fm-lib-net -- and, through it, on Spring WebFlux.
 *
 * <p>Asserted against a real loopback server rather than a mocked client,
 * following {@code TokenAuthenticationTest}: what matters here is the request
 * that actually goes out -- its verb, its path, and above all the field names
 * in its body -- and a mock would assert only that the SDK called itself the
 * way the test expected.
 */
class ManagementApiTest {

    private static final String TOKEN =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXZAZGV2In0.c2lnbmF0dXJl";

    private HttpServer _server;
    private final List<String> _requests = new ArrayList<>();
    private final List<String> _bodies = new ArrayList<>();
    private final List<String> _contentTypes = new ArrayList<>();
    private final List<String> _accepts = new ArrayList<>();
    private final List<String> _stray = new ArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        _server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        _server.createContext("/api/v1/tokens", exchange ->
                _respond(exchange, 200, """
                    {"token":"%s",
                     "person":{"id":7,"accountId":1,"email":"dev@dev"},
                     "account":{"id":1,"name":"dev"}}
                    """.formatted(TOKEN)));

        // The V1 routes, each answered only for the verb, path and query this
        // client sends. There is no API root and no V0 route: anything else is
        // recorded as stray and answered 404, so a call that drifted back to
        // either fails here rather than reading a plausible answer.
        _server.createContext("/", exchange -> {
            _record(exchange);
            var method = exchange.getRequestMethod();
            var uri = exchange.getRequestURI().toString();
            var accept = String.valueOf(exchange.getRequestHeaders().getFirst("Accept"));
            var mp = "/api/v1/marketplaces/1";
            switch (method + " " + uri) {
                // A session's lifecycle is its state, PATCHed; echoed back so a
                // test can tell open from close.
                case "PATCH /api/v1/marketplaces/1/sessions/current" -> _respond(exchange, 200,
                        "{\"id\":99,\"marketplaceId\":1,\"state\":%s}".formatted(
                                _stateOf(_bodies.getLast())));
                case "GET /api/v1/marketplaces/1/sessions" -> _respond(exchange, 200,
                        "[{\"id\":300,\"state\":\"CLOSED\"}]");
                case "GET /api/v1/marketplaces/1/connections" -> _respond(exchange, 200,
                        "[{\"id\":9,\"ownerId\":8,\"marketplaceId\":1,\"sessionId\":300}]");
                case "GET /api/v1/marketplaces/1/holdings",
                     "GET /api/v1/marketplaces/1/holdings?sessions=300",
                     "GET /api/v1/marketplaces/1/holdings?sessions=300,301" -> {
                    // One route, two representations: the download is the
                    // same read asked for as CSV.
                    if (accept.contains("text/csv")) {
                        _respondCsv(exchange, "owner,cash\nalice,10000\n");
                    } else {
                        _respond(exchange, 200,
                                "[{\"ownerId\":8,\"name\":\"alice\",\"cash\":10000,\"sessionId\":300}]");
                    }
                }
                // An order keeps its own id; only the symbol is absent.
                case "GET /api/v1/marketplaces/1/orders?state=ACTIVE&symbol=STK" -> _respond(exchange, 200,
                        "[{\"id\":11,\"original\":7,\"units\":5,\"price\":950}]");
                case "GET /api/v1/marketplaces/1/orders?cancelled=false" -> _respond(exchange, 200,
                        "[{\"id\":13,\"original\":13,\"sessionId\":301}]");
                case "GET /api/v1/marketplaces/1/orders?sessions=300" -> _respond(exchange, 200,
                        "[{\"id\":12,\"original\":12,\"sessionId\":300}]");
                // The traded legs answer with the trade id in "original" and
                // no symbol on the order.
                case "GET /api/v1/marketplaces/1/orders?state=TRADED&symbol=STK&limit=5000" -> _respond(exchange, 200,
                        "[{\"id\":0,\"original\":4242,\"units\":5,\"price\":950}]");
                case "GET /api/v1/users" -> _respond(exchange, 200,
                        "[{\"id\":7,\"email\":\"dev@dev\"},{\"id\":8,\"email\":\"t1@dev\"}]");
                case "GET /api/v1/marketplaces/1/allocations/42/allotments",
                     "POST /api/v1/marketplaces/1/allocations" -> _respond(exchange, 200, _allotmentsJson());
                case "POST /api/v1/marketplaces" -> _respond(exchange, 200,
                        "{\"id\":77,\"name\":\"simple-dividend\",\"markets\":[]}");
                // Widgets: a push or a read of all answers with what is stored;
                // a delete answers 204 for the key that exists and an empty
                // 404 for one that does not.
                case "POST /api/v1/marketplaces/1/widgets",
                     "GET /api/v1/marketplaces/1/widgets?participant=all" -> _respond(exchange, 200, _widgetsJson());
                case "DELETE /api/v1/marketplaces/1/widgets/score",
                     "DELETE /api/v1/marketplaces/1/participants/8/widgets/score" -> _respond(exchange, 204, "");
                case "DELETE /api/v1/marketplaces/1/widgets/absent" -> _respond(exchange, 404, "");
                // Robots: the catalogue, and a parameter PUT answered with
                // what was stored -- exposed exactly when the body carried bounds.
                case "GET /api/v1/marketplaces/1/robots" -> _respond(exchange, 200, _robotsJson());
                case "PUT /api/v1/marketplaces/1/robots/fm-maker-mvo/parameters/penalty" -> _respond(exchange, 200,
                        _bodies.getLast().contains("\"open\"")
                                // fm-server 4.61's open control: a ParameterControl with no bounds.
                                ? "{\"id\":4,\"marketplaceId\":1,\"robotId\":\"fm-maker-mvo\",\"paramName\":\"penalty\","
                                  + "\"value\":\"0.03\",\"control\":{\"min\":null,\"max\":null,\"step\":null},\"exposed\":true}"
                                : _bodies.getLast().contains("\"min\"")
                                ? "{\"id\":4,\"marketplaceId\":1,\"robotId\":\"fm-maker-mvo\",\"paramName\":\"penalty\","
                                  + "\"value\":\"0.03\",\"control\":{\"min\":0.01,\"max\":0.05,\"step\":0.01},\"exposed\":true}"
                                : "{\"id\":4,\"marketplaceId\":1,\"robotId\":\"fm-maker-mvo\",\"paramName\":\"penalty\","
                                  + "\"value\":\"0.03\",\"exposed\":false}");
                // A marketplace that is not there: the 404 carries a failure document.
                case "DELETE /api/v1/marketplaces/2/widgets/score" -> _respond(exchange, 404,
                        "{\"error\":\"MARKETPLACE_NOT_FOUND\",\"message\":\"no marketplace 2\",\"status\":\"NOT_FOUND\"}");
                default -> {
                    _stray.add(method + " " + uri);
                    _respond(exchange, 404, "");
                }
            }
        });

        _server.start();
    }

    /** The {@code state} a PATCH body names, as JSON, for the echo. */
    private static String _stateOf(String body) {
        var m = java.util.regex.Pattern.compile("\"state\"\\s*:\\s*(\"[A-Z]+\")").matcher(body);
        return m.find() ? m.group(1) : "null";
    }

    /** One allotment, spelling capital the way the server does: "grants". */
    private static String _allotmentsJson() {
        return """
            [{"id":5,"allocationId":42,"marketplaceId":1,"ownerId":8,"name":"alice",
              "assets":{"cash":10000,"grants":[{"marketId":10,"units":50}]}}]
            """;
    }

    /** One stored widget per scope, as fm-server answers a push or a read of all. */
    private static String _widgetsJson() {
        return """
            [{"createdDate":"2026-10-01T09:00:00","lastModifiedDate":"2026-10-01T09:00:05",
              "id":31,"marketplaceId":1,"scope":"MARKETPLACE","key":"score","title":"Score",
              "content":{"kind":"text","lines":["round 1"]}},
             {"id":32,"marketplaceId":1,"scope":"USER","userId":8,"key":"values",
              "emphasis":"strong","ttlSeconds":60,
              "content":{"kind":"kv","items":[{"label":"value","value":120,"format":"price"}]}}]
            """;
    }

    /**
     * One robot as fm-server's catalogue answers it: a manifest with its
     * parameter groups, and one configured parameter with a control.
     */
    private static String _robotsJson() {
        return """
            [{"manifest":{"id":"fm-maker-mvo","version":"0.11.1","name":"MVO maker",
                          "parameters":{"manager":[{"name":"penalty","type":"option","valueType":"decimal",
                                                    "required":null,"default":"0.03","min":0}],
                                        "user":[]}},
              "enabled":true,
              "configuration":[{"id":4,"marketplaceId":1,"robotId":"fm-maker-mvo","paramName":"penalty",
                                "value":"0.005","control":{"min":0.001,"max":0.009,"step":0.001},
                                "exposed":true}]}]
            """;
    }

    @AfterEach
    void stopServer() {
        if (_server != null) {
            _server.stop(0);
        }
        assertThat(_stray).as("requests to routes 0.4 does not use").isEmpty();
    }

    private void _record(HttpExchange exchange) throws IOException {
        _requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        _bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        _contentTypes.add(exchange.getRequestHeaders().getFirst("Content-Type"));
        _accepts.add(exchange.getRequestHeaders().getFirst("Accept"));
    }

    private static void _respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } else {
            exchange.close();
        }
    }

    private static void _respondCsv(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/csv");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private String _api() {
        return "http://127.0.0.1:" + _server.getAddress().getPort() + "/api";
    }

    private Flexemarkets _connect() throws IOException {
        return Flexemarkets.connect(TOKEN, _api() + "/marketplaces/1", "management-test");
    }

    /** The body of the first request whose method and URI are exactly {@code request}. */
    private String _bodyOf(String request) {
        return _bodies.get(_indexOf(request));
    }

    private int _indexOf(String request) {
        int i = _requests.indexOf(request);
        if (i < 0) {
            throw new AssertionError("no request '" + request + "' in " + _requests);
        }
        return i;
    }

    /**
     * Open, pause and close are one route: the current session, PATCHed with
     * the state it is to be in. The server echoes the state, so the body is
     * what decides which transition happened.
     */
    @Test
    void sessionTransitionsArePatchesOfTheCurrentSessionsState() throws Exception {
        try (Flexemarkets fm = _connect()) {
            assertThat(fm.openSession(1).state()).isEqualTo("OPEN");
            assertThat(fm.pauseSession(1).state()).isEqualTo("PAUSED");
            assertThat(fm.closeSession(1).state()).isEqualTo("CLOSED");
        }

        assertThat(_requests).containsExactly(
                "PATCH /api/v1/marketplaces/1/sessions/current",
                "PATCH /api/v1/marketplaces/1/sessions/current",
                "PATCH /api/v1/marketplaces/1/sessions/current");
        assertThat(_bodies).containsExactly(
                "{\"state\":\"OPEN\"}", "{\"state\":\"PAUSED\"}", "{\"state\":\"CLOSED\"}");
        assertThat(_contentTypes).allSatisfy(t -> assertThat(t).startsWith("application/json"));
    }

    @Test
    void usersAreReadFromTheV1UsersRoute() throws Exception {
        List<Person> users;
        try (Flexemarkets fm = _connect()) {
            users = fm.users();
        }

        assertThat(users).hasSize(2);
        assertThat(users.get(1).email()).isEqualTo("t1@dev");
        assertThat(_requests).containsExactly("GET /api/v1/users");
    }

    @Test
    void allotmentsAreReadFromTheV1RouteForOneAllocation() throws Exception {
        List<Allotment> allotments;
        try (Flexemarkets fm = _connect()) {
            allotments = fm.allotments(1, 42);
        }

        assertThat(allotments).hasSize(1);
        assertThat(allotments.get(0).assets().securities().get(0).units()).isEqualTo(50L);
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/allocations/42/allotments");
    }

    /**
     * The bug this type of test exists to catch, and it is silent: the server
     * reads the positions from {@code grants}. Send {@code securities} instead
     * and it finds none, creates the allocation with cash and no positions, and
     * answers 200. Everything downstream then runs an experiment whose
     * participants hold nothing.
     *
     * <p>{@code Assets.securities} therefore carries {@code @JsonProperty},
     * which binds both directions, and not {@code @JsonAlias}, which binds only
     * on the way in -- invisible until something serializes it, which nothing
     * did until allocate().
     */
    @Test
    void allocateSendsPositionsAsGrants() throws Exception {
        var holding = new Holding(1, 0, 0, 8, "alice", 10000, 10000,
                List.of(new Security(10L, 50L, 50L, 0L, true, true)));

        try (Flexemarkets fm = _connect()) {
            fm.allocate(1, List.of(holding));
        }

        var body = _bodyOf("POST /api/v1/marketplaces/1/allocations");
        assertThat(_contentTypes.get(_indexOf("POST /api/v1/marketplaces/1/allocations")))
                .startsWith("application/json");
        assertThat(body)
                .as("the server reads positions from 'grants'")
                .contains("\"grants\"")
                .doesNotContain("\"securities\"");
        assertThat(body).contains("\"cash\":10000").contains("\"ownerId\":8");
    }

    /** fm-server#1129: a holding's line as it stands goes as the allotment's creditLimit; none sends nothing. */
    @Test
    void allocateCarriesTheCreditLine_andNoneSendsNothing() throws Exception {
        var lent = new Holding(1, 0, 0, 8, "alice", -300, 700, List.of(), 0L, 0L, 1000L, -200L);
        var plain = new Holding(1, 0, 0, 9, "bob", 100, 100, List.of());

        try (Flexemarkets fm = _connect()) {
            fm.allocate(1, List.of(lent, plain));
        }

        var body = _bodyOf("POST /api/v1/marketplaces/1/allocations");
        assertThat(body).contains("\"creditLimit\":800");
        assertThat(body.split("creditLimit", -1)).as("only alice's line").hasSize(2);
    }

    @Test
    void allocateReturnsWhatTheServerCreated() throws Exception {
        var holding = new Holding(1, 0, 0, 8, "alice", 10000, 10000, List.of());

        List<Holding> created;
        try (Flexemarkets fm = _connect()) {
            created = fm.allocate(1, List.of(holding));
        }

        assertThat(_requests).containsExactly("POST /api/v1/marketplaces/1/allocations");
        assertThat(created).hasSize(1);
        var back = created.get(0);
        assertThat(back.ownerId()).isEqualTo(8L);
        assertThat(back.allocationId()).isEqualTo(42L);
        assertThat(back.cash()).isEqualTo(10000L);
        assertThat(back.availableCash())
                .as("an opening position has committed nothing")
                .isEqualTo(10000L);
        assertThat(back.sessionId())
                .as("an allotment predates the session it will be opened under")
                .isZero();
        assertThat(back.securities().get(0).marketId()).isEqualTo(10L);
    }

    @Test
    void aMarketplaceIsCreatedFromItsJsonDefinition() throws Exception {
        Marketplace created;
        try (Flexemarkets fm = _connect()) {
            created = fm.createMarketplaceFromJson(
                    "{\"name\":\"simple-dividend\",\"markets\":[{\"symbol\":\"STK\"}]}");
        }

        assertThat(created.id()).isEqualTo(77L);
        assertThat(_requests).contains("POST /api/v1/marketplaces");
        assertThat(_bodyOf("POST /api/v1/marketplaces"))
                .as("the definition is forwarded, not rebuilt")
                .contains("\"STK\"");
    }

    /**
     * Parsed before it is sent, so a malformed definition fails here rather
     * than as a 400 whose message is about a document the caller cannot see.
     */
    @Test
    void malformedMarketplaceJsonFailsBeforeAnyRequest() throws Exception {
        try (Flexemarkets fm = _connect()) {
            assertThatThrownBy(() -> fm.createMarketplaceFromJson("{not json"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("not valid JSON");
        }

        assertThat(_requests).noneSatisfy(r -> assertThat(r).contains("POST /api/v1/marketplaces"));
    }

    /**
     * A settlement reads a finished run's positions, which belong to its
     * session rather than to now.
     */
    @Test
    void holdingsCanBeReadForParticularSessions() throws Exception {
        List<Holding> holdings;
        try (Flexemarkets fm = _connect()) {
            holdings = fm.holdings(1, List.of(300L, 301L));
        }

        assertThat(holdings).singleElement()
                .satisfies(h -> assertThat(h.sessionId()).isEqualTo(300L));
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/holdings?sessions=300,301");
    }

    /** An empty filter means "now", not "no sessions" — and asks for no filter. */
    @Test
    void anEmptySessionFilterFallsBackToTheCurrentHoldings() throws Exception {
        try (Flexemarkets fm = _connect()) {
            fm.holdings(1, List.of());
        }

        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/holdings");
    }

    /**
     * Sessions and connections are never filtered server-side, and the SDK no
     * longer pretends otherwise.
     *
     * <p>This test used to assert the opposite: that {@code sessions(1, ids)}
     * put {@code ?sessionIds=300,301} on the wire. It did -- and the server
     * ignored it. {@code GET /marketplaces/{id}/sessions} and
     * {@code /connections} accept only {@code format}, so the answer was the
     * whole history looking like a filtered one. Asserting the request without
     * asserting the response is how a defect becomes a requirement.
     */
    @Test
    void sessionsAndConnectionsAreNeverFilteredOnTheWire() throws Exception {
        try (Flexemarkets fm = _connect()) {
            fm.sessions(1);
            fm.connections(1);
        }

        // Both on V1, and with no query at all: V1 needs no format= to avoid
        // HAL, and has no filter on either for one to pretend to be.
        assertThat(_requests).containsExactly(
                "GET /api/v1/marketplaces/1/sessions",
                "GET /api/v1/marketplaces/1/connections");
    }

    /**
     * The holdings download spells it {@code sessions}, and is the holdings
     * read itself asked for as CSV -- V1 has no {@code /downloads}.
     */
    @Test
    void theHoldingsDownloadFiltersOnSessions() throws Exception {
        try (Flexemarkets fm = _connect()) {
            fm.downloadHoldings(1, List.of(300L));
        }

        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/holdings?sessions=300");
        assertThat(_accepts.get(0)).contains("text/csv");
    }

    /**
     * A connection belongs to a session, and that is how a study works out who
     * was present in a run. The record had no such component until 0.0.11, so
     * every connection read as belonging to none.
     */
    @Test
    void aConnectionCarriesItsSession() throws Exception {
        List<ClientConnection> connections;
        try (Flexemarkets fm = _connect()) {
            connections = fm.connections(1);
        }

        assertThat(connections).singleElement()
                .satisfies(c -> assertThat(c.sessionId()).isEqualTo(300L));
    }

    /**
     * Tape come back with the trade id in {@code original} and no symbol,
     * because the query already fixed it. Both are filled in, so the result is
     * a trade list rather than half-populated orders.
     */
    @Test
    void tradesCarryTheirIdAndSymbol() throws Exception {
        List<Order> trades;
        try (Flexemarkets fm = _connect()) {
            trades = fm.trades(1, "STK");
        }

        assertThat(trades).singleElement().satisfies(t -> {
            assertThat(t.id()).as("the trade id, taken from original").isEqualTo(4242L);
            assertThat(t.symbol()).isEqualTo("STK");
        });
        assertThat(_requests).containsExactly(
                "GET /api/v1/marketplaces/1/orders?state=TRADED&symbol=STK&limit=5000");
    }

    /**
     * Orders from a finished run are the marketplace's orders filtered on
     * {@code sessions}. Unfiltered, the read is the current session's, so
     * dropping the filter would silently answer about now.
     */
    @Test
    void ordersCanBeReadForParticularSessions() throws Exception {
        List<Order> orders;
        try (Flexemarkets fm = _connect()) {
            orders = fm.orders(1, List.of(300L));
        }

        assertThat(orders).singleElement()
                .satisfies(o -> assertThat(o.sessionId()).isEqualTo(300L));
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/orders?sessions=300");
    }

    /**
     * The symbol is filled in, and the id is not touched -- the difference from
     * {@link #tradesCarryTheirIdAndSymbol()}. An order has its own id; only a
     * trade carries it in {@code original}, and copying that here would give
     * every order the id of the order it was matched against.
     */
    @Test
    void symbolOrdersKeepTheirOwnId() throws Exception {
        List<Order> orders;
        try (Flexemarkets fm = _connect()) {
            orders = fm.orders(1, "STK");
        }

        assertThat(orders).singleElement().satisfies(o -> {
            assertThat(o.id()).as("the order's own id, not original").isEqualTo(11L);
            assertThat(o.original()).isEqualTo(7L);
            assertThat(o.symbol()).isEqualTo("STK");
        });
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/orders?state=ACTIVE&symbol=STK");
    }

    /** An empty filter means "now", and asks for no filter at all. */
    @Test
    void anEmptyFilterFallsBackToTheUnfilteredRoute() throws Exception {
        try (Flexemarkets fm = _connect()) {
            fm.downloadHoldings(1, List.of());
        }

        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/holdings");
    }

    /** A CSV, returned as-is. Parsing it as JSON would fail on the header row. */
    @Test
    void downloadHoldingsReturnsTheCsvVerbatim() throws Exception {
        String csv;
        try (Flexemarkets fm = _connect()) {
            csv = fm.downloadHoldings(1);
        }

        assertThat(csv).isEqualTo("owner,cash\nalice,10000\n");
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/holdings");
        assertThat(_accepts.get(0)).contains("text/csv");
    }

    /**
     * An upload is an allocation, sent as the file itself: the CSV is the
     * body, {@code Content-Type: text/csv}, not a multipart form wrapping it.
     */
    @Test
    void uploadHoldingsPostsTheRawCsvAsAnAllocation(@TempDir Path dir) throws Exception {
        var csv = dir.resolve("holdings.csv");
        Files.writeString(csv, "owner,cash\nalice,10000\n");

        List<Holding> created;
        try (Flexemarkets fm = _connect()) {
            created = fm.uploadHoldings(1, csv);
        }

        assertThat(_requests).containsExactly("POST /api/v1/marketplaces/1/allocations");
        assertThat(_contentTypes.get(0)).startsWith("text/csv");
        assertThat(_bodyOf("POST /api/v1/marketplaces/1/allocations"))
                .as("the file verbatim, with no multipart envelope")
                .isEqualTo("owner,cash\nalice,10000\n");
        assertThat(created).hasSize(1);
        assertThat(created.get(0).allocationId()).isEqualTo(42L);
    }

    /**
     * A list goes up as one JSON array, whatever its length -- the server's
     * rate limit counts requests, and sixty single pushes at session open is
     * what it is there to refuse. The target travels nested, as the server
     * reads it, and a marketplace target carries no userId.
     */
    @Test
    void pushWidgetsPostsOneArray() throws Exception {
        var pushes = List.of(
                new WidgetPush(new WidgetTarget("MARKETPLACE", null), "score", "Score", null, null,
                        Map.of("kind", "text", "lines", List.of("round 1"))),
                new WidgetPush(new WidgetTarget("USER", 8L), "values", null, "strong", 60,
                        Map.of("kind", "kv", "items", List.of(Map.of("label", "value", "value", 120)))));

        List<Widget> stored;
        try (Flexemarkets fm = _connect()) {
            stored = fm.pushWidgets(1, pushes);
        }

        assertThat(_requests).containsOnlyOnce("POST /api/v1/marketplaces/1/widgets");
        var body = _bodyOf("POST /api/v1/marketplaces/1/widgets").replace(" ", "");
        assertThat(body).startsWith("[").endsWith("]")
                .contains("\"target\":{\"scope\":\"USER\",\"userId\":8}")
                .contains("\"target\":{\"scope\":\"MARKETPLACE\"}")
                .contains("\"ttlSeconds\":60")
                .contains("\"lines\":[\"round1\"]");

        assertThat(stored).hasSize(2);
        assertThat(stored.get(0).id()).isEqualTo(31L);
        assertThat(stored.get(0).lastModifiedDate()).isEqualTo(Instant.parse("2026-10-01T09:00:05Z"));
        assertThat(stored.get(1).userId()).isEqualTo(8L);
        assertThat(stored.get(1).ttlSeconds()).isEqualTo(60);
    }

    @Test
    void allWidgetsReadsTheManagerRoute() throws Exception {
        List<Widget> all;
        try (Flexemarkets fm = _connect()) {
            all = fm.allWidgets(1);
        }

        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/widgets?participant=all");
        assertThat(all).extracting(Widget::key).containsExactly("score", "values");
        assertThat(all.get(1).content()).containsEntry("kind", "kv");
    }

    /**
     * The catalogue reads as the server sends it: the manifest's groups, the
     * default spelled {@code default}, a null {@code required} as false, a
     * group the manifest leaves out as empty, and the control's decimals
     * exactly.
     */
    @Test
    void marketplaceRobotsReadsTheCatalogue() throws Exception {
        List<MarketplaceRobot> robots;
        try (Flexemarkets fm = _connect()) {
            robots = fm.marketplaceRobots(1);
        }

        assertThat(_requests).contains("GET /api/v1/marketplaces/1/robots");
        assertThat(robots).hasSize(1);
        var robot = robots.get(0);
        assertThat(robot.enabled()).isTrue();
        assertThat(robot.manifest().id()).isEqualTo("fm-maker-mvo");
        var penalty = robot.manifest().parameters().manager().get(0);
        assertThat(penalty.defaultValue()).isEqualTo("0.03");
        assertThat(penalty.required()).isFalse();
        assertThat(penalty.max()).isNull();
        assertThat(robot.manifest().parameters().platform()).isEmpty();
        var config = robot.configuration().get(0);
        assertThat(config.exposed()).isTrue();
        assertThat(config.value()).isEqualTo("0.005");
        assertThat(config.control().max()).isEqualByComparingTo(new BigDecimal("0.009"));
    }

    /**
     * A fixed parameter sends the value alone; the server reads any bound as
     * a control, so sending nulls for them would not be the same request.
     */
    @Test
    void configureRobotParameterFixesWithoutAControl() throws Exception {
        RobotParameterConfig stored;
        try (Flexemarkets fm = _connect()) {
            stored = fm.configureRobotParameter(1, "fm-maker-mvo", "penalty", "0.03", null);
        }

        var request = "PUT /api/v1/marketplaces/1/robots/fm-maker-mvo/parameters/penalty";
        assertThat(_requests).containsOnlyOnce(request);
        assertThat(_bodyOf(request).replace(" ", "")).isEqualTo("{\"value\":\"0.03\"}");
        assertThat(stored.exposed()).isFalse();
        assertThat(stored.control()).isNull();
    }

    @Test
    void configureRobotParameterSendsTheControlFlat() throws Exception {
        RobotParameterConfig stored;
        try (Flexemarkets fm = _connect()) {
            stored = fm.configureRobotParameter(1, "fm-maker-mvo", "penalty", "0.03",
                    new RobotParameterControl(new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("0.01")));
        }

        var body = _bodyOf("PUT /api/v1/marketplaces/1/robots/fm-maker-mvo/parameters/penalty").replace(" ", "");
        assertThat(body).isEqualTo("{\"value\":\"0.03\",\"min\":0.01,\"max\":0.05,\"step\":0.01}");
        assertThat(stored.exposed()).isTrue();
        assertThat(stored.control().min()).isEqualByComparingTo(new BigDecimal("0.01"));
    }

    /**
     * A control with no bounds opens the parameter for participants to choose
     * (fm-server 4.61). The server reads no bounds as fixed unless the body
     * says {@code open}, so without it the manager's open became a fix.
     */
    @Test
    void configureRobotParameterOpensAControlWithNoBounds() throws Exception {
        RobotParameterConfig stored;
        try (Flexemarkets fm = _connect()) {
            stored = fm.configureRobotParameter(1, "fm-maker-mvo", "penalty", "0.03",
                    new RobotParameterControl(null, null, null));
        }

        var body = _bodyOf("PUT /api/v1/marketplaces/1/robots/fm-maker-mvo/parameters/penalty").replace(" ", "");
        assertThat(body).isEqualTo("{\"value\":\"0.03\",\"open\":true}");
        assertThat(stored.exposed()).isTrue();
        assertThat(stored.control()).isEqualTo(new RobotParameterControl(null, null, null));
    }

    /**
     * 204 is removed and an empty 404 is nothing to remove: both are answers,
     * and a robot clearing a key it may never have pushed should not have to
     * catch an exception to find out which.
     */
    @Test
    void removeWidgetAnswersWhetherAnythingWasThere() throws Exception {
        try (Flexemarkets fm = _connect()) {
            assertThat(fm.removeWidget(1, "score")).isTrue();
            assertThat(fm.removeWidget(1, "absent")).isFalse();
            assertThat(fm.removeWidget(1, "score", 8)).isTrue();
        }

        assertThat(_requests)
                .contains("DELETE /api/v1/marketplaces/1/widgets/score")
                .contains("DELETE /api/v1/marketplaces/1/widgets/absent")
                .contains("DELETE /api/v1/marketplaces/1/participants/8/widgets/score");
    }

    /**
     * A 404 carrying a failure document is not "nothing there" -- it is a
     * marketplace that does not exist, and reading it as false would let a
     * robot pointed at the wrong marketplace believe its clean-up worked.
     */
    @Test
    void removeWidgetRaisesA404ThatSaysSomethingElse() throws Exception {
        try (Flexemarkets fm = _connect()) {
            assertThatThrownBy(() -> fm.removeWidget(2, "score"))
                    .isInstanceOf(HttpException.class)
                    .satisfies(e -> assertThat(((HttpException) e).statusCode()).isEqualTo(404));
        }
    }

    /**
     * What the roles buy: an implementation models what it can do, and the type
     * says so.
     *
     * <p>This used to build a fake that implemented the whole interface and
     * assert that the management methods threw at runtime, because they were
     * defaults. There are no such defaults now. A reader that cannot manage
     * does not implement {@link Management}, so the compiler refuses the call
     * and no test can reach it -- which is the improvement, and also why the
     * old assertion has nothing left to assert.
     *
     * <p>What is worth holding still is that narrowing works at all: a reader
     * can be written without stubbing sixty methods, and it is not a manager.
     */
    @Test
    void anImplementationCanModelReadingAlone() {
        Reading reader = new Reading() {
            public List<Marketplace> marketplaces() { return List.of(); }
            public Marketplace marketplace(long id) { return null; }
            public List<Market> markets(long id) { return List.of(); }
            public List<String> symbols(long id) { return List.of(); }
            public fm.model.CallIndicative indicative(long id, long marketId) { return null; }
            public List<Session> sessions(long id) { return List.of(); }
            public List<Session> sessions(long id, List<Long> s) { return List.of(); }
            public Session session(long id) { return null; }
            public List<Order> orders(long id) { return List.of(); }
            public List<Order> orders(long id, List<Long> s) { return List.of(); }
            public List<Order> orders(long id, String symbol) { return List.of(); }
            public List<Order> trades(long id, String symbol) { return List.of(); }
            public List<Holding> holdings(long id) { return List.of(); }
            public List<Holding> holdings(long id, List<Long> s) { return List.of(); }
            public Holding holding(long id) { return null; }
            public String downloadHoldings(long id) { return ""; }
            public String downloadHoldings(long id, List<Long> s) { return ""; }
            public List<Allotment> allotments(long id, long allocationId) { return List.of(); }
            public List<Person> users() { return List.of(); }
            public List<ClientConnection> connections(long id) { return List.of(); }
            public List<ClientConnection> connections(long id, List<Long> s) { return List.of(); }
            public List<MarketplaceRobot> marketplaceRobots(long id) { return List.of(); }
            public Snapshot<List<Order>> activeOrders(long id) { return null; }
            public Snapshot<List<Order>> recentTrades(long id, int size) { return null; }
            public Snapshot<List<Order>> recentTrades(long id) { return null; }
        };

        assertThat(reader.markets(1)).isEmpty();
        assertThat(reader)
                .as("a reader is not a manager, and the type is where that is said")
                .isNotInstanceOf(Management.class)
                .isNotInstanceOf(Flexemarkets.class);
    }

    /** As with holdings: no sessions named means the current session, asked for with no filter. */
    @Test
    void anEmptyOrdersFilterFallsBackToTheUnfilteredRoute() throws Exception {
        List<Order> orders;
        try (Flexemarkets fm = _connect()) {
            orders = fm.orders(1, List.of());
        }

        assertThat(orders).extracting(Order::id).containsExactly(13L);
        assertThat(_requests).containsExactly("GET /api/v1/marketplaces/1/orders?cancelled=false");
    }

    /** A file that cannot be read is named, and nothing is sent. */
    @Test
    void aCsvThatCannotBeReadIsNamedAndNothingIsSent(@TempDir Path dir) throws Exception {
        var missing = dir.resolve("absent.csv");

        try (Flexemarkets fm = _connect()) {
            org.assertj.core.api.Assertions.assertThatExceptionOfType(ApiException.class)
                .isThrownBy(() -> fm.uploadHoldings(1, missing))
                .withMessage("Failed to read " + missing);
        }
        assertThat(_requests).isEmpty();
    }

    /**
     * A widget's content is the caller's map, so it can hold something JSON
     * cannot carry -- here a map that contains itself. That is reported as
     * the request it is, before anything is sent, and not as a failure of the
     * response.
     */
    @Test
    void aWidgetThatCannotBeWrittenAsJsonIsRefusedBeforeSending() throws Exception {
        var content = new java.util.HashMap<String, Object>();
        content.put("kind", "text");
        content.put("self", content);
        var unwritable = List.of(new WidgetPush(new WidgetTarget("MARKETPLACE", null), "score", "Score", null, null,
                content));

        try (Flexemarkets fm = _connect()) {
            org.assertj.core.api.Assertions.assertThatExceptionOfType(ApiException.class)
                .isThrownBy(() -> fm.pushWidgets(1, unwritable))
                .withMessage("Failed to serialize request body");
        }
        assertThat(_requests).isEmpty();
    }

}
