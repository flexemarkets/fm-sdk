package fm.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fm.Flexemarkets;
import fm.RefreshTokens;
import fm.error.ConfigurationException;

/**
 * A connection given {@link RefreshTokens} renews through it: reads the kept
 * refresh token, exchanges it, and keeps the next, each time.
 *
 * <p>The fm command line keeps one sign-in in a file for every run. Handed the
 * refresh token itself, a connection held the next one in memory, and a second
 * run that renewed meanwhile left it a spent token: presenting it again ends
 * the sign-in. Against a loopback server that takes each refresh token once,
 * as fm-server does.
 */
class KeptRefreshTokenTest {

    private static final String OLD = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJvbGQifQ.b2xk";
    private static final String NEW = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJuZXcifQ.bmV3";
    private static final Pattern REFRESH_TOKEN = Pattern.compile("\"refreshToken\"\\s*:\\s*\"([^\"]*)\"");

    private HttpServer _server;
    /** Each live refresh token, and the access token and next refresh token it is traded for. */
    private final Map<String, String[]> _live = new ConcurrentHashMap<>(Map.of(
            "rt-1", new String[] { OLD, "rt-2" },
            "rt-2", new String[] { OLD, "rt-3" },
            "rt-3", new String[] { NEW, "rt-4" }));
    private final List<String> _renewals = new CopyOnWriteArrayList<>();
    /** Each ask for an impersonation token: its Authorization header, then its body. */
    private final List<String> _grants = new CopyOnWriteArrayList<>();
    /** The account and impersonation token headers on each other call. */
    private final List<String> _actingAs = new CopyOnWriteArrayList<>();
    /** The kept sign-in, as a file would hold it. */
    private final AtomicReference<String> _kept = new AtomicReference<>("rt-1");
    private final RefreshTokens _keeper = exchange -> {
        synchronized (_kept) {
            _kept.set(exchange.renew(_kept.get()));
        }
    };

