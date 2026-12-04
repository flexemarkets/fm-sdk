"""The EventListener against a real WebSocket.

Mirrors Java's EventsSocketTest. test_stream_reconnect stubs the connection,
so before this the receive loop, the handshake and what a server closing the
socket does ran in no test -- events.py was at 54% (test risk map, plan
item 7). The server is websockets' own synchronous one, which the client
library already brings.
"""

from __future__ import annotations

import base64
import hashlib
import logging
import queue
import socket
import threading
import time
from http import HTTPStatus
from typing import Any, Callable

import pytest
from websockets.sync.server import ServerConnection, serve

from fm import events as fm_events
from fm.exceptions import ConnectionFailedError
from fm.events import (
    NO_SEQ,
    EventListener,
    FrameUnreadable,
    OrdersUpdate,
    StreamDropped,
    StreamReconnected,
)
from fm.types import Holding

MP = 7


def _message(msg_type: str, body: str, extra_header: str | None = None) -> str:
    return (f"MESSAGE\ndestination:/user/queue/marketplaces/7\nmessage-type:{msg_type}\n"
            + (extra_header + "\n" if extra_header else "") + "\n" + body + "\0")


class _Server:
    """Answers CONNECT with CONNECTED, records what clients send, and lets the
    test speak and hang up on each connection."""

    def __init__(self) -> None:
        self.refuse_with: int | None = None
        # None: the upgrade is answered and CONNECT never is.
        self.connect_reply: str | None = "CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0"
        self.hang_up_on_connect = False
        self.heartbeats = 0
        self.handshakes = 0
        self.connections: list[ServerConnection] = []
        self.received: list[list[str]] = []
        self.headers: list[dict[str, str]] = []
        self._server = serve(self._handle, "127.0.0.1", 0,
                             process_request=self._process_request,
                             subprotocols=["v12.stomp"])
        threading.Thread(target=self._server.serve_forever, daemon=True).start()

    @property
    def url(self) -> str:
        host, port = self._server.socket.getsockname()[:2]
        return f"ws://{host}:{port}/api/v1/events"

    def _process_request(self, connection: ServerConnection, request: Any) -> Any:
        self.handshakes += 1
        if self.refuse_with is not None:
            return connection.respond(HTTPStatus(self.refuse_with), "refused\n")
        self.headers.append({k.lower(): v for k, v in request.headers.raw_items()})
        return None

    def _handle(self, connection: ServerConnection) -> None:
        index = len(self.connections)
        self.received.append([])
        self.connections.append(connection)
        try:
            for message in connection:
                text = message if isinstance(message, str) else message.decode()
                if not text.strip():
                    self.heartbeats += 1
                    continue
                self.received[index].append(text)
                if text.startswith("CONNECT\n") and self.hang_up_on_connect:
                    connection.close()
                    return
                if text.startswith("CONNECT\n") and self.connect_reply is not None:
                    connection.send(self.connect_reply)
        except Exception:
            pass

    def connection(self, index: int) -> ServerConnection:
        _await(f"connection {index}", lambda: len(self.connections) > index)
        return self.connections[index]

    def close(self) -> None:
        self._server.shutdown()


def _await(what: str, condition: Callable[[], Any], seconds: float = 5.0) -> None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if condition():
            return
        time.sleep(0.01)
    raise AssertionError(f"timed out waiting for: {what}")


@pytest.fixture
def server():
    s = _Server()
    yield s
    s.close()


@pytest.fixture
def events():
    return queue.Queue()


@pytest.fixture
def listener(server, events):
    created: list[EventListener] = []

    def start() -> EventListener:
        l = EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test")
        l.start()
        created.append(l)
        return l

    yield start
    for l in created:
        l.close()


def _next(events: "queue.Queue[object]") -> object:
    return events.get(timeout=5)


