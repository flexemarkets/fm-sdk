package fm.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fm.Snapshot;
import fm.error.AuthenticationException;
import fm.event.FrameUnreadable;
import fm.event.OrdersUpdate;
import fm.event.StreamDropped;
import fm.event.StreamReconnected;
import fm.model.Holding;

/**
 * {@link Events} against a real WebSocket: the handshake, the STOMP frames it
 * sends, the frames it reads, and what a server closing the socket does.
 *
 * <p>StreamReconnectTest stubs {@code connect()}, so connect, onText and the
 * frame dispatch are tested here. The server here is the least of RFC 6455 that
 * a STOMP client needs: the handshake, text and continuation frames, close.
 */
class EventsSocketTest {

    private static final long MP = 7L;

    private _Server server;
    private Events events;
    private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();

    @BeforeEach
    void start() throws IOException {
        server = new _Server();
    }

    @AfterEach
    void stop() throws IOException {
        if (events != null) events.close();
        server.close();
    }

    private Events connected() {
        events = new Events(server.url(), "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue);
        events.connect();
        return events;
    }

    /**
     * Reconnect pauses of tens of milliseconds. A drop straight after a
     * connect counts as a failed attempt, so a test about what a reconnect
     * delivers otherwise sits out a real 1-2 s back-off first. The tests of
     * the waiting itself do not use this.
     */
    private void quickReconnects() {
        events.reconnectMaxPauseMillis = 50;
    }

    private Object next() throws InterruptedException {
        Object event = queue.poll(5, TimeUnit.SECONDS);
        assertThat(event).as("an event within 5 s").isNotNull();
        return event;
    }

    static String message(String type, String extraHeader, String body) {
        return "MESSAGE\ndestination:/user/queue/marketplaces/7\nmessage-type:" + type + "\n"
                + (extraHeader == null ? "" : extraHeader + "\n") + "\n" + body + "\0";
    }

    @Test
    @Timeout(20)
    void connectingPresentsTheTokenAndSubscribesToTheMarketplace() throws Exception {
        connected();

        _Connection socket = server.connection(0);
        assertThat(socket.headers.get("authorization")).isEqualTo("Bearer the-token");

        String connect = socket.received(0);
        assertThat(connect).startsWith("CONNECT\n")
                .contains("heart-beat:30000,30000")
                .contains("agent-description:fm-sdk-test")
                .contains("marketplace-id:7");

        assertThat(socket.awaitReceived(4)).as("CONNECT then three SUBSCRIBEs").isTrue();
        assertThat(socket.received(1)).contains("destination:/user/queue/marketplaces/7");
        assertThat(socket.received(2)).contains("destination:/topic/marketplaces/7");
        assertThat(socket.received(3)).contains("destination:/app/v1/marketplaces/7");
    }

    /**
     * fm-server's original subscribe: its first ORDERS-UPDATE is the whole
     * session, and it is the participant's only route to the history -- the REST
     * read is a manager's -- so the destination must be the V0 one.
     */
    @Test
    @Timeout(20)
    void aHistorySubscribeAsksForTheSessionsOrders() throws Exception {
        try (var fm = client(); fm.Subscription subscription = fm.subscribe(MP, queue, true)) {
            _Connection socket = server.connection(0);
            assertThat(socket.awaitReceived(4)).as("CONNECT then three SUBSCRIBEs").isTrue();
            assertThat(socket.received(3)).contains("destination:/app/marketplaces/7\n");
        }
    }

    @Test
    @Timeout(20)
    void anOrdersUpdateArrivesWithItsSequenceNumber() throws Exception {
        connected();

        server.connection(0).send(message("ORDERS-UPDATE", "seq:41",
                "[{\"id\":5,\"type\":\"LIMIT\",\"side\":\"BUY\",\"units\":2,\"price\":300}]"));

        OrdersUpdate update = (OrdersUpdate) next();
        assertThat(update.seq()).isEqualTo(41);
        assertThat(update.orders()).hasSize(1);
        assertThat(update.orders()[0].id()).isEqualTo(5L);
    }

    private Events historyConnected() {
        events = new Events(server.url(), () -> "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER,
                queue, presented -> false, true);
        events.connect();
        return events;
    }

    private static String chunk(long seq, String mark, long... ids) {
        var orders = java.util.Arrays.stream(ids)
                .mapToObj(id -> "{\"id\":" + id + ",\"consumer\":0}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        return message("ORDERS-UPDATE", "seq:" + seq + "\nhistory:" + mark, orders);
    }

    private static long[] ids(Object update) {
        return java.util.Arrays.stream(((OrdersUpdate) update).orders()).mapToLong(o -> o.id()).toArray();
    }

    @Test
    @Timeout(20)
    void aHistoryThatFitsOneChunkIsDeliveredAsItCame() throws Exception {
        historyConnected();

        server.connection(0).send(chunk(8, "1/1", 5, 6));

        OrdersUpdate update = (OrdersUpdate) next();
        assertThat(update.seq()).isEqualTo(8);
        assertThat(ids(update)).containsExactly(5, 6);
    }

    /** An fm-server older than the chunking sends the history as one frame with no mark. */
    @Test
    @Timeout(20)
    void aHistoryWithNoMarkIsDeliveredAsItCame() throws Exception {
        historyConnected();

        server.connection(0).send(message("ORDERS-UPDATE", "seq:8",
                "[{\"id\":5,\"consumer\":0},{\"id\":6,\"consumer\":5}]"));

        OrdersUpdate update = (OrdersUpdate) next();
        assertThat(update.seq()).isEqualTo(8);
        assertThat(ids(update)).containsExactly(5, 6);
    }

    /**
     * fm-server sends a long history as frames of at most 1 MB. The caller is
     * promised the history as the first update; three updates would hand it a
     * third of the session and two deltas that are not deltas.
     */
    @Test
    @Timeout(20)
    void aHistoryInChunksIsDeliveredAsOneUpdateInTheOrderSent() throws Exception {
        historyConnected();
        var socket = server.connection(0);

        socket.send(chunk(8, "1/3", 5, 6));
        socket.send(chunk(8, "2/3", 7));
        socket.send(chunk(8, "3/3", 8, 9));
        socket.send(chunk(9, "1/1", 10).replace("\nhistory:1/1", ""));

        OrdersUpdate history = (OrdersUpdate) next();
        assertThat(history.seq()).isEqualTo(8);
        assertThat(ids(history)).containsExactly(5, 6, 7, 8, 9);
        OrdersUpdate delta = (OrdersUpdate) next();
        assertThat(delta.seq()).isEqualTo(9);
        assertThat(ids(delta)).containsExactly(10);
    }

    /**
     * Every chunk carries the history's seq. Delivered one by one, the second
     * repeats it -- a Desk skips a repeated seq as already applied, and anything
     * counting seqs reads it as out of order.
     */
    @Test
    @Timeout(20)
    void historyChunksReachTheCallerWithNoRepeatedSequenceNumber() throws Exception {
        historyConnected();
        var socket = server.connection(0);

        socket.send(chunk(8, "1/2", 5));
        socket.send(chunk(8, "2/2", 6));
        socket.send(message("ORDERS-UPDATE", "seq:9", "[{\"id\":7,\"consumer\":0}]"));

        assertThat(((OrdersUpdate) next()).seq()).isEqualTo(8);
        assertThat(((OrdersUpdate) next()).seq()).isEqualTo(9);
        assertThat(queue.poll(300, TimeUnit.MILLISECONDS)).as("nothing more").isNull();
    }

    /**
     * The reconnect sends the whole history again. Kept, the first socket's
     * chunks would be prepended to it -- or, with a chunk short, delivered as a
     * history that is not one.
     */
    @Test
    @Timeout(30)
    void aDropMidHistoryDiscardsThePartReceived() throws Exception {
        historyConnected();
        quickReconnects();
        var first = server.connection(0);
        first.send(chunk(8, "1/3", 1, 2));
        first.send(chunk(8, "2/3", 3));
        Thread.sleep(200); // for the client to have read both before the socket falls
        first.close();

        assertThat(next()).isInstanceOf(StreamDropped.class);
        assertThat(next()).isEqualTo(new StreamReconnected(MP));
        var second = server.connection(1);
        assertThat(second.awaitReceived(4)).as("the new socket subscribes again").isTrue();
        second.send(chunk(9, "1/2", 1, 2));
        second.send(chunk(9, "2/2", 3, 4));
        second.send(message("ORDERS-UPDATE", "seq:10", "[{\"id\":5,\"consumer\":0}]"));

        OrdersUpdate history = (OrdersUpdate) next();
        assertThat(history.seq()).isEqualTo(9);
        assertThat(ids(history)).containsExactly(1, 2, 3, 4);
        assertThat(ids(next())).containsExactly(5);
    }

    /** It reached the book as order 0, so the desk never reseeded. */
    @Test
    @Timeout(20)
    void aFrameNamingAnOrderWithNoIdIsReported() throws Exception {
        historyConnected();
        var socket = server.connection(0);

        socket.send(message("ORDERS-UPDATE", "seq:8", "[{\"id\":5},{}]"));
        socket.send(message("ORDER-ACCEPTED", "seq:8", "{}"));
        socket.send(chunk(9, "1/1", 6));

        assertThat(((FrameUnreadable) next()).failure()).hasRootCauseMessage("an order with no id");
        assertThat(((FrameUnreadable) next()).failure()).hasRootCauseMessage("an order with no id");
        assertThat(ids(next())).containsExactly(6);
    }

    @Test
    @Timeout(20)
    void aHistoryChunkOutOfTurnIsReportedNotDeliveredAsTheHistory() throws Exception {
        historyConnected();
        var socket = server.connection(0);

        socket.send(chunk(8, "1/3", 5));
        socket.send(chunk(8, "3/3", 7));
        socket.send(chunk(8, "1/1", 5));

        FrameUnreadable unreadable = (FrameUnreadable) next();
        assertThat(unreadable.failure()).hasMessageContaining("out of turn");
        assertThat(ids(next())).containsExactly(5);
    }

    @Test
    @Timeout(20)
    void aHistoryMarkThatIsNotIOfNIsReported() throws Exception {
        historyConnected();
        var socket = server.connection(0);

        for (var mark : List.of("2/1", "0/1", "one/two", "1", "1/99999999999")) {
            socket.send(chunk(8, mark, 5));
            FrameUnreadable unreadable = (FrameUnreadable) next();
            assertThat(unreadable.failure()).as(mark).hasMessageContaining("is not <i>/<n>");
        }
    }

    /** A body that spans lines is one body, not its first line. */
    @Test
    @Timeout(20)
    void aBodyThatSpansLinesIsReadWhole() throws Exception {
        connected();

        server.connection(0).send(message("HOLDING-UPDATE", null, "{\n  \"cash\": 1500,\n  \"availableCash\": 900\n}"));

        Holding holding = (Holding) next();
        assertThat(holding.availableCash()).isEqualTo(900L);
    }

    @Test
    @Timeout(20)
    void anUnreadableSequenceNumberIsNoSequenceNumber() throws Exception {
        connected();

        server.connection(0).send(message("ORDERS-UPDATE", "seq:not-a-number", "[]"));

        assertThat(((OrdersUpdate) next()).seq()).isEqualTo(Snapshot.NO_SEQ);
    }

    @Test
    @Timeout(20)
    void aStompErrorAndAnUnreadableBodyAreReportedNotDropped() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send("ERROR\nmessage:refused\n\nno such marketplace\0");
        assertThat(next()).isInstanceOf(FrameUnreadable.class);

        socket.send(message("HOLDING-UPDATE", null, "{not json"));
        assertThat(next()).isInstanceOf(FrameUnreadable.class);
    }

    /** A frame the server sends in WebSocket fragments is one frame to the client. */
    @Test
    @Timeout(20)
    void aFrameSentInFragmentsIsReassembled() throws Exception {
        connected();

        String whole = message("ORDERS-UPDATE", "seq:9", "[]");
        server.connection(0).sendFragmented(whole.substring(0, 20), whole.substring(20));

        assertThat(((OrdersUpdate) next()).seq()).isEqualTo(9);
    }

    /**
     * Frames reach the queue in the order the server sent them. A desk reads
     * ORDERS-UPDATE seq numbers in order and treats a jump as a gap to reseed
     * from, so two updates swapped in transit read as lost data.
     */
    @Test
    @Timeout(30)
    void framesReachTheQueueInTheOrderTheyWereSent() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        int count = 300;
        for (int seq = 1; seq <= count; seq++) {
            socket.send(message("ORDERS-UPDATE", "seq:" + seq, "[]"));
        }

        List<Long> received = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            received.add(((OrdersUpdate) next()).seq());
        }
        assertThat(received).isSorted();
    }

    /** The server closing the socket is a drop, recovered and announced. */
    @Test
    @Timeout(30)
    void aServerCloseIsADropThatReconnectsAndSaysSo() throws Exception {
        connected();
        quickReconnects();

        server.connection(0).close();

        assertThat(next()).isInstanceOf(StreamDropped.class);
        assertThat(next()).isEqualTo(new StreamReconnected(MP));
        assertThat(server.connectionCount()).isEqualTo(2);
        assertThat(server.connection(1).awaitReceived(4)).as("the new socket subscribes again").isTrue();
    }

    /**
     * A token the server refuses on reconnect ends the stream with the reason,
     * instead of retrying a final answer every two seconds.
     */
    @Test
    @Timeout(30)
    void aRefusedTokenOnReconnectEndsTheStreamAndSaysWhy() throws Exception {
        connected();
        quickReconnects();
        server.refuseWith(401);

        server.connection(0).close();

        assertThat(((StreamDropped) next()).permanent()).isFalse();
        StreamDropped refused = (StreamDropped) next();
        assertThat(refused.failure()).isInstanceOf(AuthenticationException.class);
        assertThat(refused.permanent()).isTrue();
        assertThat(queue.poll(500, TimeUnit.MILLISECONDS)).as("and nothing after it").isNull();
        assertThat(server.handshakes()).as("one refused attempt, not a retry loop").isEqualTo(2);
    }

    /**
     * Unless the client can sign in again: the 24-hour token ran out under a
     * long-running robot, the client renews it, and the next attempt presents
     * the new token and gets through.
     */
    @Test
    @Timeout(30)
    void aRefusedTokenOnReconnectIsRenewedOnceAndTheStreamComesBack() throws Exception {
        var token = new java.util.concurrent.atomic.AtomicReference<>("Bearer the-token");
        var refusedWith = new java.util.concurrent.atomic.AtomicReference<String>();
        events = new Events(server.url(), token::get, MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue, presented -> {
            refusedWith.set(presented);
            token.set("Bearer renewed");
            server.refuseWith(0);
            return true;
        });
        events.connect();
        quickReconnects();
        server.refuseWith(401);

        server.connection(0).close();

        assertThat(next()).isInstanceOf(StreamDropped.class);
        assertThat(next()).isEqualTo(new StreamReconnected(MP));
        assertThat(server.connection(1).headers.get("authorization")).isEqualTo("Bearer renewed");
        assertThat(refusedWith).as("the stream says which token was refused").hasValue("Bearer the-token");
    }

    @Test
    @Timeout(20)
    void versionAndSessionMessagesArriveAsTheirOwnTypes() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send(message("VERSION", null, "{\"version\":4}"));
        socket.send(message("SESSION-LIST", null, "[{\"id\":30,\"state\":\"OPEN\"},{\"id\":31,\"state\":\"INIT\"}]"));
        socket.send(message("SESSION-UPDATE", null, "{\"id\":30,\"state\":\"PAUSED\"}"));

        assertThat(next()).isEqualTo(new fm.event.Version(4));
        assertThat((fm.model.Session[]) next()).extracting(fm.model.Session::id).containsExactly(30L, 31L);
        assertThat(((fm.model.Session) next()).state()).isEqualTo(fm.model.Session.STATE_PAUSED);
    }

    /** A call of a call-auction market arrives as the call, its trades being an ORDERS-UPDATE of their own. */
    @Test
    @Timeout(20)
    void aCallArrivesAsTheCall() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send(message("CALL-UPDATE", null, "{\"id\":91,\"marketplaceId\":7,\"marketId\":12,\"sessionId\":30,\"calledDate\":\"2026-10-25T09:00:05\",\"trigger\":\"INTERVAL\",\"price\":null,\"volume\":0,\"demand\":1,\"supply\":2,\"buyOrders\":1,\"sellOrders\":1,\"carry\":true}"));

        var call = (fm.model.MarketCall) next();
        assertThat(call.id()).isEqualTo(91L);
        assertThat(call.marketId()).isEqualTo(12L);
        assertThat(call.price()).as("nothing crossed").isNull();
        assertThat(call.calledDate()).isEqualTo(java.time.Instant.parse("2026-10-25T09:00:05Z"));
    }

    /** What an indicative call market would clear at now arrives as sent, its seq kept for the caller to order by. */
    @Test
    @Timeout(20)
    void anIndicativePriceArrivesWithItsSeq() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send(message("CALL-INDICATIVE", null, "{\"marketplaceId\":7,\"marketId\":12,\"sessionId\":30,\"price\":550,\"volume\":4,\"seq\":9,\"at\":\"2026-10-25T09:00:03.500\"}"));
        socket.send(message("CALL-INDICATIVE", null, "{\"marketplaceId\":7,\"marketId\":12,\"sessionId\":30,\"price\":null,\"volume\":0,\"seq\":10,\"at\":\"2026-10-25T09:00:04\"}"));

        var crossed = (fm.model.CallIndicative) next();
        assertThat(crossed.price()).isEqualTo(550L);
        assertThat(crossed.volume()).isEqualTo(4L);
        assertThat(crossed.seq()).isEqualTo(9L);
        assertThat(crossed.at()).isEqualTo(java.time.Instant.parse("2026-10-25T09:00:03.500Z"));
        var uncrossed = (fm.model.CallIndicative) next();
        assertThat(uncrossed.price()).as("no cross").isNull();
        assertThat(uncrossed.seq()).isEqualTo(10L);
    }

    /** Where a posted market's round is arrives as sent: the turns, and no place of the reader's, which a frame cannot know. */
    @Test
    @Timeout(20)
    void aPostedMarketsPhaseArrivesWithItsTurnsAndSeq() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send(message("MARKET-PHASE", null, "{\"marketplaceId\":7,\"marketId\":12,\"sessionId\":30,\"round\":2,\"phase\":\"SHOPPING\",\"running\":true,\"remainingMs\":null"
                + ",\"turn\":1,\"turns\":3,\"turnRemainingMs\":15000,\"yourTurn\":null,\"seq\":4,\"at\":\"2026-12-28T19:45:12.423Z\"}"));

        var phase = (fm.model.MarketPhase) next();
        assertThat(phase.phase()).isEqualTo(fm.model.MarketPhase.SHOPPING);
        assertThat(phase.turn()).isEqualTo(1);
        assertThat(phase.turns()).isEqualTo(3);
        assertThat(phase.turnRemainingMs()).isEqualTo(15_000L);
        assertThat(phase.remainingMs()).isNull();
        assertThat(phase.yourTurn()).isNull();
        assertThat(phase.seq()).isEqualTo(4L);
    }

    /** Where an LMSR market is on its curve arrives as sent, its rungs and seq kept. */
    @Test
    @Timeout(20)
    void anLmsrCurveArrivesWithItsRungsAndSeq() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send(message("MARKET-CURVE", null, "{\"marketplaceId\":7,\"marketId\":12,\"sessionId\":30,\"q\":10,"
                + "\"depth\":20,\"price\":62,\"asks\":[{\"price\":63,\"units\":1},{\"price\":64,\"units\":1}],"
                + "\"bids\":[{\"price\":61,\"units\":1}],\"seq\":3,\"at\":\"2026-12-09T19:45:12.423276Z\"}"));

        var curve = (fm.model.MarketCurve) next();
        assertThat(curve.q()).isEqualTo(10L);
        assertThat(curve.price()).isEqualTo(62L);
        assertThat(curve.asks()).extracting(fm.model.MarketCurve.Rung::price).containsExactly(63L, 64L);
        assertThat(curve.bids()).containsExactly(new fm.model.MarketCurve.Rung(61, 1));
        assertThat(curve.seq()).isEqualTo(3L);
        assertThat(curve.at()).isEqualTo(java.time.Instant.parse("2026-12-09T19:45:12.423276Z"));
    }

    /**
     * What this client does not read is skipped, not queued: a frame that is
     * not a MESSAGE, even one carrying a message-type, and a MESSAGE of a type
     * it does not know. The update after them is the next thing on the queue.
     */
    @Test
    @Timeout(20)
    void framesThisClientDoesNotReadAreSkipped() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.send("RECEIPT\nreceipt-id:1\nmessage-type:ORDERS-UPDATE\nseq:1\n\n[]\0");
        socket.send(message("MARKET-NEWS", null, "{}"));
        socket.send(message("ORDERS-UPDATE", "seq:3", "[]"));

        assertThat(((OrdersUpdate) next()).seq()).isEqualTo(3);
        assertThat(queue).isEmpty();
    }

    /**
     * Once. The JDK's WebSocket answers a ping by itself, and the listener
     * answered it again, so every server ping drew two pongs.
     */
    @Test
    @Timeout(20)
    void aPingIsAnsweredWithItsOwnPayload() throws Exception {
        connected();
        _Connection socket = server.connection(0);

        socket.ping("are-you-there");
        socket.send(message("ORDERS-UPDATE", "seq:3", "[]"));
        next();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (socket.pongs.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(socket.pongs).containsExactly("are-you-there");
    }

    /**
     * The heartbeat this client advertises is actually written. It once
     * advertised one and never sent it; the interval is shortened here so
     * that is visible in a test rather than in twenty-five seconds.
     */
    @Test
    @Timeout(20)
    void heartbeatsAreWrittenWhileConnected() throws Exception {
        events = new Events(server.url(), "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue);
        events.heartbeatIntervalMillis = 50;
        events.connect();
        _Connection socket = server.connection(0);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (socket.heartbeats.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(socket.heartbeats.get()).isGreaterThanOrEqualTo(2);
    }

    /** A server that accepts the socket and never says CONNECTED fails connect(), saying which frame it was waiting for. */
    @Test
    @Timeout(20)
    void aServerThatNeverSaysConnectedFailsTheConnect() {
        server.silent = true;
        events = new Events(server.url(), "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue);
        events.connectedTimeoutMillis = 200;

        org.assertj.core.api.Assertions.assertThatExceptionOfType(fm.error.ApiException.class)
            .isThrownBy(events::connect)
            .withMessage("STOMP CONNECTED frame not received within timeout");
        assertThat(events._webSocket).as("the socket that failed is let go").isNull();
    }

    /** It waited out the ten seconds with the reason in hand, and did not say what it was. */
    @Test
    @Timeout(20)
    void aConnectAnsweredWithAStompErrorFailsAtOnceAndSaysWhy() throws Exception {
        server.silent = true;
        events = new Events(server.url(), "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue);
        var connecting = java.util.concurrent.CompletableFuture.runAsync(events::connect);

        server.connection(0).received(0);
        server.connection(0).send("ERROR\nmessage:bad credentials\n\n\0");

        org.assertj.core.api.Assertions.assertThat(connecting)
            .failsWithin(5, TimeUnit.SECONDS)
            .withThrowableOfType(java.util.concurrent.ExecutionException.class)
            .withCauseInstanceOf(fm.error.ApiException.class)
            .withMessageContaining("bad credentials");
    }

    /** buildAsync(...).join() had no limit: a server that took the connection and said nothing held it for good. */
    @Test
    @Timeout(20)
    void anUpgradeThatIsNeverAnsweredFailsTheConnect() throws Exception {
        try (var silent = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            events = new Events("ws://127.0.0.1:" + silent.getLocalPort() + "/api/v1/events",
                                "Bearer the-token", MP, "fm-sdk-test", HttpFlexemarkets.MAPPER, queue);
            events.connectedTimeoutMillis = 200;
            var connecting = java.util.concurrent.CompletableFuture.runAsync(events::connect);

            org.assertj.core.api.Assertions.assertThat(connecting)
                .failsWithin(5, TimeUnit.SECONDS)
                .withThrowableOfType(java.util.concurrent.ExecutionException.class)
                .withCauseInstanceOf(fm.error.ApiException.class);
        }
    }

    /** A connection cut without a close frame is a drop too, recovered and announced. */
    @Test
    @Timeout(30)
    void aConnectionCutWithoutACloseIsADropThatReconnects() throws Exception {
        connected();
        quickReconnects();

        server.connection(0).abort();

        assertThat(next()).isInstanceOf(StreamDropped.class);
        assertThat(next()).isEqualTo(new StreamReconnected(MP));
        assertThat(server.connection(1).awaitReceived(4)).as("the new socket subscribes again").isTrue();
    }

    /**
     * A reconnect that cannot reach the server is a blip, not a verdict: it
     * waits and tries again, where a refused token ends the stream. The wait
     * is what keeps a client from hammering a server that is restarting.
     *
     * <p>Two handshakes are dropped because the JDK's HTTP client quietly
     * retries a GET whose connection closed before any response, once; only
     * the second drop reaches Events.
     */
    @Test
    @Timeout(30)
    void aReconnectThatCannotReachTheServerWaitsAndTriesAgain() throws Exception {
        connected();
        // A stream that had held, so the first attempt is at once and the one
        // wait is the failed attempt's (1-2 s), not a short-lived connection's.
        events._connectedAt -= TimeUnit.MILLISECONDS.toNanos(Events.STABLE_CONNECTION_MS + 1);
        server.dropHandshakes(2);

        long dropped = System.nanoTime();
        server.connection(0).close();

        assertThat(next()).isInstanceOf(StreamDropped.class);
        assertThat(next()).isEqualTo(new StreamReconnected(MP));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dropped)).as("waited before retrying")
            .isGreaterThanOrEqualTo(Events.RECONNECT_FIRST_PAUSE_MS / 2);
    }

    /**
     * Closing the stream while it is retrying ends the retries: no further
     * handshakes, and no StreamReconnected for a stream the caller closed.
     */
    @Test
    @Timeout(30)
    void closingWhileReconnectingStopsTheRetries() throws Exception {
        connected();
        // Waits of 0.5-1 s rather than 1-4 s: the close still lands in one,
        // and a retry after it would come inside the 1.5 s below.
        events.reconnectMaxPauseMillis = 1_000;
        server.dropHandshakes(Integer.MAX_VALUE);

        server.connection(0).close();
        assertThat(next()).isInstanceOf(StreamDropped.class);
        // The first, then one failed attempt (two handshakes: the JDK retries
        // a dropped GET once). Events is now in its wait.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.handshakes() < 3 && System.nanoTime() < deadline) Thread.sleep(5);
        events.close();
        int attempts = server.handshakes();

        assertThat(queue.poll(1_500, TimeUnit.MILLISECONDS)).as("nothing after the close").isNull();
        assertThat(server.handshakes()).as("no retry after the close").isEqualTo(attempts);
    }

    // --- through the client: the stream a caller opens with listen() or subscribe() ---

    private HttpFlexemarkets client() throws IOException {
        return new HttpFlexemarkets(HttpFlexemarkets.loadProperties(
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXZAZGV2In0.c2lnbmF0dXJl",
            server.url().replace("ws://", "http://").replace("/api/v1/events", "/api/marketplaces/7"),
            "listen-test"));
    }

    private static boolean awaitClosedByClient(_Connection connection) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!connection.closedByClient && System.nanoTime() < deadline) Thread.sleep(10);
        return connection.closedByClient;
    }

    /**
     * listen() opens the stream on the server's own events path, as this
     * client, for the marketplace asked for; closing the client closes it.
     */
    @Test
    @Timeout(30)
    void listenStreamsTheMarketplaceAndTheClientsCloseEndsIt() throws Exception {
        try (var fm = client()) {
            fm.listen(MP, queue);
            _Connection first = server.connection(0);
            assertThat(first.headers.get(":request")).startsWith("GET /api/v1/events ");
            assertThat(first.received(0)).contains("marketplace-id:7").contains("agent-description:listen-test");

            first.send(message("ORDERS-UPDATE", "seq:3", "[]"));
            assertThat(((OrdersUpdate) next()).seq()).isEqualTo(3);

            fm.close();
            assertThat(awaitClosedByClient(first)).as("closing the client closes the stream").isTrue();
        }
    }

    /**
     * listen() is one per connection: a second call replaces the first, and
     * the first is closed. Dropped instead, it kept its socket, its heartbeat
     * thread and its reconnects -- and kept delivering onto the old queue.
     */
    @Test
    @Timeout(30)
    void aSecondListenClosesTheFirstStream() throws Exception {
        try (var fm = client()) {
            fm.listen(MP, queue);
            _Connection first = server.connection(0);
            assertThat(first.awaitReceived(4)).isTrue();

            fm.listen(MP, new LinkedBlockingQueue<>());

            assertThat(awaitClosedByClient(first)).as("the first stream closed").isTrue();
            _Connection second = server.connection(1);
            assertThat(second.awaitReceived(4)).as("the second stream subscribes").isTrue();
            assertThat(second.closedByClient).as("the second stream stays open").isFalse();
        }
    }

    /**
     * A reconnect the caller asks for replaces the socket once, quietly. The
     * old socket's close is the client's own doing, not a drop: reporting it
     * as one queued a StreamDropped and set off a second reconnect that tore
     * down the socket just opened.
     */
    @Test
    @Timeout(30)
    void aReconnectTheCallerAsksForReplacesTheSocketOnce() throws Exception {
        try (var fm = client()) {
            fm.listen(MP, queue);
            _Connection first = server.connection(0);
            assertThat(first.awaitReceived(4)).isTrue();

            fm.reconnect();

            assertThat(awaitClosedByClient(first)).as("the old socket closed").isTrue();
            assertThat(server.connection(1).awaitReceived(4)).as("the new socket subscribes").isTrue();
            assertThat(queue.poll(1, TimeUnit.SECONDS)).as("nothing reported").isNull();
            assertThat(server.connectionCount()).as("one replacement").isEqualTo(2);
        }
    }

    /** subscribe() is a stream of its own, closed by closing what it returns; reconnect() leaves it alone. */
    @Test
    @Timeout(30)
    void aSubscriptionIsItsOwnStreamUntilItIsClosed() throws Exception {
        try (var fm = client()) {
            fm.Subscription subscription = fm.subscribe(MP, queue);
            _Connection socket = server.connection(0);
            assertThat(socket.received(0)).contains("marketplace-id:7");

            socket.send(message("ORDERS-UPDATE", "seq:4", "[]"));
            assertThat(((OrdersUpdate) next()).seq()).isEqualTo(4);

            fm.reconnect();
            Thread.sleep(200);
            assertThat(server.connectionCount()).as("nothing was listening, so nothing reconnected").isEqualTo(1);

            subscription.close();
            assertThat(awaitClosedByClient(socket)).isTrue();
        }
    }

    /**
     * An fm.net.ws.api-version other than v0 or v1 is refused when Events
     * loads, naming what it got, rather than quietly subscribing to a
     * destination the server does not have. The prefix is read once per
     * class loader, so the class is loaded afresh with the property set.
     */
    @Test
    void anUnknownApiVersionIsRefusedByName() throws Exception {
        java.net.URL[] path = java.util.stream.Stream.of(
                Events.class, tools.jackson.databind.ObjectMapper.class,
                tools.jackson.core.type.TypeReference.class, com.fasterxml.jackson.annotation.JsonAlias.class)
            .map(type -> type.getProtectionDomain().getCodeSource().getLocation())
            .toArray(java.net.URL[]::new);
        String previous = System.getProperty("fm.net.ws.api-version");
        System.setProperty("fm.net.ws.api-version", "v2");

        try (var loader = new java.net.URLClassLoader(path, ClassLoader.getPlatformClassLoader())) {
            org.assertj.core.api.Assertions.assertThatExceptionOfType(ExceptionInInitializerError.class)
                .isThrownBy(() -> Class.forName(Events.class.getName(), true, loader))
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage("fm.net.ws.api-version must be 'v0' or 'v1', got: v2");
        } finally {
            if (previous == null) System.clearProperty("fm.net.ws.api-version");
            else System.setProperty("fm.net.ws.api-version", previous);
        }
    }

    // --- the least of a WebSocket server a STOMP client needs ---

    /**
     * A close the server never answers still hangs up: the close is offered,
     * and after a short wait the connection is closed under it. Before, the
     * socket stayed open until the server answered, which a dead peer never
     * does.
     */
    @Test
    @Timeout(20)
    void aCloseTheServerNeverAnswersStillHangsUp() throws Exception {
        connected();
        events.closeGraceMillis = 100;
        var connection = server.connection(0);
        connection.answerClose = false;

        events.close();

        assertThat(connection.closedByClient).as("the close was offered").isTrue();
        assertThat(connection.awaitHungUp()).as("and the connection closed anyway").isTrue();
    }

    /**
     * A close on an interrupted thread -- the robots server stops a robot by
     * interrupting it -- hangs up at once rather than waiting out the grace,
     * and leaves the interrupt for whoever asked.
     */
    @Test
    @Timeout(20)
    void aCloseOnAnInterruptedThreadHangsUpAtOnceAndKeepsTheInterrupt() throws Exception {
        connected();
        var connection = server.connection(0);
        connection.answerClose = false;

        long started = System.nanoTime();
        Thread.currentThread().interrupt();
        boolean stillInterrupted;
        try {
            events.close();
        } finally {
            stillInterrupted = Thread.interrupted();
        }

        assertThat(stillInterrupted).as("the interrupt is kept").isTrue();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .as("no wait for an answer").isLessThan(Events.CLOSE_GRACE_MS / 2);
        assertThat(connection.awaitHungUp()).as("the connection is closed").isTrue();
    }

    /**
     * A stream that is closed takes its HTTP client with it. Each connect
     * used to build a client of its own and none was closed, so a host that
     * starts and stops robots kept one selector thread, with its socket and
     * buffers, for every stop whose close went unanswered: a GC frees none of
     * them while the socket is open.
     */
    @Test
    @Timeout(30)
    void closingStreamsLeavesNoClientThreadsBehind() throws Exception {
        int before = _selectorThreads();
        for (int i = 0; i < 10; i++) {
            connected();
            events.closeGraceMillis = 50;
            server.connection(i).answerClose = false;
            events.close();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (_selectorThreads() > before && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(_selectorThreads()).as("selector threads left by ten closed streams").isLessThanOrEqualTo(before);
    }

    private static int _selectorThreads() {
        return (int) Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().matches("HttpClient-\\d+-SelectorManager"))
                .count();
    }

    static final class _Server implements AutoCloseable {
        private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final List<_Connection> connections = new CopyOnWriteArrayList<>();
        private volatile int refuseWith;
        private volatile int handshakes;
        private final java.util.concurrent.atomic.AtomicInteger dropHandshakes = new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean silent;

        _Server() throws IOException {
            Thread.startVirtualThread(this::_accept);
        }

        String url() {
            return "ws://127.0.0.1:" + socket.getLocalPort() + "/api/v1/events";
        }

        void refuseWith(int status) {
            refuseWith = status;
        }

        /** Hang up on the next {@code count} handshakes without a word: no status, so no handshake failure either. */
        void dropHandshakes(int count) {
            dropHandshakes.set(count);
        }

        int handshakes() {
            return handshakes;
        }

        int connectionCount() {
            return connections.size();
        }

        _Connection connection(int index) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (connections.size() <= index && System.nanoTime() < deadline) Thread.sleep(10);
            return connections.get(index);
        }

        private void _accept() {
            while (!socket.isClosed()) {
                try {
                    Socket client = socket.accept();
                    Thread.startVirtualThread(() -> _handshake(client));
                } catch (IOException closed) {
                    return;
                }
            }
        }

        private void _handshake(Socket client) {
            try {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                Map<String, String> headers = _readHeaders(in);
                if (!headers.containsKey("sec-websocket-key")) {
                    _signIn(client, in, out, headers);
                    return;
                }
                handshakes++;
                if (dropHandshakes.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    client.close();
                    return;
                }
                if (refuseWith != 0) {
                    out.write(("HTTP/1.1 " + refuseWith + " Refused\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    client.close();
                    return;
                }
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((headers.get("sec-websocket-key") + GUID).getBytes(StandardCharsets.US_ASCII)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\nSec-WebSocket-Protocol: v12.stomp\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                _Connection connection = new _Connection(client, headers, !silent);
                connections.add(connection);
                connection.read();
            } catch (Exception gone) {
                try { client.close(); } catch (IOException ignored) { /* already gone */ }
            }
        }

        /** Anything that is not a WebSocket upgrade is the client signing in; answer with a token. */
        private static void _signIn(Socket client, InputStream in, OutputStream out, Map<String, String> headers)
                throws IOException {
            in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
            byte[] token = """
                {"token":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXZAZGV2In0.c2lnbmF0dXJl",
                 "person":{"id":7,"accountId":1,"email":"dev@dev"},
                 "account":{"id":1,"name":"dev"}}""".getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + token.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(token);
            out.flush();
            client.close();
        }

        private static Map<String, String> _readHeaders(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < 4) {
                int b = in.read();
                if (b < 0) throw new IOException("closed during handshake");
                head.write(b);
                matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            Map<String, String> headers = new HashMap<>();
            String[] lines = head.toString(StandardCharsets.US_ASCII).split("\r\n");
            headers.put(":request", lines[0]);
            for (String line : lines) {
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
            }
            return headers;
        }

        @Override
        public void close() throws IOException {
            socket.close();
            for (_Connection connection : connections) connection.close();
        }
    }

    static final class _Connection {
        final Map<String, String> headers;
        private final Socket socket;
        private final List<String> received = new CopyOnWriteArrayList<>();
        final List<String> pongs = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger heartbeats = new java.util.concurrent.atomic.AtomicInteger();
        /** Whether the client sent a close frame, which is how it says it is done. */
        volatile boolean closedByClient;
        /** False: take the client's close and say nothing, the way a dead peer or a stalled proxy does. */
        volatile boolean answerClose = true;
        /** The client closed the connection itself. */
        volatile boolean hungUp;
        private final boolean answerConnect;

        _Connection(Socket socket, Map<String, String> headers, boolean answerConnect) {
            this.socket = socket;
            this.headers = headers;
            this.answerConnect = answerConnect;
        }

        boolean awaitHungUp() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!hungUp && System.nanoTime() < deadline) Thread.sleep(10);
            return hungUp;
        }

        /** Everything the client has sent on this connection so far, in order. */
        List<String> received() {
            return List.copyOf(received);
        }

        String received(int index) throws InterruptedException {
            assertThat(awaitReceived(index + 1)).as("message %d from the client", index).isTrue();
            return received.get(index);
        }

        boolean awaitReceived(int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (received.size() < count && System.nanoTime() < deadline) Thread.sleep(10);
            return received.size() >= count;
        }

        /** Reads client frames until close; answers CONNECT with CONNECTED. */
        void read() throws IOException {
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first = in.read();
                if (first < 0) { hungUp = true; return; }
                int second = in.read();
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0F;
                long length = second & 0x7F;
                if (length == 126) length = (in.read() << 8) | in.read();
                else if (length == 127) { length = 0; for (int i = 0; i < 8; i++) length = (length << 8) | in.read(); }
                byte[] mask = (second & 0x80) != 0 ? in.readNBytes(4) : new byte[4];
                byte[] payload = in.readNBytes((int) length);
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                if (opcode == 0x8) {
                    closedByClient = true;
                    if (!answerClose) continue;
                    close();
                    return;
                }
                if (opcode == 0xA) { pongs.add(new String(payload, StandardCharsets.UTF_8)); continue; }
                if (opcode != 0x1 && opcode != 0x0) continue;
                message.write(payload);
                if (!fin) continue;
                String text = message.toString(StandardCharsets.UTF_8);
                message.reset();
                if (text.isBlank()) { heartbeats.incrementAndGet(); continue; }
                received.add(text);
                if (answerConnect && text.startsWith("CONNECT\n")) send("CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0");
            }
        }

        synchronized void send(String text) throws IOException {
            _frame(0x80 | 0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void sendFragmented(String first, String rest) throws IOException {
            _frame(0x1, first.getBytes(StandardCharsets.UTF_8));
            _frame(0x80, rest.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void ping(String payload) throws IOException {
            _frame(0x80 | 0x9, payload.getBytes(StandardCharsets.UTF_8));
        }

        /** Cut the connection without a close frame, as a dead network does. */
        synchronized void abort() {
            try {
                socket.setSoLinger(true, 0);
                socket.close();
            } catch (IOException ignored) { /* already closed */ }
        }

        synchronized void close() {
            try {
                _frame(0x80 | 0x8, new byte[] { 0x03, (byte) 0xE8 });
                socket.close();
            } catch (IOException ignored) { /* already closed */ }
        }

        private void _frame(int head, byte[] payload) throws IOException {
            OutputStream out = socket.getOutputStream();
            out.write(head);
            if (payload.length < 126) {
                out.write(payload.length);
            } else if (payload.length < 65536) {
                out.write(126);
                out.write(payload.length >> 8);
                out.write(payload.length & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) out.write((int) ((long) payload.length >> (8 * i)) & 0xFF);
            }
            out.write(payload);
            out.flush();
        }
    }
}