    @BeforeEach
    void startServer() throws IOException {
        _server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        _server.createContext("/api/v1/tokens/renew", exchange -> {
            Matcher presented = REFRESH_TOKEN.matcher(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String refreshToken = presented.find() ? presented.group(1) : "";
            _renewals.add(refreshToken);
            String[] traded = _live.remove(refreshToken);
            if (traded == null) {
                _respond(exchange, 401, "{\"error\":\"REFRESH_TOKEN_INVALID\",\"message\":\"The refresh token is not a live one\"}");
                return;
            }
            _respond(exchange, 200, """
                {"token":"%s","refreshToken":"%s","person":{"id":7,"accountId":1,"email":"dev@dev"},"account":{"id":1,"name":"dev"}}
                """.formatted(traded[0], traded[1]));
        });
        _server.createContext("/api/v1/impersonation", exchange -> {
            _grants.add(exchange.getRequestHeaders().getFirst("Authorization"));
            _grants.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            _respond(exchange, 200, """
                {"token":"imp-1","accountId":2,"expiresAt":"%s"}
                """.formatted(java.time.Instant.now().plus(java.time.Duration.ofMinutes(15))));
        });
        _server.createContext("/", exchange -> {
            _actingAs.add(exchange.getRequestHeaders().getFirst("X-FM-Account") + " "
                    + exchange.getRequestHeaders().getFirst("X-FM-Impersonation"));
            if (!("Bearer " + NEW).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                _respond(exchange, 401, "{\"error\":\"ACCOUNT_TOKEN_EXPIRED\",\"message\":\"JWT expired for dev@dev\"}");
                return;
            }
            _respond(exchange, 200, "[]");
        });
        _server.start();
    }

    @AfterEach
    void stopServer() {
        _server.stop(0);
    }

    private static void _respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private String _endpoint() {
        return "http://127.0.0.1:" + _server.getAddress().getPort() + "/api/marketplaces/1";
    }

    @Test
    void itSignsInThroughTheKeeperAndKeepsTheNextToken() throws Exception {
        try (Flexemarkets fm = Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test")) {
            assertThat(fm.token().token()).isEqualTo(OLD);
            assertThat(fm.user().id()).isEqualTo(7L);
        }

        assertThat(_renewals).containsExactly("rt-1");
        assertThat(_kept.get()).isEqualTo("rt-2");
    }

    /**
     * Two runs on one sign-in. The first renews when its access token runs
     * out, after the second has renewed since it connected: it must present
     * the token the second kept, not the spent one it was handed.
     */
    @Test
    void aRenewalAfterAnotherRunRenewedPresentsTheTokenThatRunKept() throws Exception {
        try (Flexemarkets first = Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test")) {
            try (Flexemarkets second = Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test")) {
                assertThat(second.token().token()).isEqualTo(OLD);
            }

            assertThat(first.markets(1L)).isEmpty();
            assertThat(first.token().token()).isEqualTo(NEW);
        }

        assertThat(_renewals).as("each refresh token presented once").containsExactly("rt-1", "rt-2", "rt-3");
        assertThat(_kept.get()).isEqualTo("rt-4");
    }

    @Test
    void aKeeperThatDoesNotExchangeIsRefusedAtConnect() {
        assertThatThrownBy(() -> Flexemarkets.connectKept(exchange -> { }, _endpoint(), "kept-test"))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("without exchanging");
    }

    @Test
    void theKeepersOwnFailureComesBackAsItWas() {
        var unreadable = new IOException("login file unreadable");

        assertThatThrownBy(() -> Flexemarkets.connectKept(exchange -> { throw unreadable; }, _endpoint(), "kept-test"))
                .isSameAs(unreadable);
        assertThat(_renewals).isEmpty();
    }

    /** A second exchange in one renewal would spend a token nobody keeps. */
    @Test
    void aKeeperThatExchangesTwiceIsRefusedAndSpendsOneToken() {
        assertThatThrownBy(() -> Flexemarkets.connectKept(exchange -> exchange.renew(exchange.renew("rt-1")),
                _endpoint(), "kept-test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exchanged twice");
        assertThat(_renewals).containsExactly("rt-1");
    }

    @Test
    void aKeeperWithNoTokenKeptIsRefusedBeforeAskingTheServer() {
        assertThatThrownBy(() -> Flexemarkets.connectKept(exchange -> exchange.renew(" "), _endpoint(), "kept-test"))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("no refresh token");
        assertThat(_renewals).isEmpty();
    }

    /**
     * A kept sign-in holds no password, so the administrator gives theirs at
     * connect, and it buys the impersonation token the calls then carry.
     */
    @Test
    void aKeptSignInActsAsAnotherAccountWithThePasswordGiven() throws Exception {
        _kept.set("rt-3");

        try (Flexemarkets fm = Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test", "acme", "secret")) {
            assertThat(fm.markets(1L)).isEmpty();
        }

        assertThat(_renewals).containsExactly("rt-3");
        assertThat(_grants).hasSize(2);
        assertThat(_grants.get(0)).isEqualTo("Bearer " + NEW);
        assertThat(_grants.get(1)).contains("\"account\":\"acme\"").contains("\"currentPassword\":\"secret\"")
                .contains("\"write\":true");
        assertThat(_actingAs).containsExactly("acme imp-1");
    }

    /** Refused before the keeper is asked: a renewal spent on a connection that cannot work is a token lost. */
    @Test
    void aKeptSignInNamingAnAccountWithoutAPasswordIsRefusedAtConnect() {
        assertThatThrownBy(() -> Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test", "acme", " "))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("needs the administrator's password");
        assertThat(_renewals).isEmpty();
        assertThat(_grants).isEmpty();
    }

    /** No account named: the plain kept connection, and the password, if any, goes nowhere. */
    @Test
    void aKeptSignInNamingNoAccountActsAsItself() throws Exception {
        _kept.set("rt-3");

        try (Flexemarkets fm = Flexemarkets.connectKept(_keeper, _endpoint(), "kept-test", null, "secret")) {
            assertThat(fm.markets(1L)).isEmpty();
        }

        assertThat(_grants).isEmpty();
        assertThat(_actingAs).containsExactly("null null");
    }
}