def test_connecting_presents_the_token_and_subscribes_to_the_marketplace(server, listener):
    listener()

    assert server.headers[0]["authorization"] == "Bearer the-token"
    _await("CONNECT and three SUBSCRIBEs", lambda: len(server.received[0]) >= 4)
    connect, *subscribes = server.received[0][:4]
    assert connect.startswith("CONNECT\n")
    assert "agent-description:fm-sdk-test" in connect
    assert "marketplace-id:7" in connect
    assert "destination:/user/queue/marketplaces/7" in subscribes[0]
    assert "destination:/topic/marketplaces/7" in subscribes[1]
    assert "destination:/app/v1/marketplaces/7" in subscribes[2]


def test_connecting_raises_no_deprecation_warning(server, events, listener):
    """websockets 17.1 deprecated using connect()'s return value directly: it
    still connects, but warns on the first send, and its future default hands
    back a connector that has not connected at all -- every stream this SDK
    opens would then fail on its first frame. fm-sdk accepts websockets>=13,
    so a fresh install meets that release the day it ships."""
    import warnings

    with warnings.catch_warnings():
        warnings.simplefilter("error", DeprecationWarning)
        listener()

    _await("CONNECT", lambda: len(server.received[0]) >= 1)


def test_a_history_subscribe_asks_for_the_session_s_orders(server, events):
    """fm-server's original subscribe: its first ORDERS-UPDATE is the whole session.

    The participant's only route to the history -- the REST read is a manager's --
    so the destination must be the V0 one, whatever FM_WS_API_VERSION says.
    """
    l = EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test", history=True)
    l.start()
    try:
        _await("CONNECT and three SUBSCRIBEs", lambda: len(server.received[0]) >= 4)
        assert "destination:/app/marketplaces/7" in server.received[0][3]
    finally:
        l.close()


def test_the_history_arrives_as_an_orders_update_with_its_sequence_number(server, events):
    l = EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test", history=True)
    l.start()
    try:
        server.connection(0).send(_message(
            "ORDERS-UPDATE",
            '[{"id":5,"consumer":0,"mine":true},{"id":6,"consumer":7},{"id":7,"type":"CANCEL","consumer":6}]',
            "seq:8"))
        update = _next(events)
        assert isinstance(update, OrdersUpdate) and update.seq == 8
        assert [o.id for o in update.orders] == [5, 6, 7]
    finally:
        l.close()


@pytest.fixture
def history_listener(server, events):
    l = EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test", history=True)
    l.start()
    yield l
    l.close()


def _chunk(ids: list[int], seq: int, mark: str) -> str:
    return _message("ORDERS-UPDATE", "[" + ",".join(f'{{"id":{i},"consumer":0}}' for i in ids) + "]",
                    f"seq:{seq}\nhistory:{mark}")


def test_a_history_that_fits_one_chunk_is_delivered_as_it_came(server, events, history_listener):
    server.connection(0).send(_chunk([5, 6], 8, "1/1"))

    update = _next(events)
    assert isinstance(update, OrdersUpdate) and update.seq == 8
    assert [o.id for o in update.orders] == [5, 6]


def test_a_history_in_chunks_is_delivered_as_one_update_in_the_order_sent(server, events, history_listener):
    """fm-server sends a long history as frames of at most 1 MB. The caller is
    promised the history as the first update; three updates would hand it a
    third of the session and two deltas that are not deltas."""
    connection = server.connection(0)
    connection.send(_chunk([5, 6], 8, "1/3"))
    connection.send(_chunk([7], 8, "2/3"))
    connection.send(_chunk([8, 9], 8, "3/3"))
    connection.send(_message("ORDERS-UPDATE", '[{"id":10,"consumer":0}]', "seq:9"))

    history = _next(events)
    assert isinstance(history, OrdersUpdate) and history.seq == 8
    assert [o.id for o in history.orders] == [5, 6, 7, 8, 9]
    delta = _next(events)
    assert isinstance(delta, OrdersUpdate) and delta.seq == 9
    assert [o.id for o in delta.orders] == [10]


