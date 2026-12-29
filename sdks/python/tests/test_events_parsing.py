"""The frame codec and the event parser, without a socket.

test_events_socket drives these through a real WebSocket, with the frames a
server actually sends. What it cannot reach cheaply is every message type, and
every malformed or missing header a frame can carry -- which is what a parser
is for, since the well-formed case parses itself.
"""

from __future__ import annotations

import pytest

from fm.events import (
    NO_SEQ,
    OrderAccepted,
    OrderRejected,
    OrdersUpdate,
    StompFrame,
    _decode_frame,
    _is_auth_refusal,
    _parse_event,
    _resolve_api_version_prefix,
)
from fm.exceptions import AuthorizationError, InvalidArgumentError
from fm.types import CallIndicative, MarketCall, MarketCurve, MarketPhase, Rung, Session, Version


def _frame(msg_type: str | None, body: str = "", **headers: str) -> StompFrame:
    if msg_type is not None:
        headers["message-type"] = msg_type
    return StompFrame(command="MESSAGE", headers=headers, body=body)


class TestApiVersionPrefix:
    def test_v1_is_the_default(self, monkeypatch):
        monkeypatch.delenv("FM_WS_API_VERSION", raising=False)
        assert _resolve_api_version_prefix() == "/v1"

    def test_v0_is_the_bare_destination_whatever_its_case(self, monkeypatch):
        monkeypatch.setenv("FM_WS_API_VERSION", " V0 ")
        assert _resolve_api_version_prefix() == ""

    def test_anything_else_is_refused_by_name(self, monkeypatch):
        monkeypatch.setenv("FM_WS_API_VERSION", "v2")
        with pytest.raises(ValueError, match="must be 'v0' or 'v1', got: v2"):
            _resolve_api_version_prefix()


class TestDecodeFrame:
    def test_a_frame_without_a_blank_line_is_all_headers_and_no_body(self):
        frame = _decode_frame("RECEIPT\nreceipt-id:77\0")

        assert frame.command == "RECEIPT"
        assert frame.headers == {"receipt-id": "77"}
        assert frame.body == ""

    def test_a_header_value_keeps_its_own_colons(self):
        frame = _decode_frame("MESSAGE\ndestination:/a:b\n\n{}\0")

        assert frame.headers == {"destination": "/a:b"}
        assert frame.body == "{}"


class TestParseEvent:
    def test_a_frame_without_a_message_type_is_nothing(self):
        assert _parse_event(_frame(None, "{}")) is None

    def test_an_unknown_message_type_is_nothing(self):
        assert _parse_event(_frame("WIDGET-UPDATE", "{}")) is None

    def test_a_version_arrives_as_an_object_or_a_bare_number(self):
        assert _parse_event(_frame("VERSION", '{"version": 12}')) == Version(version=12)
        assert _parse_event(_frame("VERSION", "12")) == Version(version=12)
        assert _parse_event(_frame("VERSION", "")) == Version(version=0)

    def test_a_session_list_is_every_session_in_it(self):
        parsed = _parse_event(_frame(
            "SESSION-LIST", '[{"id": 30, "state": "OPEN"}, {"id": 31, "state": "PAUSED"}]'))

        assert [(s.id, s.state) for s in parsed] == [(30, "OPEN"), (31, "PAUSED")]

    def test_a_session_list_that_is_not_a_list_is_empty(self):
        assert _parse_event(_frame("SESSION-LIST", '{"id": 30}')) == []

    def test_a_session_update_is_one_session(self):
        parsed = _parse_event(_frame("SESSION-UPDATE", '{"id": 30, "marketplaceId": 7, "state": "CLOSED"}'))

        assert isinstance(parsed, Session)
        assert (parsed.id, parsed.marketplace_id, parsed.state) == (30, 7, "CLOSED")

    def test_a_call_update_is_the_call(self):
        parsed = _parse_event(_frame("CALL-UPDATE", '{"id":91,"marketplaceId":7,"marketId":12,"sessionId":30,"calledDate":"2026-10-25T09:00:05","trigger":"INTERVAL","price":null,"volume":0,"demand":1,"supply":2,"buyOrders":1,"sellOrders":1,"carry":true}'))

        assert isinstance(parsed, MarketCall)
        assert (parsed.id, parsed.market_id, parsed.trigger, parsed.price) == (91, 12, "INTERVAL", None)
        assert parsed.called_date is not None

    def test_a_posted_markets_phase_is_the_value_with_its_turns_and_seq(self):
        parsed = _parse_event(_frame("MARKET-PHASE", '{"marketplaceId":7,"marketId":12,"sessionId":30,"round":2,"phase":"SHOPPING","running":true,"remainingMs":null'
                                     ',"turn":1,"turns":3,"turnRemainingMs":15000,"yourTurn":null,"seq":4,"at":"2026-12-28T19:45:12.423Z"}'))

        assert isinstance(parsed, MarketPhase)
        assert (parsed.phase, parsed.turn, parsed.turns, parsed.seq) == (MarketPhase.SHOPPING, 1, 3, 4)
        assert (parsed.turn_remaining_ms, parsed.remaining_ms, parsed.your_turn) == (15000, None, None)
        assert parsed.running and parsed.at is not None

    def test_an_lmsr_curve_is_the_value_with_its_rungs_and_seq(self):
        parsed = _parse_event(_frame("MARKET-CURVE", '{"marketplaceId":7,"marketId":12,"sessionId":30,"q":10,"depth":20,'
                                     '"price":62,"asks":[{"price":63,"units":1},{"price":64,"units":1}],'
                                     '"bids":[{"price":61,"units":1}],"seq":3,"at":"2026-12-09T19:45:12.423Z"}'))

        assert isinstance(parsed, MarketCurve)
        assert (parsed.market_id, parsed.q, parsed.price, parsed.seq) == (12, 10, 62, 3)
        assert [r.price for r in parsed.asks] == [63, 64]
        assert parsed.bids == [Rung(price=61, units=1)]
        assert parsed.at is not None

    def test_a_call_indicative_is_the_value_with_its_seq(self):
        parsed = _parse_event(_frame("CALL-INDICATIVE", '{"marketplaceId":7,"marketId":12,"sessionId":30,"price":null,"volume":0,"seq":10,"at":"2026-10-25T09:00:04"}'))

        assert isinstance(parsed, CallIndicative)
        assert (parsed.market_id, parsed.price, parsed.volume, parsed.seq) == (12, None, 0, 10)
        assert parsed.at is not None

    def test_an_orders_update_without_a_seq_header_has_no_seq(self):
        parsed = _parse_event(_frame("ORDERS-UPDATE", "[]"))

        assert parsed == OrdersUpdate(orders=[], seq=NO_SEQ)

    def test_an_orders_update_that_is_not_a_list_has_no_orders(self):
        parsed = _parse_event(_frame("ORDERS-UPDATE", '{"id": 5}', seq="9"))

        assert parsed == OrdersUpdate(orders=[], seq=9)


