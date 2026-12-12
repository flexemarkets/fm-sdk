/**
 * An LMSR market, and its curve. An LMSR market that leaves out its depth
 * and levels has the server's; any other market has none, so a robot cannot
 * read a curve setting off a market that has no curve.
 */

import { test } from "node:test";
import assert from "node:assert/strict";

import { parseMarket, parseMarketCurve } from "../src/client.ts";
import { isCall, isLmsr, outcomes } from "../src/types.ts";

const base = { id: 12, marketplaceId: 3050, symbol: "RAIN" };

test("an LMSR market that does not say has the server's depth and levels", () => {
  const market = parseMarket({ ...base, mechanism: "LMSR" });
  assert.equal(isLmsr(market), true);
  assert.equal(isCall(market), false);
  assert.equal(market.lmsrDepth, 20);
  assert.equal(market.lmsrLevels, 5);
});

test("any other market has no curve settings", () => {
  const market = parseMarket({ ...base, mechanism: "CALL" });
  assert.equal(isLmsr(market), false);
  assert.equal(market.lmsrDepth, null);
  assert.equal(market.lmsrLevels, null);
});

test("a curve with no prices one way has an empty list", () => {
  const top = parseMarketCurve({ marketplaceId: 7, marketId: 12, sessionId: 30, q: 92, depth: 20, price: 99,
    bids: [{ price: 98, units: 1 }], seq: 4, at: "2026-12-09T19:45:12Z" });
  assert.deepEqual(top.asks, []);
  assert.deepEqual(top.bids, [{ price: 98, units: 1 }]);
});

function lmsr(id: number, marketplaceId: number, lmsrGroup?: number) {
  return parseMarket({ id, marketplaceId, symbol: `M${id}`, mechanism: "LMSR", lmsrGroup });
}

test("a market in no group, the server's 0, or not LMSR has no group", () => {
  assert.equal(lmsr(12, 3050).lmsrGroup, null);
  assert.equal(lmsr(12, 3050, 0).lmsrGroup, null, "the server's 0 is none");
  assert.equal(parseMarket({ ...base, mechanism: "CALL", lmsrGroup: 3 }).lmsrGroup, null, "a group means nothing off LMSR");
  assert.equal(lmsr(12, 3050, 3).lmsrGroup, 3);
});

test("the outcomes are the group's LMSR markets of its marketplace, by id", () => {
  const yes = lmsr(12, 2, 1);
  const no = lmsr(11, 2, 1);
  const maybe = lmsr(13, 2, 1);
  const markets = [yes, lmsr(14, 2, 2), maybe, lmsr(15, 2), no, lmsr(16, 3, 1)];
  assert.deepEqual(outcomes(yes, markets), [no, yes, maybe]);
  assert.deepEqual(outcomes(maybe, markets), [no, yes, maybe]);
});

test("a market alone in its group, or in none, is its only outcome", () => {
  const alone = lmsr(14, 2, 2);
  const binary = lmsr(15, 2);
  const markets = [alone, binary, lmsr(16, 3, 2)];
  assert.deepEqual(outcomes(alone, markets), [alone], "a group of one is binary");
  assert.deepEqual(outcomes(binary, markets), [binary]);
  assert.deepEqual(outcomes(alone, [binary]), [alone], "never none, read before its marketplace's");
});