def test_history_chunks_reach_the_caller_with_no_repeated_sequence_number(server, events, history_listener, caplog):
    """Every chunk carries the history's seq. Delivered one by one, the second
    and third repeat it -- a Desk skips a repeated seq as already applied, and
    anything counting seqs reads it as out of order."""
    caplog.set_level(logging.WARNING)
    connection = server.connection(0)
    connection.send(_chunk([5], 8, "1/2"))
    connection.send(_chunk([6], 8, "2/2"))
    connection.send(_message("ORDERS-UPDATE", '[{"id":7,"consumer":0}]', "seq:9"))

    seqs = [_next(events).seq, _next(events).seq]  # type: ignore[attr-defined]
    assert seqs == [8, 9]
    assert events.empty()
    assert not [r for r in caplog.records if r.levelno >= logging.WARNING]


def test_a_drop_mid_history_discards_the_part_received(server, events, history_listener, quick_reconnects):
    """The reconnect sends the whole history again. Kept, the first socket's
    chunks would be prepended to it -- or, with a chunk short, delivered as a
    history that is not one."""
    first = server.connection(0)
    first.send(_chunk([1, 2], 8, "1/3"))
    first.send(_chunk([3], 8, "2/3"))
    time.sleep(0.2)  # for the client to have read both before the socket falls
    first.close()

    assert isinstance(_next(events), StreamDropped)
    assert _next(events) == StreamReconnected(marketplace_id=MP)
    second = server.connection(1)
    second.send(_chunk([1, 2], 9, "1/2"))
    second.send(_chunk([3, 4], 9, "2/2"))
    second.send(_message("ORDERS-UPDATE", '[{"id":5,"consumer":0}]', "seq:10"))

    history = _next(events)
    assert isinstance(history, OrdersUpdate) and history.seq == 9
    assert [o.id for o in history.orders] == [1, 2, 3, 4]
    delta = _next(events)
    assert isinstance(delta, OrdersUpdate) and [o.id for o in delta.orders] == [5]


def test_a_history_chunk_out_of_turn_is_reported_not_delivered_as_the_history(server, events, history_listener):
    connection = server.connection(0)
    connection.send(_chunk([5], 8, "1/3"))
    connection.send(_chunk([7], 8, "3/3"))

    unreadable = _next(events)
    assert isinstance(unreadable, FrameUnreadable)
    assert "out of turn" in str(unreadable.exception)
    connection.send(_chunk([5], 8, "1/1"))
    update = _next(events)
    assert isinstance(update, OrdersUpdate) and [o.id for o in update.orders] == [5]


@pytest.mark.parametrize("mark", ["2/1", "0/1", "one/two", "1"])
def test_a_history_mark_that_is_not_i_of_n_is_reported(server, events, history_listener, mark):
    server.connection(0).send(_chunk([5], 8, mark))

    unreadable = _next(events)
    assert isinstance(unreadable, FrameUnreadable)
    assert "is not <i>/<n>" in str(unreadable.exception)


@pytest.mark.parametrize("msg_type, body", [("ORDERS-UPDATE", '[{"id":5},{}]'), ("ORDER-ACCEPTED", "{}")])
def test_a_frame_naming_an_order_with_no_id_is_reported(server, events, history_listener, msg_type, body):
    """It reached the book as order 0, so the desk never reseeded."""
    connection = server.connection(0)
    connection.send(_message(msg_type, body, "seq:8"))
    connection.send(_chunk([6], 9, "1/1"))

    unreadable = _next(events)
    assert isinstance(unreadable, FrameUnreadable)
    assert "order with no id" in str(unreadable.exception)
    update = _next(events)
    assert isinstance(update, OrdersUpdate) and [o.id for o in update.orders] == [6]


def test_a_frame_sent_as_binary_is_read(server, events, history_listener):
    """recv() answers bytes for one, and it reached a decoder for text: a TypeError, and a dropped stream."""
    server.connection(0).send(_chunk([5], 8, "1/1").encode())

    update = _next(events)
    assert isinstance(update, OrdersUpdate) and [o.id for o in update.orders] == [5]


def test_a_heartbeat_sent_as_binary_is_a_heartbeat(server, events, history_listener):
    connection = server.connection(0)
    connection.send(b"\n")
    connection.send(_chunk([5], 8, "1/1"))

    update = _next(events)
    assert isinstance(update, OrdersUpdate) and [o.id for o in update.orders] == [5]