class _Refused(Exception):
    def __init__(self, status: int) -> None:
        super().__init__(f"HTTP {status}")
        self.response = type("Response", (), {"status_code": status})()


class TestIsAuthRefusal:
    def test_401_and_403_are_refusals_and_a_server_error_is_not(self):
        assert _is_auth_refusal(_Refused(401)) is True
        assert _is_auth_refusal(_Refused(403)) is True
        assert _is_auth_refusal(_Refused(500)) is False
        assert _is_auth_refusal(OSError("connection reset")) is False

    def test_a_refusal_is_found_under_whatever_wraps_it(self):
        try:
            try:
                raise _Refused(401)
            except _Refused as refused:
                raise OSError("handshake failed") from refused
        except OSError as wrapped:
            assert _is_auth_refusal(wrapped) is True

    def test_a_cycle_of_causes_ends_rather_than_looping(self):
        first, second = OSError("a"), OSError("b")
        first.__cause__, second.__cause__ = second, first

        assert _is_auth_refusal(first) is False


class TestOrderAnswers:
    """What fm-server answers to the socket that sent an order: refused, or
    (for a resend) accepted with the order it made the first time."""

    SID = "9b2f6c1e-4d3a-4e8b-a1f0-5c7d2e9b3a61"

    def test_an_accepted_resend_carries_its_submission_and_the_order(self):
        body = ('{"id": 41, "original": 41, "supplier": 41, "type": "LIMIT", "side": "SELL",'
                ' "units": 2, "price": 450, "submissionId": "%s"}' % self.SID)
        event = _parse_event(_frame("ORDER-ACCEPTED", body, **{"submission-id": self.SID}))
        assert isinstance(event, OrderAccepted)
        assert event.submission_id == self.SID
        assert (event.order.id, event.order.submission_id) == (41, self.SID)

    def test_a_refusal_raises_what_rest_raises_for_the_same_body(self):
        body = '{"status": "BAD_REQUEST", "error": "ORDER_INVALID", "message": "Price is off the tick."}'
        event = _parse_event(_frame("ORDER-REJECTED", body, **{"submission-id": self.SID}))
        assert isinstance(event, OrderRejected)
        assert event.submission_id == self.SID
        assert isinstance(event.error, InvalidArgumentError)
        assert str(event.error) == "Invalid request: Price is off the tick."
        assert (event.error.status_code, event.error.body, event.error.reason) == (400, body, "ORDER_INVALID")

    def test_the_status_name_chooses_the_error(self):
        body = '{"status": "FORBIDDEN", "error": "ACCESS_DENIED", "message": "An observer cannot trade."}'
        event = _parse_event(_frame("ORDER-REJECTED", body, **{"submission-id": self.SID}))
        assert isinstance(event.error, AuthorizationError)
        assert event.error.status_code == 403

    @pytest.mark.parametrize("body", [
        '{"status": "NOT_A_STATUS", "message": "?"}',
        '{"message": "no status at all"}',
        '"a bare string"',
    ])
    def test_a_status_it_cannot_read_is_a_bad_request(self, body):
        event = _parse_event(_frame("ORDER-REJECTED", body))
        assert event.submission_id is None
        assert isinstance(event.error, InvalidArgumentError)
        assert event.error.status_code == 400
