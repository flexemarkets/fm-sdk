package fm.internal;

import fm.event.FrameUnreadable;
import fm.event.OrderAccepted;
import fm.event.OrderRejected;
import fm.event.OrdersUpdate;
import fm.event.StreamReconnected;
import fm.event.StreamDropped;
import fm.event.Version;
import fm.role.Streaming;
import fm.model.Holding;
import fm.model.Order;
import fm.model.Session;
import fm.Flexemarkets;
import fm.Desk;
import fm.Snapshot;
import fm.Subscription;
import fm.error.ApiException;
import fm.error.AuthenticationException;
import fm.error.ConnectionFailedException;
import fm.error.FlexemarketsException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongBinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;


/**
 * The STOMP client underneath {@link fm.Streaming}: one WebSocket
 * subscription, delivering onto a caller's queue.
 *
 * <p>Internal because it is the implementation. A caller reaches this through
 * {@code listen}, {@code subscribe} or {@code desk}, and holds the
 * {@link Subscription} rather than this type.
 */
public class Events implements Subscription, OrderStream.Listener {

    /**
     * Prefix on the {@code /app} SUBSCRIBE destination selecting fm-server's
     * WS API version. Empty string → V0 ({@code /app/marketplaces/{id}});
     * {@code "/v1"} → V1 ({@code /app/v1/marketplaces/{id}}). V1 omits the
     * bulk ORDERS-UPDATE snapshot on subscribe, keeping inbound frames
     * small. V1 is the default; override with
     * {@code -Dfm.net.ws.api-version=v0} if talking to an old fm-server
     * that doesn't speak V1.
     *
     * <p>NB: V1 SUBSCRIBE delivers an empty ORDERS-UPDATE; consumers that
     * need the active book at startup should fetch it via REST
     * ({@code GET /api/v1/marketplaces/{id}/orders/active}) and reconcile
     * against incoming deltas using the {@code seq} header.
     */
    private static final String API_VERSION_PREFIX = _resolveApiVersionPrefix();

    private static String _resolveApiVersionPrefix() {
        String version = System.getProperty("fm.net.ws.api-version", "v1").trim();
        if ("v0".equalsIgnoreCase(version)) return "";
        if ("v1".equalsIgnoreCase(version)) return "/v1";
        throw new IllegalArgumentException(
                "fm.net.ws.api-version must be 'v0' or 'v1', got: " + version);
    }

    private static final String MESSAGE_TYPE = "message-type";
    private static final String SEQ          = "seq";
    /** fm-server's name for the submission an ORDER-ACCEPTED or ORDER-REJECTED answers. */
    private static final String SUBMISSION_ID = "submission-id";
    /** fm-server's mark on one chunk of a history: {@code <i>/<n>}, 1-based. */
    private static final String HISTORY      = "history";

    private static final String MESSAGE_TYPE_VERSION        = "VERSION";
    private static final String MESSAGE_TYPE_SESSION_LIST   = "SESSION-LIST";
    private static final String MESSAGE_TYPE_SESSION_UPDATE = "SESSION-UPDATE";
    private static final String MESSAGE_TYPE_HOLDING_UPDATE = "HOLDING-UPDATE";
    private static final String MESSAGE_TYPE_ORDERS_UPDATE  = "ORDERS-UPDATE";
    // A call of a call-auction market (fm-server#1036), on the marketplace's
    // topic. Its trades come as an ORDERS-UPDATE of their own.
    private static final String MESSAGE_TYPE_CALL_UPDATE    = "CALL-UPDATE";
    // What an indicative call market would clear at now, on the marketplace's
    // topic; delivered as sent, so a caller keeps the highest seq it has seen.
    private static final String MESSAGE_TYPE_CALL_INDICATIVE = "CALL-INDICATIVE";
    // Where an LMSR market is on its curve, on the marketplace's topic, after
    // each batch that moved it; delivered as sent, ordered by seq.
    private static final String MESSAGE_TYPE_MARKET_CURVE = "MARKET-CURVE";
    // What fm-server answers to the socket that sent an order: refused, or, for
    // a resend of one it already holds, accepted with the order it made then.
    private static final String MESSAGE_TYPE_ORDER_ACCEPTED = "ORDER-ACCEPTED";
    private static final String MESSAGE_TYPE_ORDER_REJECTED = "ORDER-REJECTED";