def test_an_orders_update_arrives_with_its_sequence_number(server, events, listener):
    listener()
    server.connection(0).send(_message(
        "ORDERS-UPDATE",
        '[{"id":5,"type":"LIMIT","side":"BUY","units":2,"price":300}]', "seq:41"))

    update = _next(events)
    assert isinstance(update, OrdersUpdate)
    assert update.seq == 41
    assert [o.id for o in update.orders] == [5]


def test_an_unreadable_sequence_number_is_no_sequence_number(server, events, listener):
    listener()
    server.connection(0).send(_message("ORDERS-UPDATE", "[]", "seq:not-a-number"))

    assert _next(events).seq == NO_SEQ


def test_a_body_that_spans_lines_is_read_whole(server, events, listener):
    listener()
    server.connection(0).send(_message("HOLDING-UPDATE", '{\n  "cash": 1500,\n  "availableCash": 900\n}'))

    holding = _next(events)
    assert isinstance(holding, Holding)
    assert holding.available_cash == 900


def test_a_stomp_error_is_reported(server, events, listener):
    listener()
    server.connection(0).send("ERROR\nmessage:refused\n\nno such marketplace\0")

    assert isinstance(_next(events), FrameUnreadable)


def test_a_frame_that_cannot_be_read_is_reported_and_the_stream_carries_on(server, events, listener):
    """Reconnecting cannot fix a malformed frame. Java reports it and reads the
    next one; Python dropped a non-JSON body without a word, and treated one
    whose JSON had the wrong shape as a dead stream -- StreamDropped, a full
    reconnect, and a desk reseed, over one bad frame."""
    listener()
    socket = server.connection(0)

    socket.send(_message("HOLDING-UPDATE", "{not json"))
    socket.send(_message("ORDERS-UPDATE", "[5]", "seq:2"))
    socket.send(_message("ORDERS-UPDATE", "[]", "seq:3"))

    first, second, third = _next(events), _next(events), _next(events)
    assert isinstance(first, FrameUnreadable)
    assert isinstance(second, FrameUnreadable)
    assert isinstance(third, OrdersUpdate) and third.seq == 3
    assert server.handshakes == 1, "no reconnect for a bad frame"


def test_frames_reach_the_queue_in_the_order_they_were_sent(server, events, listener):
    listener()
    socket = server.connection(0)
    for seq in range(1, 301):
        socket.send(_message("ORDERS-UPDATE", "[]", f"seq:{seq}"))

    received = [_next(events).seq for _ in range(300)]
    assert received == sorted(received)


class _DeafPeer:
    """A server that answers the upgrade and CONNECT, then reads everything and
    answers nothing more -- the client's close included -- and never hangs up
    itself: a dead peer, or a stalled proxy. websockets' own server cannot play
    it, since it closes the connection once it has read a close, answered or not."""

    def __init__(self) -> None:
        self._listener = socket.create_server(("127.0.0.1", 0))
        self._held: list[socket.socket] = []
        threading.Thread(target=self._accept, daemon=True).start()

    @property
    def url(self) -> str:
        return f"ws://127.0.0.1:{self._listener.getsockname()[1]}/api/v1/events"

    def _accept(self) -> None:
        try:
            client, _ = self._listener.accept()
        except OSError:
            return
        self._held.append(client)
        request = b""
        while b"\r\n\r\n" not in request:
            request += client.recv(4096)
        key = next(line.split(b":", 1)[1].strip() for line in request.split(b"\r\n")
                   if line.lower().startswith(b"sec-websocket-key"))
        accept = base64.b64encode(hashlib.sha1(key + b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest())
        client.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                       b"Sec-WebSocket-Accept: " + accept + b"\r\nSec-WebSocket-Protocol: v12.stomp\r\n\r\n")
        client.recv(4096)  # the STOMP CONNECT
        connected = b"CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0"
        client.sendall(bytes([0x81, len(connected)]) + connected)
        while client.recv(4096):
            pass

    def close(self) -> None:
        for held in self._held:
            held.close()
        self._listener.close()


