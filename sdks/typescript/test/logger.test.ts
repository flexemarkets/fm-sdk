/**
 * `options.logger` is where a client's desks write what they cannot keep to
 * themselves, in place of `console`.
 *
 * TypeScript was the one SDK whose narration a host could not route: Python's
 * `logging` and Java's `System.Logger` defer to what the application
 * configured, and `console.warn` defers to nothing (fm-sdk#15). The desk's own
 * use of the logger is in desk.test.ts; this is the connect half.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import type { AddressInfo } from "node:net";

import { Flexemarkets, InvalidArgumentError } from "../src/client.ts";
import type { Logger } from "../src/types.ts";

const TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkZXYifQ.ZGV2";

/** A server that renews any refresh token once, and a keeper that holds one. */
async function connected(options: { logger?: Logger }): Promise<Flexemarkets> {
  const server = http.createServer((req, res) => {
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(req.url === "/api/v1/tokens/renew"
      ? JSON.stringify({
          token: TOKEN, refreshToken: "rt-2",
          person: { id: 7, accountId: 1, email: "dev@dev" }, account: { id: 1, name: "dev" },
        })
      : "[]");
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  try {
    const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api`;
    return await Flexemarkets.connect(null, `${base}/marketplaces/1`, "logger-test", {
      ...options,
      refreshTokens: async (exchange) => void (await exchange("rt-1")),
    });
  } finally {
    server.close();
  }
}

test("the logger passed at connect is the one the client's desks write to", async () => {
  const logger: Logger = { warn: () => {}, error: () => {} };
  const fm = await connected({ logger });
  try {
    assert.equal(fm._logger, logger);
  } finally {
    fm.close();
  }
});

test("without a logger the client writes to the console", async () => {
  const fm = await connected({});
  try {
    assert.equal(fm._logger, console);
  } finally {
    fm.close();
  }
});

test("a logger without warn and error is refused before signing in", async () => {
  await assert.rejects(
    Flexemarkets.connect(null, "http://127.0.0.1:9/api/marketplaces/1", "logger-test", {
      logger: { warn: () => {} } as unknown as Logger,
      refreshTokens: async () => assert.fail("signed in with a logger it cannot use"),
    }),
    (e: unknown) => e instanceof InvalidArgumentError && /warn and error/.test((e as Error).message),
  );
});