    /**
     * HTTP status codes by the names fm-server spells them in a socket failure
     * body: Spring's HttpStatus names, for the statuses a refused order comes
     * back with. A name not here is read as a bad request, which is what a
     * refused order is.
     */
    private static final java.util.Map<String, Integer> STATUS_BY_NAME = java.util.Map.ofEntries(
            java.util.Map.entry("BAD_REQUEST", 400), java.util.Map.entry("UNAUTHORIZED", 401),
            java.util.Map.entry("FORBIDDEN", 403), java.util.Map.entry("NOT_FOUND", 404),
            java.util.Map.entry("CONFLICT", 409), java.util.Map.entry("PAYLOAD_TOO_LARGE", 413),
            java.util.Map.entry("UNPROCESSABLE_ENTITY", 422), java.util.Map.entry("TOO_MANY_REQUESTS", 429),
            java.util.Map.entry("INTERNAL_SERVER_ERROR", 500), java.util.Map.entry("SERVICE_UNAVAILABLE", 503));

    private static final TypeReference<Version>    VERSION_TYPE  = new TypeReference<>() {};
    private static final TypeReference<Session[]>  SESSIONS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Session>    SESSION_TYPE  = new TypeReference<>() {};
    private static final TypeReference<Holding>    HOLDING_TYPE  = new TypeReference<>() {};
    private static final TypeReference<fm.model.MarketCall> MARKET_CALL_TYPE = new TypeReference<>() {};
    private static final TypeReference<fm.model.CallIndicative> INDICATIVE_TYPE = new TypeReference<>() {};
    private static final TypeReference<fm.model.MarketCurve> CURVE_TYPE = new TypeReference<>() {};
    private static final TypeReference<Order[]>    ORDERS_TYPE   = new TypeReference<>() {};
    private static final TypeReference<Order>      ORDER_TYPE    = new TypeReference<>() {};

    private final String _wsUrl;
    /** Read on every connect, so a reconnect after the client renewed its sign-in presents the new token. */
    private final Supplier<String> _bearerToken;
    /**
     * Asks the client to sign in again, given the token this stream last
     * presented -- the same check the client's requests make, so a token
     * another caller has just renewed is not renewed twice. False when it cannot.
     */
    private final Predicate<String> _renew;
    /** The Authorization header the last connect presented. */
    private volatile String _presented;
    private final long _marketplaceId;
    private final String _clientDescription;
    private final ObjectMapper _mapper;
    private final BlockingQueue<Object> _queue;

    /**
     * How often a heartbeat goes out, under the 30s this client ADVERTISES in
     * CONNECT so it is never late, and well under the 55 seconds after which
     * Heroku's router closes an idle connection and records an H15.
     */
    static final long HEARTBEAT_INTERVAL_SECONDS = 25;

    /** What this client advertises in CONNECT, and must therefore keep to. */
    static final long ADVERTISED_HEARTBEAT_MS = 30_000;

    /**
     * After this much silence in either direction, Heroku's router closes the
     * connection and records an H15 against the app. Here so the interval
     * above can be tested against the thing it exists to stay under.
     */
    static final long HEROKU_IDLE_TIMEOUT_MS = 55_000;

    /** How long connect() waits for the upgrade, and again for the server's CONNECTED frame. */
    static final long CONNECTED_TIMEOUT_MS = 10_000;

    /**
     * The two waits above, as this instance uses them. Package-private so a
     * test can shorten them: whether a missing CONNECTED is reported, and
     * whether a heartbeat is actually written, cannot otherwise be seen in
     * less than ten and twenty-five seconds.
     */
    long connectedTimeoutMillis = CONNECTED_TIMEOUT_MS;
    long heartbeatIntervalMillis = TimeUnit.SECONDS.toMillis(HEARTBEAT_INTERVAL_SECONDS);

    /** What the server said in refusing a CONNECT, as an ERROR frame; null if it has not. */
    private volatile String _connectRefusal;

    /** The socket in use; package-private so a test can stand one in. */
    volatile WebSocket _webSocket;
    private volatile boolean _closed;

