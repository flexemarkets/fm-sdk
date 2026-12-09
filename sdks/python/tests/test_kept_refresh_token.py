"""A client given ``refresh_tokens`` renews through it: reads the kept refresh
token, exchanges it, and keeps the next, each time.

The fm command line keeps one sign-in in a file for every run. Handed the
refresh token itself, a client held the next one in memory, and a second run
that renewed meanwhile left it a spent token: presenting it again ends the
sign-in. Against a loopback server that takes each refresh token once, as
fm-server does.
"""

from __future__ import annotations

import threading

import pytest

from fm import RefreshTokens
from fm.client import Flexemarkets
from fm.exceptions import ConfigurationError

from test_refresh_token_renewal import NEW, OLD, Server, _handler  # noqa: F401
from http.server import HTTPServer


@pytest.fixture
def server():
    state = Server()
    state.live = {"rt-1": (OLD, "rt-2"), "rt-2": (OLD, "rt-3"), "rt-3": (NEW, "rt-4")}
    httpd = HTTPServer(("127.0.0.1", 0), _handler(state))
    threading.Thread(target=httpd.serve_forever, args=(0.01,), daemon=True).start()
    state.base = f"http://127.0.0.1:{httpd.server_address[1]}/api"
    yield state
    httpd.shutdown()


class Kept:
    """The kept sign-in, as a file would hold it."""

    def __init__(self) -> None:
        self.token = "rt-1"
        self.lock = threading.Lock()

    def __call__(self, exchange) -> None:
        with self.lock:
            self.token = exchange(self.token)


def _connect(server, keeper: RefreshTokens) -> Flexemarkets:
    return Flexemarkets.connect(endpoint=f"{server.base}/marketplaces/1",
                                client_description="kept-test", refresh_tokens=keeper)


def test_it_signs_in_through_the_keeper_and_keeps_the_next_token(server):
    kept = Kept()
    client = _connect(server, kept)
    try:
        assert client.token().token == OLD
    finally:
        client.close()

    assert server.renewals == ["rt-1"]
    assert kept.token == "rt-2"


def test_a_renewal_after_another_run_renewed_presents_the_token_that_run_kept(server):
    """Two runs on one sign-in. The first renews when its access token runs
    out, after the second has renewed since it connected: it must present the
    token the second kept, not the spent one it was handed."""
    kept = Kept()
    first = _connect(server, kept)
    try:
        second = _connect(server, kept)
        second.close()

        assert [m.symbol for m in first.markets(1)] == ["A"]
        assert first.token().token == NEW
    finally:
        first.close()

    assert server.renewals == ["rt-1", "rt-2", "rt-3"], "each refresh token presented once"
    assert kept.token == "rt-4"


def test_a_keeper_that_does_not_exchange_is_refused_at_connect(server):
    with pytest.raises(ConfigurationError, match="without exchanging"):
        _connect(server, lambda exchange: None)


def test_the_keepers_own_failure_comes_back_as_it_was(server):
    unreadable = OSError("login file unreadable")

    def fail(exchange):
        raise unreadable

    with pytest.raises(OSError) as raised:
        _connect(server, fail)
    assert raised.value is unreadable
    assert server.renewals == []


def test_a_keeper_and_a_credential_together_are_refused():
    with pytest.raises(ConfigurationError, match="one or the other"):
        Flexemarkets.connect("refresh:rt-1", "http://127.0.0.1:1/api/marketplaces/1", "kept-test",
                             refresh_tokens=lambda exchange: None)


def test_a_keeper_that_exchanges_twice_is_refused_and_spends_one_token(server):
    """A second exchange in one renewal would spend a token nobody keeps."""
    def twice(exchange):
        exchange(exchange("rt-1"))

    with pytest.raises(RuntimeError, match="exchanged twice"):
        _connect(server, twice)
    assert server.renewals == ["rt-1"]


def test_a_keeper_with_no_token_kept_is_refused_before_asking_the_server(server):
    with pytest.raises(ConfigurationError, match="no refresh token"):
        _connect(server, lambda exchange: exchange(" "))
    assert server.renewals == []
