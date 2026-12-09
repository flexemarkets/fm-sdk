"""An LMSR market, and its curve.

An LMSR market that leaves out its depth and levels has the server's; any
other market has none, so a robot cannot read a curve setting off a market
that has no curve.
"""

from fm.client import _parse_market, _parse_market_curve
from fm.types import Rung

BASE = {"id": 12, "marketplaceId": 3050, "symbol": "RAIN"}


def test_an_lmsr_market_that_does_not_say_has_the_servers_depth_and_levels():
    market = _parse_market({**BASE, "mechanism": "LMSR"})

    assert market.is_lmsr()
    assert not market.is_call()
    assert (market.lmsr_depth, market.lmsr_levels) == (20, 5)


def test_any_other_market_has_no_curve_settings():
    market = _parse_market({**BASE, "mechanism": "CALL"})

    assert not market.is_lmsr()
    assert (market.lmsr_depth, market.lmsr_levels) == (None, None)


def test_a_curve_with_no_prices_one_way_has_an_empty_list():
    top = _parse_market_curve({"marketplaceId": 7, "marketId": 12, "sessionId": 30, "q": 92, "depth": 20,
                               "price": 99, "bids": [{"price": 98, "units": 1}], "seq": 4})

    assert top.asks == []
    assert top.bids == [Rung(price=98, units=1)]
