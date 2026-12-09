/**
 * An LMSR market, and its curve. An LMSR market that leaves out its depth
 * and levels has the server's; any other market has none, so a robot cannot
 * read a curve setting off a market that has no curve.
 */

import { test } from "node:test";
import assert from "node:assert/strict";

import { parseMarket, parseMarketCurve } from "../src/client.ts";
import { isCall, isLmsr } from "../src/types.ts";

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