    /**
     * Sends the heartbeats this client promises.
     *
     * <p>IT PROMISED THEM AND NEVER SENT ONE. The CONNECT frame has always
     * carried `heart-beat:30000,30000` -- "I will send every 30s, send me one
     * every 30s" -- and nothing in this class ever wrote to the socket again
     * except SUBSCRIBE. The server's own heartbeats covered for it, so nothing
     * broke; but a robot that idles is relying on the far end to keep its
     * socket alive, and the advertisement was a claim this client could not
     * back. A daemon thread, so it can never hold a JVM open.
     */
    private final ScheduledExecutorService _heartbeats =
            Executors.newSingleThreadScheduledExecutor(r -> {
                var thread = new Thread(r, "fm-sdk-stomp-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
    private volatile ScheduledFuture<?> _heartbeat;

    /*
     * Reconnecting after a drop. The first attempt is at once; each that fails
     * waits longer, doubling from 2 s to a minute, and each wait is drawn from
     * the upper half of its range, so clients dropped together -- every robot
     * in a classroom when fm-server restarts -- do not all come back in the
     * same instant. A fixed 2 s brought them back in step, every one asking for
     * its session's history at once.
     *
     * A connection that falls within a minute of opening counts as an attempt
     * that failed, not a recovery. fm-server closes a session whose history
     * overflows its send buffer; a client that reconnected at once, asked for
     * the same history and was closed again did so every 2 s for as long as it
     * ran.
     */
    static final long RECONNECT_FIRST_PAUSE_MS = 2_000;
    static final long RECONNECT_MAX_PAUSE_MS = 60_000;
    static final long STABLE_CONNECTION_MS = 60_000;

    /** The wait before the next attempt, after {@code failures} in a row (one or more). */
    static long reconnectPause(int failures, LongBinaryOperator draw) {
        return reconnectPause(failures, draw, RECONNECT_MAX_PAUSE_MS);
    }

    /** {@link #reconnectPause(int, LongBinaryOperator)}, waiting at most {@code mostMillis}. */
    static long reconnectPause(int failures, LongBinaryOperator draw, long mostMillis) {
        long ceiling = Math.min(mostMillis, RECONNECT_FIRST_PAUSE_MS << Math.min(failures - 1, 16));
        return draw.applyAsLong(ceiling / 2, ceiling);
    }

    static long reconnectPause(int failures, long mostMillis) {
        return reconnectPause(failures, (lo, hi) -> ThreadLocalRandom.current().nextLong(lo, hi + 1), mostMillis);
    }

    /**
     * The longest wait between attempts: a minute for a subscription; less for
     * a socket orders are waiting on ({@link OrderStream#RECONNECT_MAX_MS}).
     */
    long reconnectMaxPauseMillis = RECONNECT_MAX_PAUSE_MS;

    /** How long a close waits for the server to answer before it hangs up anyway. */
    static final long CLOSE_GRACE_MS = 1_000;

    /** {@link #CLOSE_GRACE_MS}, settable so a test of an unanswered close need not wait a second for each. */
    long closeGraceMillis = CLOSE_GRACE_MS;

    /**
     * The one HTTP client every socket of this stream is opened with, shut
     * down by {@link #close}.
     *
     * <p>EACH CONNECT USED TO BUILD ITS OWN, AND NONE WAS EVER CLOSED. A JDK
     * client keeps a selector thread, and its connection with its buffers,
     * for as long as a socket of it is open, and a close the server never
     * answers leaves the socket open for good: a half-dead connection, a
     * proxy that has stopped forwarding, a server that has gone. Twenty
     * connect/close cycles against such a peer left twenty selector threads
     * that no GC could free. A host that starts and stops robots -- the
     * robots server does it for every user -- leaked one per stop.
     *
     * <p>NORMAL rather than the JDK's default of NEVER, for the same reason
     * the REST client uses it: an edge that upgrades plain HTTP to HTTPS
     * answers the handshake with a 301 the client must follow.
     */
    private final HttpClient _http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Attempts that have failed in a row; with {@link #_connectedAt}, paces {@link #reconnect()}. */
    volatile int _failures;
    /** When the socket last opened ({@link System#nanoTime()}), or {@link Long#MIN_VALUE} before it ever has. */
    volatile long _connectedAt = Long.MIN_VALUE;

    /**
     * One reconnect at a time: onClose and onError can both fire for one drop.
     * Package-private so a test can wait for one to let go before the next drop.
     */
    final java.util.concurrent.atomic.AtomicBoolean _reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean();
    /**
     * A socket that dropped while a reconnect held {@link #_reconnecting}. If
     * it is the one that reconnect opened, the drop is a new outage and is
     * restored once the reconnect lets go; if it is the one being replaced,
     * it is the same outage and is let be.
     */
    private final java.util.concurrent.atomic.AtomicReference<WebSocket> _droppedWhileReconnecting =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final AtomicInteger _subscriptionId = new AtomicInteger(0);

    /** {@code /v1} for fm-server's V1 subscribe, empty for the original one that carries the history. */
    private final String _appPrefix;

    Events(String wsUrl, String bearerToken, long marketplaceId, String clientDescription,
           ObjectMapper mapper, BlockingQueue<Object> queue) {
        this(wsUrl, () -> bearerToken, marketplaceId, clientDescription, mapper, queue, presented -> false);
    }

    Events(String wsUrl, Supplier<String> bearerToken, long marketplaceId, String clientDescription,
           ObjectMapper mapper, BlockingQueue<Object> queue, Predicate<String> renew) {
        this(wsUrl, bearerToken, marketplaceId, clientDescription, mapper, queue, renew, false);
    }

    Events(String wsUrl, Supplier<String> bearerToken, long marketplaceId, String clientDescription,
           ObjectMapper mapper, BlockingQueue<Object> queue, Predicate<String> renew, boolean history) {
        this._wsUrl = wsUrl;
        // The V0 subscribe, whose first ORDERS-UPDATE is the session's whole
        // history; see Streaming.subscribe.
        this._appPrefix = history ? "" : API_VERSION_PREFIX;
        this._bearerToken = bearerToken;
        this._renew = renew;
        this._marketplaceId = marketplaceId;
        this._clientDescription = clientDescription;
        this._mapper = mapper;
        this._queue = queue;
    }

    void connect() {
        try {
            var connectedLatch = new CountDownLatch(1);
            var listener = new StompListener(connectedLatch);
            _connectRefusal = null;

            this._webSocket = _http.newWebSocketBuilder()
                .header("Authorization", _presented = _bearerToken.get())
                .subprotocols("v12.stomp", "v11.stomp", "v10.stomp")
                // join() below has no limit of its own: a server that took the
                // connection and said nothing held the caller for good, and a
                // reconnect too, which then neither retried nor said anything.
                .connectTimeout(Duration.ofMillis(connectedTimeoutMillis))
                .buildAsync(URI.create(_wsUrl), listener)
                .join();

            _sendStompConnect();

            if (!connectedLatch.await(connectedTimeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new ApiException("STOMP CONNECTED frame not received within timeout");
            }
            if (_connectRefusal != null) {
                throw new ApiException("STOMP CONNECT refused: " + _connectRefusal);
            }

            // fm-server publishes broadcasts on the V0 destination paths
            // (/topic/marketplaces/{id}, /user/queue/marketplaces/{id})
            // for both V0 and V1 clients — only the @SubscribeMapping
            // gating the initial snapshot lives at the /v1 prefix. So
            // pub/sub subscriptions stay on V0 paths regardless of the
            // chosen api-version; only the /app destination flips.
            // Mirrors fm-ui's web-socket.service.ts and fm-robots'
            // EventParser pattern.
            _subscribe("/user/queue/marketplaces/" + _marketplaceId);
            _subscribe("/topic/marketplaces/" + _marketplaceId);
            _subscribe("/app" + _appPrefix + "/marketplaces/" + _marketplaceId);

            _startHeartbeats();
            _connectedAt = System.nanoTime();
        } catch (FlexemarketsException e) {
            _closeWebSocket();
            throw e;
        } catch (Exception e) {
            _closeWebSocket();
            throw new ApiException("WebSocket connection failed", e);
        }
    }

    /**
     * Re-establish the stream, retrying until it succeeds or this is closed.
     *
     * <p>Driven from {@link #reconnectInBackground()} rather than by a
     * consumer: whether the socket is up is this class's business, and a
     * consumer that had to run the retry loop would be doing the transport's
     * job on its own thread.
     *
     * <p>Package-private, not private, because {@link Flexemarkets#reconnect()}
     * still lets a caller force one deliberately. That is a different thing
     * from recovering a drop, and only the recovery moved in here.
     */
    void reconnect() throws InterruptedException {
        boolean renewed = false;
        while (!_closed) {
            // Paced by the failures before it: at once after a stream that had
            // held, later and later after attempts that failed or connections
            // that fell straight away (RECONNECT_FIRST_PAUSE_MS).
            if (_failures > 0) {
                _sleep(reconnectPause(_failures, reconnectMaxPauseMillis));
                if (_closed) {
                    return;
                }
            }
            try {
                _closeWebSocket();
                connect();
                _connectedAt = System.nanoTime();
                return;
            } catch (Exception e) {
                // A REJECTED TOKEN IS NOT A BLIP, and retrying it is not
                // patience -- it is a client hammering a server that has
                // already given its final answer. Measured 2026-09-03: one NAT
                // gateway produced 11,918 handshake 401s in two hours, ~100 a
                // minute, against 360 successful connections from every other
                // client combined. Nothing told the operator their token had
                // expired; the loop simply ran.
                //
                // So an auth refusal ends the stream and says why, and every
                // other failure keeps the existing retry: a server restart or
                // a network drop IS a blip and recovering from it is the whole
                // point of this loop.
                // Except once: a client that holds credentials signs in again
                // -- the 24-hour token ran out under a long-running robot --
                // and the next attempt presents the new token. A second
                // refusal is final, as before.
                if (_isAuthRefusal(e) && !renewed && _renew.test(_presented)) {
                    renewed = true;
                    continue;
                }
                if (_isAuthRefusal(e)) {
                    _closed = true;
                    _queue.offer(new StreamDropped(new AuthenticationException(
                        "WebSocket refused: the token was rejected. It has expired or was "
                        + "signed for another server; reconnecting cannot fix it.", e), true));
                    return;
                }
                _failures++;
            }
        }
    }

    /** Wait between reconnect attempts; a test replaces it to record the waits. */
    void _sleep(long millis) throws InterruptedException {
        TimeUnit.MILLISECONDS.sleep(millis);
    }

    /**
     * Whether the handshake was refused for who we are rather than for what
     * the network did.
     *
     * <p>The status is read off the handshake response rather than a message,
     * because the text is the JDK's and could change under us. 403 counts too:
     * a token that is valid but not permitted here will not become permitted
     * by being presented again.
     */
    private static boolean _isAuthRefusal(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof WebSocketHandshakeException handshake) {
                var status = handshake.getResponse().statusCode();
                return status == 401 || status == 403;
            }
            if (cause == cause.getCause()) break;
        }
        return false;
    }

    /**
     * React to a dropped stream by restoring it, off the callback thread.
     *
     * <p>The WebSocket listener must not block, and reconnect() sleeps between
     * attempts. On success a {@link StreamReconnected} goes onto the queue so
     * consumers know their state needs reseeding.
     *
     * <p>Package-private for the same reason {@link #reconnect()} is: the
     * recovery path is otherwise reachable only through a live socket, since
     * the listener that calls it is built inside {@link #connect()}. Driving
     * it directly is what lets StreamReconnectTest cover the behaviour Python
     * and TypeScript have covered all along.
     */
    void reconnectInBackground() {
        reconnectInBackground(_webSocket);
    }

    /** {@link #reconnectInBackground()} for a drop of {@code dropped}. */
    void reconnectInBackground(WebSocket dropped) {
        if (_closed) {
            return;
        }
        if (!_reconnecting.compareAndSet(false, true)) {
            if (dropped != null) {
                _droppedWhileReconnecting.set(dropped);
                // The reconnect may have let go, and looked, since the refusal.
                _takeUpLateDrop();
            }
            return;
        }
        long opened = _connectedAt;
        _failures = opened != Long.MIN_VALUE
                && System.nanoTime() - opened < TimeUnit.MILLISECONDS.toNanos(STABLE_CONNECTION_MS)
            ? _failures + 1 : 0;
        Thread.startVirtualThread(() -> {
            try {
                reconnect();
                if (!_closed) {
                    _queue.offer(new StreamReconnected(_marketplaceId));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                _reconnecting.set(false);
                // The socket this reconnect opened may already have fallen.
                // A drop after the line above starts its own reconnect; one
                // before it was refused, and is taken up here.
                _takeUpLateDrop();
            }
        });
    }

    /**
     * Restore a drop refused while a reconnect held the guard, once none does
     * -- if it was of the socket now in use. Both the reconnect letting go and
     * the refused drop call this, since either can be the last to look; the
     * getAndSet leaves the drop to exactly one of them.
     */
    private void _takeUpLateDrop() {
        if (_reconnecting.get()) {
            return;
        }
        var late = _droppedWhileReconnecting.getAndSet(null);
        if (late != null && late == _webSocket) {
            reconnectInBackground(late);
        }
    }

    @Override
    public void close() {
        if (_closed) return;
        _closed = true;
        _closeWebSocket();
        _heartbeats.shutdownNow();
        _http.shutdownNow();
    }

    /**
     * Whether this stream has stopped for good: closed by its owner, or given
     * up after its token was refused twice. A drop it will recover from is not.
     *
     * @return true once it will deliver nothing more
     */
    @Override
    public boolean isClosed() {
        return _closed;
    }

    /**
     * Send {@code body}, JSON, to an {@code /app} {@code destination} on this
     * connection, from any thread.
     *
     * @param destination where on the server it goes
     * @param body        the JSON it carries
     * @throws ConnectionFailedException while there is no connection to send on
     *         -- before {@link #connect}, after {@link #close}, or between a drop
     *         and the reconnect -- and when the send itself fails
     */
    @Override
    public void send(String destination, String body) {
        var socket = _webSocket;
        if (_closed || socket == null) {
            throw new ConnectionFailedException("The event stream is not connected.");
        }
        var frame = "SEND\ndestination:" + destination + "\ncontent-type:application/json\ncontent-length:"
                + body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + "\n\n" + body + "\0";
        try {
            _write(socket, frame);
        } catch (RuntimeException e) {
            var failed = new ConnectionFailedException("The event stream could not send: " + e.getMessage());
            failed.initCause(e);
            throw failed;
        }
    }

    /**
     * Write one whole message and wait until it has gone.
     *
     * <p>The JDK's WebSocket allows one send at a time and throws on a second
     * while the first is outstanding, so every write -- an order, a heartbeat --
     * goes through here, one after another.
     */
    private synchronized void _write(WebSocket socket, String text) {
        socket.sendText(text, true).join();
    }

    /**
     * Close the current socket, detaching it first.
     *
     * <p>Detached so that its own onClose -- which arrives when the server
     * answers this close -- is recognised as ours and not as a drop. Reported
     * as a drop, a reconnect the caller asked for queued a StreamDropped and
     * started a second reconnect that tore down the socket just opened.
     *
     * <p>Then it hangs up whatever the server does. The close is offered and
     * the server's answer waited for, {@link #closeGraceMillis} at most, and
     * then the socket is aborted, which closes the connection under it. A
     * close alone left the connection open until the server answered, and a
     * server that never answers -- a dead peer, a stalled proxy -- held it,
     * its buffers and its client's selector thread for the life of the
     * process. Abort after a close that was answered does nothing.
     */
    private void _closeWebSocket() {
        _stopHeartbeats();
        var socket = _webSocket;
        _webSocket = null;
        if (socket == null) return;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeGraceMillis);
        try {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(closeGraceMillis, TimeUnit.MILLISECONDS);
            while (!socket.isInputClosed() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Not sent, or not in time: the abort below closes it either way.
        } finally {
            socket.abort();
        }
    }

    /**
     * Begin sending the STOMP heartbeat: a bare end-of-line, which is what the
     * protocol defines a heartbeat to be.
     *
     * <p>Started only after CONNECTED. Before that there is no STOMP session
     * to heartbeat on, and a stray newline into a socket mid-handshake is a
     * frame the server has no reason to expect.
     *
     * <p>Failures are swallowed on purpose. A heartbeat that cannot be written
     * means the socket is gone, and the listener's onClose/onError is what
     * reconnects -- raising from a scheduled task would kill the schedule and
     * report a fault the transport is already handling.
     */
    private void _startHeartbeats() {
        _stopHeartbeats();
        _heartbeat = _heartbeats.scheduleAtFixedRate(() -> {
            var socket = _webSocket;
            if (_closed || socket == null) return;
            try {
                _write(socket, "\n");
            } catch (Exception ignored) {}
        }, heartbeatIntervalMillis, heartbeatIntervalMillis, TimeUnit.MILLISECONDS);
    }

    private void _stopHeartbeats() {
        var running = _heartbeat;
        if (running != null) {
            running.cancel(false);
            _heartbeat = null;
        }
    }

    // --- STOMP frame encoding/decoding ---

    private void _sendStompConnect() {
        var frame = _stompFrame("CONNECT",
            List.of(
                "accept-version:1.2",
                "heart-beat:" + ADVERTISED_HEARTBEAT_MS + "," + ADVERTISED_HEARTBEAT_MS,
                "agent-description:" + _clientDescription,
                "marketplace-id:" + _marketplaceId
            ));
        _webSocket.sendText(frame, true);
    }

    private void _subscribe(String destination) {
        var id = "sub-" + _subscriptionId.getAndIncrement();
        var frame = _stompFrame("SUBSCRIBE",
            List.of("id:" + id, "destination:" + destination));
        _webSocket.sendText(frame, true);
    }

    /** A frame with no body: the client sends only CONNECT and SUBSCRIBE. */
    private static String _stompFrame(String command, List<String> headers) {
        var sb = new StringBuilder();
        sb.append(command).append('\n');
        for (var header : headers) {
            sb.append(header).append('\n');
        }
        sb.append('\n');
        sb.append('\0');
        return sb.toString();
    }

    private void _dispatchStompMessage(String frame, _History history) {
        var lines = frame.split("\n", -1);
        if (lines.length < 2) return;

        var command = lines[0].trim();

        if ("CONNECTED".equals(command)) {
            return; // handled by latch in listener
        }

        if ("ERROR".equals(command)) {
            _queue.offer(new FrameUnreadable("STOMP ERROR: " + frame, null));
            return;
        }

        if (!"MESSAGE".equals(command)) {
            return;
        }

        String messageType = null;
        String submissionId = null;
        String historyMark = null;
        long seq = Snapshot.NO_SEQ;
        int bodyStart = -1;

        for (int i = 1; i < lines.length; i++) {
            var line = lines[i];
            if (line.isEmpty()) {
                bodyStart = i + 1;
                break;
            }
            if (line.startsWith(MESSAGE_TYPE + ":")) {
                messageType = line.substring(MESSAGE_TYPE.length() + 1).trim();
            } else if (line.startsWith(SUBMISSION_ID + ":")) {
                submissionId = line.substring(SUBMISSION_ID.length() + 1).trim();
            } else if (line.startsWith(HISTORY + ":")) {
                historyMark = line.substring(HISTORY.length() + 1).trim();
            } else if (line.startsWith(SEQ + ":")) {
                // Per-marketplace ORDERS-UPDATE sequence number stamped
                // by fm-server (commit c6eea6eca). Used by Desk /
                // Phase 2a snapshot reconciliation. Parse defensively —
                // a malformed value just falls back to NO_SEQ.
                try {
                    seq = Long.parseLong(line.substring(SEQ.length() + 1).trim());
                } catch (NumberFormatException ignored) { /* leave as NO_SEQ */ }
            }
        }

        if (messageType == null || bodyStart < 0) return;

        var bodyBuilder = new StringBuilder();
        for (int i = bodyStart; i < lines.length; i++) {
            if (i > bodyStart) bodyBuilder.append('\n');
            bodyBuilder.append(lines[i]);
        }
        var body = bodyBuilder.toString();
        // strip trailing null byte
        if (body.endsWith("\0")) {
            body = body.substring(0, body.length() - 1);
        }

        try {
            // ORDERS-UPDATE gets wrapped so the seq header reaches
            // consumers; everything else is pushed as the parsed
            // payload directly. This is a breaking change for callers
            // that did `case Order[] orders` — they need to switch to
            // `case OrdersUpdate update` and read update.orders().
            Object event = switch (messageType) {
                case MESSAGE_TYPE_VERSION        -> _mapper.readValue(body, VERSION_TYPE);
                case MESSAGE_TYPE_SESSION_LIST   -> _mapper.readValue(body, SESSIONS_TYPE);
                case MESSAGE_TYPE_SESSION_UPDATE -> _mapper.readValue(body, SESSION_TYPE);
                case MESSAGE_TYPE_HOLDING_UPDATE -> _mapper.readValue(body, HOLDING_TYPE);
                case MESSAGE_TYPE_ORDERS_UPDATE  ->
                    history.add(new OrdersUpdate(_mapper.readValue(body, ORDERS_TYPE), seq), historyMark);
                case MESSAGE_TYPE_CALL_UPDATE    -> _mapper.readValue(body, MARKET_CALL_TYPE);
                case MESSAGE_TYPE_CALL_INDICATIVE -> _mapper.readValue(body, INDICATIVE_TYPE);
                case MESSAGE_TYPE_MARKET_CURVE -> _mapper.readValue(body, CURVE_TYPE);
                case MESSAGE_TYPE_ORDER_ACCEPTED -> new OrderAccepted(submissionId, _mapper.readValue(body, ORDER_TYPE));
                case MESSAGE_TYPE_ORDER_REJECTED -> new OrderRejected(submissionId, _refusal(body));
                default -> null;
            };
            if (event != null) {
                _queue.offer(event);
            }
        } catch (Exception e) {
            _queue.offer(new FrameUnreadable("Failed to parse STOMP message: " + messageType, e));
            // Nothing else answers an order whose acceptance cannot be read: the
            // broadcast may never name it, so it waited as long as the stream
            // stayed up. It may well have been placed, and the message says so.
            if (MESSAGE_TYPE_ORDER_ACCEPTED.equals(messageType) && submissionId != null) {
                _queue.offer(new OrderRejected(submissionId, new ApiException(
                        "The answer to order " + submissionId + " could not be read; it may have been placed", e)));
            }
        }
    }

    /**
     * What REST throws for this socket failure body. The body names its status
     * as an HTTP status name where REST has the code on the response.
     */
    private FlexemarketsException _refusal(String body) {
        int status = 400;
        try {
            var name = _mapper.readTree(body).path("status");
            if (name.isString()) {
                status = STATUS_BY_NAME.getOrDefault(name.asString(), 400);
            }
        } catch (Exception unreadable) {
            // A body that is not JSON is still a refusal; its text says what it can.
        }
        return HttpFlexemarkets._failureFor(status, body);
    }

    /**
     * Reassembles a history fm-server sends in chunks.
     *
     * <p>fm-server sends a history subscribe's orders as one or more
     * ORDERS-UPDATE frames of at most 1 MB, each marked
     * {@code history: <i>/<n>} and all with the same {@code seq}. The caller is
     * promised the history as one update, so chunks 1 to n-1 are held and the
     * n-th delivers them all, in the order sent. A frame with no mark -- every
     * delta, and the whole history from an fm-server older than the chunking --
     * passes through as it came.
     *
     * <p>One per socket: a drop mid-history leaves the part received behind with
     * the dead socket, and the reconnect brings the whole history again.
     */
    static final class _History {
        private static final Pattern MARK = Pattern.compile("(\\d+)/(\\d+)");

        private List<Order> _orders;
        private int _received;
        private int _total;
        private long _seq = Snapshot.NO_SEQ;

        /**
         * The update to deliver for this frame, or null while chunks are still
         * to come.
         *
         * @throws IllegalArgumentException for a mark that is not {@code <i>/<n>}
         *         or a chunk out of turn, discarding the part held
         */
        OrdersUpdate add(OrdersUpdate update, String mark) {
            if (mark == null) return update;
            var matched = MARK.matcher(mark);
            int i = 0;
            int n = 0;
            if (matched.matches()) {
                try {
                    i = Integer.parseInt(matched.group(1));
                    n = Integer.parseInt(matched.group(2));
                } catch (NumberFormatException tooLong) { /* leave as 0/0 */ }
            }
            if (i < 1 || i > n) {
                _discard();
                throw new IllegalArgumentException("history: " + mark + " is not <i>/<n>");
            }
            if (i == 1) {
                _orders = new ArrayList<>();
                _total = n;
                _seq = update.seq();
            } else if (_orders == null || i != _received + 1 || n != _total || update.seq() != _seq) {
                _discard();
                throw new IllegalArgumentException("history chunk " + mark + " (seq " + update.seq()
                        + ") out of turn; the part of the history received is discarded");
            }
            Collections.addAll(_orders, update.orders());
            _received = i;
            if (i < n) return null;
            var orders = _orders.toArray(Order[]::new);
            _discard();
            return new OrdersUpdate(orders, update.seq());
        }

        private void _discard() {
            _orders = null;
            _received = 0;
            _total = 0;
            _seq = Snapshot.NO_SEQ;
        }
    }

    // --- WebSocket.Listener ---

    private class StompListener implements WebSocket.Listener {
        private final CountDownLatch _connectedLatch;
        private final StringBuilder _buffer = new StringBuilder();
        // Chunks of a history arrive on this socket; a drop takes the part
        // received with it.
        private final _History _history = new _History();

        StompListener(CountDownLatch connectedLatch) {
            this._connectedLatch = connectedLatch;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            _buffer.append(data);
            if (last) {
                var frame = _buffer.toString();
                _buffer.setLength(0);

                if (frame.startsWith("CONNECTED")) {
                    _connectedLatch.countDown();
                } else if (frame.startsWith("ERROR") && _connectedLatch.getCount() > 0) {
                    // The answer to CONNECT, and not to wait out the limit for.
                    _connectRefusal = frame.lines().filter(line -> line.startsWith("message:"))
                        .findFirst().map(line -> line.substring("message:".length())).orElse(frame);
                    _connectedLatch.countDown();
                }

                // On this thread, in arrival order. Each frame used to go to a
                // virtual thread of its own, so nothing kept them in sequence:
                // 300 ORDERS-UPDATEs sent 1..300 reached the queue as
                // 9, 21, 13, 18, ... (EventsSocketTest). A Desk read the jumps as
                // gaps and re-fetched its snapshot; a listen() consumer saw a
                // cancel before the order it cancelled. The listener is called
                // one message at a time, and dispatch only parses and offers
                // to the queue, so there is nothing here worth a thread.
                _dispatchStompMessage(frame, _history);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (!_closed && webSocket == _webSocket) {
                _queue.offer(new StreamDropped(
                    new Exception("WebSocket closed: %d %s".formatted(statusCode, reason)), false));
                reconnectInBackground(webSocket);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (webSocket != _webSocket) return; // one this client closed
            _queue.offer(new StreamDropped(error, false));
            reconnectInBackground(webSocket);
        }
    }
}
