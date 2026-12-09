/**
 * A client given `refreshTokens` renews through it: reads the kept refresh
 * token, exchanges it, and keeps the next, each time.
 *
 * The fm command line keeps one sign-in in a file for every run. Handed the
 * refresh token itself, a client held the next one in memory, and a second run
 * that renewed meanwhile left it a spent token: presenting it again ends the
 * sign-in. Against a loopback server that takes each refresh token once, as
 * fm-server does.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import type { AddressInfo } from "node:net";

import { ConfigurationError, Flexemarkets } from "../src/client.ts";
import type { RefreshTokens } from "../src/types.ts";

const OLD = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJvbGQifQ.b2xk";
const NEW = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJuZXcifQ.bmV3";

interface State { live: Map<string, [string, string]>; renewals: string[]; presented: string[] }

async function withServer(run: (base: string, state: State) => Promise<void>) {
  const state: State = {
    // Each live refresh token, and the access token and next refresh token it is traded for.
    live: new Map([["rt-1", [OLD, "rt-2"]], ["rt-2", [OLD, "rt-3"]], ["rt-3", [NEW, "rt-4"]]]),
    renewals: [],
    presented: [],
  };
  const server = http.createServer((req, res) => {
    const send = (status: number, payload: unknown) => {
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(JSON.stringify(payload));
    };
    if (req.url === "/api/v1/tokens/renew") {
      let body = "";
      req.on("data", (chunk) => (body += chunk));
      req.on("end", () => {
        const presented = String(JSON.parse(body || "{}").refreshToken ?? "");
        state.renewals.push(presented);
        const traded = state.live.get(presented);
        state.live.delete(presented);
        if (!traded) {
          send(401, { error: "REFRESH_TOKEN_INVALID", message: "The refresh token is not a live one" });
          return;
        }
        send(200, {
          token: traded[0], refreshToken: traded[1],
          person: { id: 7, accountId: 1, email: "dev@dev" }, account: { id: 1, name: "dev" },
        });
      });
      return;
    }
    state.presented.push(String(req.headers.authorization));
    if (req.headers.authorization !== `Bearer ${NEW}`) {
      send(401, { error: "ACCOUNT_TOKEN_EXPIRED", message: "JWT expired for dev@dev" });
      return;
    }
    send(200, []);
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  try {
    await run(`http://127.0.0.1:${(server.address() as AddressInfo).port}/api`, state);
  } finally {
    server.close();
  }
}

/** The kept sign-in, as a file would hold it; one renewal at a time, as a lock would allow. */
function kept(): { token: string; keeper: RefreshTokens } {
  const holder = { token: "rt-1", keeper: null as unknown as RefreshTokens };
  let held: Promise<void> = Promise.resolve();
  holder.keeper = (exchange) => {
    const turn = held.then(async () => {
      holder.token = await exchange(holder.token);
    });
    held = turn.catch(() => undefined);
    return turn;
  };
  return holder;
}

test("it signs in through the keeper and keeps the next token", async () => {
  await withServer(async (base, state) => {
    const k = kept();
    const fm = await Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", { refreshTokens: k.keeper });
    try {
      assert.equal(fm.token().token, OLD);
    } finally {
      fm.close();
    }
    assert.deepEqual(state.renewals, ["rt-1"]);
    assert.equal(k.token, "rt-2");
  });
});

test("a renewal after another run renewed presents the token that run kept", async () => {
  // Two runs on one sign-in. The first renews when its access token runs out,
  // after the second has renewed since it connected: it must present the token
  // the second kept, not the spent one it was handed.
  await withServer(async (base, state) => {
    const k = kept();
    const first = await Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", { refreshTokens: k.keeper });
    try {
      const second = await Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", { refreshTokens: k.keeper });
      second.close();
      assert.deepEqual(await first.markets(1), []);
      assert.equal(first.token().token, NEW);
    } finally {
      first.close();
    }
    assert.deepEqual(state.renewals, ["rt-1", "rt-2", "rt-3"], "each refresh token presented once");
    assert.equal(k.token, "rt-4");
  });
});

test("a keeper that does not exchange is refused at connect", async () => {
  await withServer(async (base) => {
    await assert.rejects(
      Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", { refreshTokens: async () => {} }),
      (e: unknown) => e instanceof ConfigurationError && /without exchanging/.test((e as Error).message));
  });
});

test("the keeper's own failure comes back as it was", async () => {
  await withServer(async (base, state) => {
    const unreadable = new Error("login file unreadable");
    await assert.rejects(
      Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", {
        refreshTokens: async () => { throw unreadable; },
      }),
      (e: unknown) => e === unreadable);
    assert.deepEqual(state.renewals, []);
  });
});

test("a keeper and a credential together are refused", async () => {
  await assert.rejects(
    Flexemarkets.connect("refresh:rt-1", "http://127.0.0.1:1/api/marketplaces/1", "kept-test", {
      refreshTokens: async () => {},
    }),
    (e: unknown) => e instanceof ConfigurationError && /one or the other/.test((e as Error).message));
});

test("a keeper that exchanges twice is refused and spends one token", async () => {
  // A second exchange in one renewal would spend a token nobody keeps.
  await withServer(async (base, state) => {
    await assert.rejects(
      Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", {
        refreshTokens: async (exchange) => { await exchange(await exchange("rt-1")); },
      }),
      /exchanged twice/);
    assert.deepEqual(state.renewals, ["rt-1"]);
  });
});

test("a keeper with no token kept is refused before asking the server", async () => {
  await withServer(async (base, state) => {
    await assert.rejects(
      Flexemarkets.connect(null, `${base}/marketplaces/1`, "kept-test", {
        refreshTokens: async (exchange) => { await exchange(" "); },
      }),
      (e: unknown) => e instanceof ConfigurationError && /no refresh token/.test((e as Error).message));
    assert.deepEqual(state.renewals, []);
  });
});
