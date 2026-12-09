package fm.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fm.Flexemarkets;

/**
 * A route fm-server has superseded is said once, in the client's log
 * (fm-server#1012).
 *
 * <p>The server marks such a route with {@code Deprecation: @<epoch seconds>}
 * and, where it can name one, {@code Link: <successor>; rel="successor-version"}.
 * The route keeps answering until it is removed, so nothing else tells a
 * robot's owner that their SDK is calling something on its way out.
 */
class SupersededRouteTest {

    private static final String TOKEN =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXZAZGV2In0.c2lnbmF0dXJl";

    /** 2026-10-08T00:00Z, the day fm-sdk 0.4 moved onto the model routes. */
    private static final long SINCE = 1_791_417_600L;

    private HttpServer _server;
    private final List<String> _logged = new CopyOnWriteArrayList<>();
    private final Logger _logger = Logger.getLogger(HttpFlexemarkets.class.getName());
    private final Handler _capture = new Handler() {
        private final SimpleFormatter _formatter = new SimpleFormatter();
        @Override public void publish(LogRecord r) { _logged.add(_formatter.formatMessage(r)); }
        @Override public void flush() { }
        @Override public void close() { }
    };

    /** What the server stamps on the markets route; null for none. */
    private volatile String _deprecation = "@" + SINCE;
    private volatile String _link = "</api/v1/markets>; rel=\"successor-version\"";

    @BeforeEach
    void start() throws IOException {
        _logger.addHandler(_capture);
        _server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        _server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().startsWith("/api/v1/tokens")) {
                _respond(exchange, """
                    {"token":"%s","person":{"id":7,"accountId":1,"email":"dev@dev","roles":["ROLE_USER"]},
                     "account":{"id":1,"name":"dev"}}""".formatted(TOKEN));
                return;
            }
            if (_deprecation != null) exchange.getResponseHeaders().add("Deprecation", _deprecation);
            if (_link != null) exchange.getResponseHeaders().add("Link", _link);
            _respond(exchange, "[]");
        });
        _server.start();
    }

    @AfterEach
    void stop() {
        _logger.removeHandler(_capture);
        if (_server != null) _server.stop(0);
    }

    private static void _respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Flexemarkets _connect() throws IOException {
        return Flexemarkets.connect(TOKEN,
                "http://127.0.0.1:" + _server.getAddress().getPort() + "/api/marketplaces/1",
                "superseded-route-test");
    }

    @Test
    void aSupersededRouteIsSaidOnceWithItsDateAndSuccessor() throws Exception {
        try (var fm = _connect()) {
            fm.markets(1);
            fm.markets(2);
            fm.markets(1);
        }

        assertThat(_logged).containsExactly(
            "fm-server has superseded GET /api/v1/marketplaces/{id}/markets since 2026-10-08; "
                + "its successor is /api/v1/markets. It answers until it is removed: upgrade fm-sdk before then.");
    }

    @Test
    void aSupersededRouteWithNoSuccessorSaysSo() throws Exception {
        _link = "</api/v1/marketplaces/1/markets?page=2>; rel=\"next\"";
        try (var fm = _connect()) {
            fm.markets(1);
        }

        assertThat(_logged).containsExactly(
            "fm-server has superseded GET /api/v1/marketplaces/{id}/markets since 2026-10-08. "
                + "It answers until it is removed: upgrade fm-sdk before then.");
    }

    @Test
    void aRouteNotSupersededSaysNothing() throws Exception {
        _deprecation = null;
        try (var fm = _connect()) {
            fm.markets(1);
        }

        assertThat(_logged).isEmpty();
    }

    @Test
    void aDeprecationWithoutADateIsStillSaid() {
        assertThat(HttpFlexemarkets._deprecationDate("true")).isNull();
        assertThat(HttpFlexemarkets._deprecationDate("@soon")).isNull();
        assertThat(HttpFlexemarkets._deprecationDate("@" + Long.MAX_VALUE)).isNull();
        assertThat(HttpFlexemarkets._supersededWarning("GET /api/v1/x", "true", List.of()))
            .isEqualTo("fm-server has superseded GET /api/v1/x. It answers until it is removed: upgrade fm-sdk before then.");
    }

    @Test
    void numericSegmentsAreOneRoute() {
        assertThat(HttpFlexemarkets._route("/api/v1/marketplaces/12/markets/345/curve"))
            .isEqualTo("/api/v1/marketplaces/{id}/markets/{id}/curve");
        assertThat(HttpFlexemarkets._route("/api/v1/robots/fm-maker-mvo/parameters/v2"))
            .isEqualTo("/api/v1/robots/fm-maker-mvo/parameters/v2");
    }
}