def test_a_close_the_server_never_answers_returns_within_the_grace(events):
    peer = _DeafPeer()
    try:
        l = EventListener(peer.url, "Bearer the-token", MP, events, "fm-sdk-test")
        l.start()

        started = time.monotonic()
        l.close()
        took = time.monotonic() - started

        assert took < fm_events._CLOSE_GRACE_SECONDS * 3, \
            f"close() took {took:.1f} s; websockets' own default is 10 s"
    finally:
        peer.close()


def test_a_server_close_is_a_drop_that_reconnects_and_says_so(server, events, listener, quick_reconnects):
    listener()
    server.connection(0).close()

    assert isinstance(_next(events), StreamDropped)
    assert _next(events) == StreamReconnected(marketplace_id=MP)
    _await("the new socket subscribes again", lambda: len(server.received) > 1 and len(server.received[1]) >= 4)


def test_a_refused_token_on_reconnect_ends_the_stream_and_says_why(server, events, listener, quick_reconnects):
    listener()
    server.refuse_with = 401
    server.connection(0).close()

    dropped = _next(events)
    assert isinstance(dropped, StreamDropped) and dropped.permanent is False
    refused = _next(events)
    assert isinstance(refused, StreamDropped)
    assert isinstance(refused.exception, PermissionError)
    assert refused.permanent is True
    with pytest.raises(queue.Empty):
        events.get(timeout=0.5)
    assert server.handshakes == 2, "one refused attempt, not a retry loop"


def test_the_heartbeats_it_promises_reach_the_server(server, listener, monkeypatch):
    """test_stomp_heartbeat pins the interval; this is the write itself."""
    monkeypatch.setattr(fm_events, "_HEARTBEAT_INTERVAL_SECONDS", 0.02)
    listener()

    _await("two heartbeats", lambda: server.heartbeats >= 2)


def test_a_quiet_stream_is_waited_on_not_dropped(server, events, listener, monkeypatch):
    """The read times out at twice the heartbeat interval. A timeout is the
    server saying nothing, which it may; it is not a dead socket."""
    monkeypatch.setattr(fm_events, "_HEARTBEAT_MS", 50)
    listener()

    time.sleep(0.4)
    server.connection(0).send(_message("ORDERS-UPDATE", "[]", "seq:8"))

    assert _next(events) == OrdersUpdate(orders=[], seq=8)
    assert server.handshakes == 1, "no reconnect for a quiet stream"


def test_an_empty_frame_is_a_heartbeat_not_a_drop(server, events, listener):
    listener()
    socket = server.connection(0)

    socket.send(b"")
    socket.send("\n")
    socket.send(_message("ORDERS-UPDATE", "[]", "seq:9"))

    assert _next(events) == OrdersUpdate(orders=[], seq=9)
    assert server.handshakes == 1


def _start_within(l: EventListener, seconds: float = 5.0) -> BaseException | None:
    """What start() raised, on a thread: one that hangs fails here rather than hanging the run."""
    raised: list[BaseException | None] = []

    def run() -> None:
        try:
            l.start()
            raised.append(None)
        except BaseException as e:
            raised.append(e)

    worker = threading.Thread(target=run, daemon=True)
    worker.start()
    worker.join(seconds)
    assert raised, f"start() was still blocked after {seconds} s"
    return raised[0]


def _unstarted(server: _Server, events: "queue.Queue[object]") -> EventListener:
    return EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test")


def test_a_connect_answered_with_a_stomp_error_fails_and_says_why(server, events):
    """It used to count as connected: the stream subscribed on a socket the
    server had refused, and read nothing from then on."""
    server.connect_reply = "ERROR\nmessage:bad credentials\n\n\0"

    failure = _start_within(_unstarted(server, events))

    assert isinstance(failure, ConnectionFailedError)
    assert "bad credentials" in str(failure)
    time.sleep(0.1)
    assert not any("SUBSCRIBE" in frame for frame in server.received[0])


def test_a_server_that_never_says_connected_fails_the_connect(server, events, monkeypatch):
    """recv() had no limit, so a stalled server held the caller, or a reconnect, for good."""
    monkeypatch.setattr(fm_events, "_CONNECTED_TIMEOUT_SECONDS", 0.2)
    server.connect_reply = None
    l = _unstarted(server, events)

    failure = _start_within(l)

    assert isinstance(failure, ConnectionFailedError)
    assert "CONNECTED" in str(failure)
    assert l._ws is None, "the socket that failed is let go"


