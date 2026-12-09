"""A route fm-server has superseded is said once, to the client's logger (fm-server#1012).

The server marks such a route with ``Deprecation: @<epoch seconds>`` and,
where it can name one, ``Link: <successor>; rel="successor-version"``. The
route keeps answering until it is removed, so nothing else tells a robot's
owner that their SDK is calling something on its way out.

Against a loopback server, so the headers read are ones actually received.
"""

from __future__ import annotations

import json
import logging
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from fm.client import Flexemarkets, _superseded_route, _superseded_warning

# 2026-10-08T00:00Z, the day fm-sdk 0.4 moved onto the model routes.
SINCE = 1791417600
TAIL = "It answers until it is removed: upgrade fm-sdk before then."

stamp: dict[str, str] = {}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, payload, headers=None):
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        self._send({
            "token": "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXZAZGV2In0.c2lnbmF0dXJl",
            "person": {"id": 7, "accountId": 1, "email": "dev@dev"},
            "account": {"id": 1, "name": "dev"},
        })

    def do_GET(self):
        self._send([], stamp)


@pytest.fixture
def said(tmp_path):
    """Connect with a logger of our own, and yield (client, what it said)."""
    stamp.clear()
    httpd = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=httpd.serve_forever, args=(0.01,), daemon=True).start()
    base = f"http://127.0.0.1:{httpd.server_address[1]}/api"
    credential = tmp_path / "credential"
    credential.write_text("account=dev\nemail=dev@dev\npassword=pw\n")
    lines: list[str] = []

    class Capture(logging.Handler):
        def emit(self, record):
            lines.append(record.getMessage())

    logger = logging.getLogger("superseded-route-test")
    logger.addHandler(Capture())
    logger.propagate = False
    c = Flexemarkets(credential=str(credential), endpoint=f"{base}/marketplaces/1", logger=logger)
    yield c, lines
    c.close()
    httpd.shutdown()
    logger.handlers.clear()


def test_a_superseded_route_is_said_once_with_its_date_and_successor(said):
    client, lines = said
    stamp.update({"Deprecation": f"@{SINCE}", "Link": '</api/v1/markets>; rel="successor-version"'})
    client.markets(1)
    client.markets(2)
    client.markets(1)
    assert lines == [
        "fm-server has superseded GET /api/v1/marketplaces/{id}/markets since 2026-10-08; "
        f"its successor is /api/v1/markets. {TAIL}"
    ]


def test_a_superseded_route_with_no_successor_says_so(said):
    client, lines = said
    stamp.update({"Deprecation": f"@{SINCE}", "Link": '</api/v1/marketplaces/1/markets?page=2>; rel="next"'})
    client.markets(1)
    assert lines == [f"fm-server has superseded GET /api/v1/marketplaces/{{id}}/markets since 2026-10-08. {TAIL}"]


def test_a_route_not_superseded_says_nothing(said):
    client, lines = said
    client.markets(1)
    assert lines == []


def test_without_a_logger_it_goes_to_the_module_logger(tmp_path, caplog):
    stamp.clear()
    stamp["Deprecation"] = f"@{SINCE}"
    httpd = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=httpd.serve_forever, args=(0.01,), daemon=True).start()
    credential = tmp_path / "credential"
    credential.write_text("account=dev\nemail=dev@dev\npassword=pw\n")
    caplog.set_level(logging.WARNING, logger="fm.client")
    c = Flexemarkets(credential=str(credential),
                     endpoint=f"http://127.0.0.1:{httpd.server_address[1]}/api/marketplaces/1")
    try:
        c.markets(1)
    finally:
        c.close()
        httpd.shutdown()
    assert [r.getMessage() for r in caplog.records if r.name == "fm.client"] == [
        f"fm-server has superseded GET /api/v1/marketplaces/{{id}}/markets since 2026-10-08. {TAIL}"
    ]


@pytest.mark.parametrize("deprecation", ["true", "@soon", f"@{sys.maxsize}"])
def test_a_deprecation_without_a_date_is_still_said(deprecation):
    assert _superseded_warning("GET /api/v1/x", deprecation, None) == f"fm-server has superseded GET /api/v1/x. {TAIL}"


def test_numeric_segments_are_one_route():
    assert _superseded_route("/api/v1/marketplaces/12/markets/345/curve") == "/api/v1/marketplaces/{id}/markets/{id}/curve"
    assert _superseded_route("/api/v1/robots/fm-maker-mvo/parameters/v2") == "/api/v1/robots/fm-maker-mvo/parameters/v2"
