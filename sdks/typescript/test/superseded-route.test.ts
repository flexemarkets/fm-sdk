/**
 * A route fm-server has superseded is said once, to the client's logger
 * (fm-server#1012).
 *
 * The server marks such a route with `Deprecation: @<epoch seconds>` and,
 * where it can name one, `Link: <successor>; rel="successor-version"`. The
 * route keeps answering until it is removed, so nothing else tells a robot's
 * owner that their SDK is calling something on its way out.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import type { AddressInfo } from "node:net";

import { Flexemarkets, supersededRoute, supersededWarning } from "../src/client.ts";
import type { Logger } from "../src/types.ts";

const TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXYifQ.ZGV2";

/** 2026-10-08T00:00Z, the day fm-sdk 0.4 moved onto the model routes. */
const SINCE = 1791417600;

const TAIL = "It answers until it is removed: upgrade fm-sdk before then.";

/** Connect to a server that stamps every read with these headers, and make `calls`. */
async function warnings(
  stamp: Record<string, string>,
  calls: (fm: Flexemarkets) => Promise<unknown>,
): Promise<string[]> {
  const server = http.createServer((req, res) => {
    if (req.url?.startsWith("/api/v1/tokens")) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        token: TOKEN, person: { id: 7, accountId: 1, email: "dev@dev" }, account: { id: 1, name: "dev" },
      }));
      return;
    }
    res.writeHead(200, { "Content-Type": "application/json", ...stamp });
    res.end("[]");
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  const said: string[] = [];
  const logger: Logger = { warn: (m) => void said.push(m), error: (m) => void said.push(m) };
  try {
    const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api`;
    const fm = await Flexemarkets.connect(TOKEN, `${base}/marketplaces/1`, "superseded-route-test", { logger });
    await calls(fm);
  } finally {
    server.close();
  }
  return said;
}

test("a superseded route is said once, with its date and successor", async () => {
  const said = await warnings(
    { Deprecation: `@${SINCE}`, Link: '</api/v1/markets>; rel="successor-version"' },
    async (fm) => { await fm.markets(1); await fm.markets(2); await fm.markets(1); },
  );
  assert.deepEqual(said, [
    `fm-server has superseded GET /api/v1/marketplaces/{id}/markets since 2026-10-08; its successor is /api/v1/markets. ${TAIL}`,
  ]);
});

test("a superseded route with no successor says so", async () => {
  const said = await warnings(
    { Deprecation: `@${SINCE}`, Link: '</api/v1/marketplaces/1/markets?page=2>; rel="next"' },
    (fm) => fm.markets(1),
  );
  assert.deepEqual(said, [`fm-server has superseded GET /api/v1/marketplaces/{id}/markets since 2026-10-08. ${TAIL}`]);
});

test("a route not superseded says nothing", async () => {
  assert.deepEqual(await warnings({}, (fm) => fm.markets(1)), []);
});

test("a deprecation without a date is still said", () => {
  for (const deprecation of ["true", "@soon", `@${Number.MAX_SAFE_INTEGER}`]) {
    assert.equal(supersededWarning("GET /api/v1/x", deprecation, null), `fm-server has superseded GET /api/v1/x. ${TAIL}`);
  }
});

test("numeric segments are one route", () => {
  assert.equal(supersededRoute("/api/v1/marketplaces/12/markets/345/curve"), "/api/v1/marketplaces/{id}/markets/{id}/curve");
  assert.equal(supersededRoute("/api/v1/robots/fm-maker-mvo/parameters/v2"), "/api/v1/robots/fm-maker-mvo/parameters/v2");
});