def test_a_heartbeat_before_connected_is_not_taken_for_it(server, events, monkeypatch):
    monkeypatch.setattr(fm_events, "_CONNECTED_TIMEOUT_SECONDS", 0.2)
    server.connect_reply = "\n"

    assert isinstance(_start_within(_unstarted(server, events)), ConnectionFailedError)


def test_a_server_that_hangs_up_before_connected_fails_as_the_sdk_fails(server, events):
    server.hang_up_on_connect = True

    assert isinstance(_start_within(_unstarted(server, events)), ConnectionFailedError)


def test_a_handshake_refused_at_the_first_connect_fails_as_the_sdk_fails(server, events):
    server.refuse_with = 503

    failure = _start_within(_unstarted(server, events))

    assert isinstance(failure, ConnectionFailedError)
    assert failure.__cause__ is not None


def test_a_reconnect_that_never_hears_connected_tries_again(server, events, listener, monkeypatch):
    monkeypatch.setattr(fm_events, "_CONNECTED_TIMEOUT_SECONDS", 0.2)
    monkeypatch.setattr(fm_events, "_reconnect_pause", lambda *_, **__: 0.05)
    listener()
    _await("the first socket subscribes", lambda: len(server.received[0]) >= 4)

    server.connect_reply = None
    server.connection(0).close()
    _await("a second attempt, past the silent one", lambda: len(server.connections) >= 3)

    server.connect_reply = "CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0"
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        if isinstance(events.get(timeout=5), StreamReconnected):
            return
    raise AssertionError("the stream never came back")


def test_a_reconnect_the_caller_asks_for_replaces_the_socket_once(server, events, listener, quick_reconnects):
    """Ported from Java's EventsSocketTest (c981b65). The old socket's close is
    the client's own doing, not a drop: reported as one, it queued a
    StreamDropped and set off a second reconnect that tore down the socket
    just opened."""
    l = listener()
    _await("the first socket subscribes", lambda: len(server.received[0]) >= 4)

    l.reconnect()

    _await("the new socket subscribes", lambda: len(server.received) > 1 and len(server.received[1]) >= 4)
    with pytest.raises(queue.Empty):
        events.get(timeout=0.5)
    assert len(server.connections) == 2, "one replacement"


class TestSend:
    """An order frame goes out on the connection the subscription holds."""

    def test_a_send_is_one_stomp_frame_to_the_destination(self, server, listener):
        l = listener()
        _await("subscribed", lambda: len(server.received[0]) >= 4)
        l.send("/app/marketplaces/7/orders", '{"price": 450, "symbol": "\u00e9"}')
        _await("the SEND", lambda: len(server.received[0]) >= 5)
        sent = fm_events._decode_frame(server.received[0][4])
        assert sent.command == "SEND"
        assert sent.headers == {"destination": "/app/marketplaces/7/orders",
                                "content-type": "application/json",
                                "content-length": "30"}
        assert sent.body == '{"price": 450, "symbol": "\u00e9"}'

    def test_there_is_nothing_to_send_on_before_start_or_after_close(self, server, events):
        from fm.exceptions import ConnectionFailedError
        l = EventListener(server.url, "Bearer the-token", MP, events, "fm-sdk-test")
        with pytest.raises(ConnectionFailedError, match="not connected"):
            l.send("/app/marketplaces/7/orders", "{}")
        l.start()
        l.close()
        with pytest.raises(ConnectionFailedError, match="not connected"):
            l.send("/app/marketplaces/7/orders", "{}")

    def test_a_send_that_fails_says_so_as_a_connection_failure(self, server, listener):
        from fm.exceptions import ConnectionFailedError
        l = listener()

        class _Broken:
            def send(self, _: str) -> None:
                raise OSError("broken pipe")

            def close(self) -> None:
                pass

        real, l._ws = l._ws, _Broken()
        try:
            with pytest.raises(ConnectionFailedError, match="broken pipe"):
                l.send("/app/marketplaces/7/orders", "{}")
        finally:
            l._ws = real
