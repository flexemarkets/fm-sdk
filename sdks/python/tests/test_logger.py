"""*logger* is where a client's desks and streams write what they cannot keep
to themselves, in place of the ``fm.desk`` and ``fm.events`` loggers.

The desk's own use of it is in test_desk.py; this is the connect half, and the
stream's warnings about frames it cannot place.
"""

from __future__ import annotations

import logging
import queue

import pytest

from fm import Logger
from fm.client import Flexemarkets
from fm.events import EventListener, StompFrame, _parse_event
from fm.exceptions import InvalidArgumentError

from test_kept_refresh_token import Kept, server  # noqa: F401


def _connect(server, logger: Logger | None) -> Flexemarkets:  # noqa: F811
    return Flexemarkets.connect(endpoint=f"{server.base}/marketplaces/1", client_description="logger-test",
                                refresh_tokens=Kept(), logger=logger)


def _listener(client: Flexemarkets, monkeypatch) -> EventListener:
    monkeypatch.setattr(EventListener, "start", lambda self: None)
    return client._connect_events(1, queue.Queue())


def test_the_logger_passed_at_connect_is_the_one_its_streams_write_to(server, monkeypatch):  # noqa: F811
    host = logging.LoggerAdapter(logging.getLogger("host"), {"robot": "mvo-1"})
    client = _connect(server, host)
    try:
        assert client._logger is host
        assert _listener(client, monkeypatch)._log is host
    finally:
        client.close()


def test_without_a_logger_the_stream_writes_to_fm_events(server, monkeypatch):  # noqa: F811
    client = _connect(server, None)
    try:
        assert _listener(client, monkeypatch)._log is logging.getLogger("fm.events")
    finally:
        client.close()


def test_a_logger_that_is_not_one_is_refused_before_signing_in():
    with pytest.raises(InvalidArgumentError, match="logging.Logger or LoggerAdapter"):
        Flexemarkets(client_description="logger-test", refresh_tokens=Kept(), logger=print)  # type: ignore[arg-type]


def test_a_frame_of_no_known_type_is_written_to_the_streams_logger(caplog):
    frame = StompFrame(command="MESSAGE", headers={"message-type": "WIDGET-UPDATE"}, body="{}")
    with caplog.at_level(logging.WARNING):
        assert _parse_event(frame, logging.getLogger("host")) is None
    assert [(r.name, r.getMessage()) for r in caplog.records] == [("host", "Unknown message-type: WIDGET-UPDATE")]
