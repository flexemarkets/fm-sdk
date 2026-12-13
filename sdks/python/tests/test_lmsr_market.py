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


def _lmsr(id_, marketplace_id, group=None):
    return _parse_market({"id": id_, "marketplaceId": marketplace_id, "symbol": f"M{id_}",
                          "mechanism": "LMSR", "lmsrGroup": group})


def test_a_market_in_no_group_the_servers_0_or_not_lmsr_has_no_group():
    assert _lmsr(12, 3050).lmsr_group is None
    assert _lmsr(12, 3050, 0).lmsr_group is None, "the server's 0 is none"
    assert _parse_market({**BASE, "mechanism": "CALL", "lmsrGroup": 3}).lmsr_group is None, \
        "a group means nothing off LMSR"
    assert _lmsr(12, 3050, 3).lmsr_group == 3


def test_the_outcomes_are_the_groups_lmsr_markets_of_its_marketplace_by_id():
    yes, no, maybe = _lmsr(12, 2, 1), _lmsr(11, 2, 1), _lmsr(13, 2, 1)
    markets = [yes, _lmsr(14, 2, 2), maybe, _lmsr(15, 2), no, _lmsr(16, 3, 1)]

    assert yes.outcomes(markets) == [no, yes, maybe]
    assert maybe.outcomes(markets) == [no, yes, maybe]


def test_a_market_alone_in_its_group_or_in_none_is_its_only_outcome():
    alone, binary = _lmsr(14, 2, 2), _lmsr(15, 2)
    markets = [alone, binary, _lmsr(16, 3, 2)]

    assert alone.outcomes(markets) == [alone], "a group of one is binary"
    assert binary.outcomes(markets) == [binary]
    assert alone.outcomes([binary]) == [alone], "never none, read before its marketplace's"
