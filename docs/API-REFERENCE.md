# Flexemarkets REST & WebSocket API reference

The deep reference behind the SDKs. Every SDK in this repository is a thin,
idiomatic wrapper over the HTTP and STOMP surface described here — read this
when you are building a client in a language we don't ship, debugging a request
the SDK makes on your behalf, or driving the platform from `curl`.

For a task-level introduction aimed at non-developers, see the in-app
**Developer / SDK** guides (`/documentation/SDK-OVERVIEW` and
`/documentation/AUTH-AND-OTP`) on the platform.

- [Base URL and endpoint resolution](#base-url-and-endpoint-resolution)
- [Authentication](#authentication)
- [Acting on behalf of participants (OTP)](#acting-on-behalf-of-participants-otp)
- [Error responses](#error-responses)
- [REST surface](#rest-surface)
- [Snapshots and the sequence contract](#snapshots-and-the-sequence-contract)
- [WebSocket (STOMP)](#websocket-stomp)

---

## Base URL and endpoint resolution

Production runs at `https://api.flexemarkets.com`; the REST base path is
`/api`. All SDKs accept an *endpoint* that names a marketplace and derive the
server base from it by truncating at the `/api` path segment:

| Endpoint value | Resolves to |
|----------------|-------------|
| `2540` (bare digits) | `https://api.flexemarkets.com/api/marketplaces/2540` |
| `https://host/api/marketplaces/123` | used as given; server base = `https://host/api` |
| a readable file path | loaded as Java `.properties`, `endpoint=…` key |

`FM_API_URL` overrides the default host. The marketplace id is the last path
segment of the resolved endpoint — that is where `endpointMarketplaceId` /
`endpoint_marketplace_id` comes from.

## Authentication

Every authenticated request carries a JWT:

```
Authorization: Bearer <token>
```

### Exchange credentials for a token

Every route here is under `/api/v1`, as every route the SDKs call is (fm-server
4.16.0 and later). The same routes still answer without the `/v1` -- at
`/api/tokens`, `/api/otp` -- for clients written before it.

```http
POST /api/v1/tokens
Content-Type: application/json

{"username": "<account>|<email>", "password": "<password>"}
```

The account name and email are joined by a **pipe**. The response also echoes
the token in an `Authorization` response header:

```json
{
  "requestUrl": "https://api.flexemarkets.com/api/v1/tokens",
  "token": "eyJhbGciOiJIUzUxMiJ9…",
  "person": { "id": 123, "email": "user@example.com", … },
  "account": { "id": 45, "name": "myaccount", … }
}
```

`person` and `account` are how a client learns its own user id, account id and
roles without a second round trip.

| Endpoint | Purpose |
|----------|---------|
| `POST /api/v1/tokens` | credential body (above) → token |
| `POST /api/v1/tokens/basic` | same result from an HTTP Basic header, `account\|email:password` |
| `POST /api/v1/tokens/refresh` | re-issue a token for the current session; `401` once the user or account is gone (`GET` also answers, for older clients) |

Already holding a bearer token? `POST /api/v1/tokens` with the token in the
`Authorization` header and an empty password exchanges it for the full
`TokenResult` above — this is what the SDKs do when `~/.fm/credential` contains
a `token=` line instead of a password.

> Resources reject HTTP Basic directly; authenticate
> first, then send the bearer token.

## Acting on behalf of participants (OTP)

To drive many participants at once — running robots, replaying a session — a
**manager** mints short-lived one-time passwords instead of collecting each
participant's password.

**1. Mint (manager only).** `POST /api/v1/otp/manager` requires `ROLE_MANAGER`:

```http
POST /api/v1/otp/manager
Authorization: Bearer <manager token>
Content-Type: application/json

{"userIds": [501, 502, 503]}
```

```json
{
  "expiresAt": "2026-07-28T04:15:00Z",
  "otps": [
    {"userId": 501, "email": "p1@example.com", "otp": "…"},
    {"userId": 502, "email": "p2@example.com", "otp": "…"}
  ]
}
```

Every id must belong to the manager's own account. A single unknown or
cross-account id refuses the **whole batch** with `403 ACCESS_DENIED` — mint per
batch, not per stray id. Bundle OTPs live for **five minutes**.

**2. Redeem.** `GET /api/v1/otp?otp=<otp>` returns a `TokenResult` for that user.
Each OTP is single-use.

`POST /api/v1/otp` is the *other* direction — it mints a single OTP from a
credential body, for handing a signed-in session to another process. It does not
redeem.

No participant password is ever exposed, and impersonation cannot cross account
boundaries.

## Error responses

Failures share one body shape:

```json
{
  "status": "NOT_FOUND",
  "error": "MARKETPLACE_NOT_FOUND",
  "message": "Marketplace not found.",
  "path": "/api/v1/marketplaces/99999999",
  "shortDigest": "F87256"
}
```

| Field | Meaning |
|-------|---------|
| `status` | the HTTP status **name**, not the numeric code |
| `error` | the machine-readable failure kind — branch on this |
| `message` | user-facing text, safe to surface |
| `path` | the request URI |
| `shortDigest` | correlation id; quote it in a bug report to find the server-side record |

**Branch on `error`, not `message`.** The text of `message` can change.

Failure kinds are grouped by domain: `ACCOUNT_*`, `PERSON_*`, `MARKETPLACE_*`,
`MARKET_*`, `SESSION_*`, `ORDER_*`, `ALLOTMENT_*`, `GRANT_*`,
`OWNERSHIP_TRANSFER_*`, plus `ACCESS_DENIED`, `RESOURCE_NOT_FOUND`,
`MISSING_REQUIRED_PARAMETER` and
`UNSUPPORTED_MEDIA_TYPE`. The ones a trading client meets most:

| `error` | Typical status | Cause |
|---------|----------------|-------|
| `ACCOUNT_INVALID_CREDENTIALS` | `UNAUTHORIZED` | bad account/email/password |
| `ACCOUNT_TOKEN_EXPIRED` | `UNAUTHORIZED` | refresh or re-authenticate |
| `ACCESS_DENIED` | `FORBIDDEN` | authenticated but lacking the role |
| `ORDER_INSUFFICIENT_ASSETS` | `BAD_REQUEST` | not enough cash or units to back the order |
| `ORDER_INVALID` | `BAD_REQUEST` | price off tick, outside bounds, bad units |
| `ORDER_ALREADY_CANCELLED` | `BAD_REQUEST` | CANCEL against an order already gone |
| `ORDER_NOT_ALLOWED` | `BAD_REQUEST` | trading not permitted in this market for this user |
| `SESSION_CLOSED` | `BAD_REQUEST` | the session is not open for trading |
| `ALLOTMENT_INVALID` | `BAD_REQUEST` | allocation names an unknown person, marketplace or asset |

`SERVER_ERROR` is internal and should never reach a client; if you see one, the
`shortDigest` is the fastest route to a diagnosis.

## REST surface

Everything below is under `/api/v1`. Paths in the tables are relative to
`/api/v1/marketplaces/{id}` unless they start with `/`. Roles are the
*minimum* required; `ROLE_ADMIN` routes are platform operations, listed for
completeness.

The fm-sdk calls only these. Older spellings — the HAL root at `GET /api`
and its links, the V0 routes under `/api/...`, and the V1 segment routes
these replaced (`orders/active`, `sessions/open`, `holdings/downloads`, ...)
— still answer, for older clients, but a new client should not start there. A
superseded V1 route says so in a `Deprecation` header, with a `Link: <...>; rel="successor-version"` naming its replacement
where the request lets the server spell it.

Each SDK reads that header on every answer, from 0.29, and warns once per route
the first time it sees it: the route with its ids as `{id}`, the date the
server superseded it, and its successor where the `Link` names one. Java writes
it through `System.Logger`, Python through the logger passed to `connect`
(else `fm.client`'s), and TypeScript through the `logger` option (else
`console`). The route keeps answering until it is removed, so the warning is
the time to upgrade.

### Conventions

The same rules hold on every route, so a route you have not read yet works the
way the last one did:

- **Containment.** What belongs to a marketplace is under
  `/marketplaces/{id}/...`; what belongs to one participant in it is under
  `.../participants/{userId}/...`.
- **`me` and `current`.** `me` goes wherever a user id does — and is the
  only one a participant may name; another participant's id is a manager's
  (`participants/me/holding`, `/users/me`, `/accounts/me`), `current`
  wherever a session id does (`sessions/current`).
- **Verbs.** `GET` reads, `POST` to a collection creates, `PUT` creates or
  replaces at a key you chose, `PATCH` changes the fields you send, `DELETE`
  removes — for an order, cancels.
- **A lifecycle is a `state`.** Opening a session, stopping a robot,
  cancelling a transfer: `PATCH` the resource with `{"state": "..."}`.
  Asking for the state it already has is a quiet success; asking for one it
  cannot reach from where it is is refused.
- **Filters are query parameters**, never path segments, and one thing has
  one name everywhere: a market is `?market={marketId}` or `?symbol=`; a
  count is `?limit=`; runs are `?sessions=`; one item is singular, a list
  plural. Enumerated values are upper case (`?state=ACTIVE`). A parameter a
  route does not take is refused with 400, not ignored.
- **Format by header.** CSV is `Accept: text/csv` to read and
  `Content-Type: text/csv` to send; there are no `/uploads` or `/downloads`.
- **`?dryRun=true`** on a request answers what it would do and does nothing.
- **Status.** A create answers 201, with `Location` where what it made can
  be read back (fm-server 4.17; some answered 200 before); a `DELETE`
  answers 204, except where the answer carries something — cancelling an
  order answers the CANCEL the exchange recorded.
- **A growing collection is paged.** Marketplaces, sessions, orders, users,
  connections, accounts, calls, robot launches, study runs, notifications,
  idle accounts and an error's events take `?limit=N` -- the `N` newest by id, at most 5000, in the
  order the whole list is answered in -- and `?before={id}` for the ones
  older than that. While older ones remain, the answer carries
  `Link: <...?before={id}>; rel="next"`; a page without it is the last, even
  a full one. With no `?limit=` the whole list answers, as before
  (fm-server 4.17). The SDKs read these pages with `marketplacesPage`,
  `sessionsPage`, `ordersPage`, `usersPage`, `connectionsPage`,
  `accountsPage` and `callsPage` (`sessions_page` and so on in Python),
  which answer a `Page`: its rows, and `next`, the `before` of the page
  after it -- null on the last.
- **A create can be sent again.** A `POST` with an `Idempotency-Key` header
  is remembered for a day; the same key and body again answers what the first
  answered, with `Idempotent-Replayed: true`, and makes nothing (a different
  body, or the first still being answered, is 409). Every SDK create sends one
  and resends once when the answer is lost (fm-server 4.17). Orders use their
  own `submissionId` instead.

### Marketplaces and markets

| Method & path | Role | Notes |
|---|---|---|
| `GET /marketplaces` | user | the marketplaces the caller may see |
| `POST /marketplaces` | manager | create one from a definition |
| `GET` · `PUT` · `DELETE /marketplaces/{id}` | user · manager · manager | one marketplace |
| `GET markets` | user | its markets; a market's `symbol` is on it |
| `POST markets` | manager | add a market |
| `DELETE markets/{marketId}` | manager | remove a market no order has used |
| `GET participants` | user | the participants the caller may name in a private order: `{name}`, and `userId` for a manager |
| `POST calls` | manager | Clear now: `{"marketId": ...}` calls that call-auction market, while a session is open; 201 with the call (fm-server 4.17; `POST markets/{marketId}/calls` before) |
| `GET markets/{marketId}/curve` | user | where an `LMSR` market is on its curve: `{marketplaceId, marketId, sessionId, q, depth, price, asks, bids, seq, at}`, each rung `{price, units}`, nearest first; refused for any other market, or with no open session |
| `GET markets/{marketId}/phase` | user | where a posted market is in its round: `{marketplaceId, marketId, sessionId, round, phase, running, remainingMs, turn, turns, turnRemainingMs, yourTurn, seq, at}`; refused for any other market, or with no session |
| `PUT markets/{marketId}/phase` | manager | move a posted market on: `{"phase": "SHOPPING"}` shows the posts, `{"phase": "POSTING"}` begins the next round; answers as the `GET` |
| `POST markets/{marketId}/phase/pass` | user | end your own turn in a posted market |
| `GET rounds`, `GET rounds/turns` | manager | each posted market's rounds with their posts, and who shopped in which order; `Accept: text/csv` for the same as CSV. No SDK method |
| `GET markets/{marketId}/indicative` | user | what an `INDICATIVE` call market's book would clear at now: `{marketplaceId, marketId, sessionId, price, volume, seq, at}`, `price` null when nothing crosses; refused for a sealed or continuous market, or with no open session (fm-server 4.17) |
| `GET calls` | manager | every call the marketplace's call markets have made, oldest first; `?sessions=` for one session's (`?sessionId=` before 4.17); `Accept: text/csv` for the same as CSV |

A market's `mechanism` is `CONTINUOUS`, where an order trades the moment it
crosses, or `CALL`, a call auction: orders collect, crossed or not, and a call
clears them all at one price -- the most units traded, then the least
imbalance, then the midpoint of that range. A call market has
`callIntervalSeconds` (null for calls only by Clear now) and `callCarry`
(whether what a call leaves unfilled waits for the next one), and cannot be
private. Its book is sealed: a participant sees their own resting orders and
the trades, not other resting orders. A market from a server without call
auctions reads as continuous.

A call market's `callBook` says what its book shows during the call:
`SEALED`, the default, or `INDICATIVE`, where everyone in the marketplace also
sees the price the book would clear at now and the volume (null and 0 when
nothing crosses), but no orders. A client reads it on subscribe with
`GET markets/{marketId}/indicative` and then applies `CALL-INDICATIVE` frames
with a higher `seq` for the same session; two frames can arrive out of order.
A market from a server without it reads as sealed.

A call market's `callRationing` says who trades at the margin, the one price
level of the long side a call cannot fill whole; better prices always trade
whole, and every trade is at the call's price (fm-server 4.31):
`TIME`, the default, the earlier order first and the last in part;
`PRO_RATA`, each order there by its units, in whole steps of the unit tick,
what whole steps leave going a step at a time to the largest remainder and
then the earlier order; `RANDOM`, in an order drawn from a seed, then as by
time. Each call records the rule it used as `rationing`, and a `RANDOM` call
its `seed`, below 2^53 so every SDK holds it exactly: the same book and seed
clear to the same trades. A market or call from a server without it reads as
`TIME`, with no seed.

Every price, unit and cash amount is an integer counting the smallest step of
its scale, and the scale is on the wire: a market's `priceDecimals` (prices,
the price tick and bounds) and `unitDecimals` (units, the unit tick and
bounds, grants and holdings of its asset), and a marketplace's `cashDecimals`
(cash, available cash, starting capital, payoffs). At `priceDecimals` 2 a price
of 5000 is 50.00. A server that does not send them means 2, 0 and 2 -- cents
and whole units -- and every SDK reads them so: `price_decimals` and so on in
Python. `Decimals.format` and `Decimals.parse` convert exactly, and `parse`
refuses text with more decimal places than the scale rather than rounding it.

| | add a call market | Clear now | Clear all | the calls |
|---|---|---|---|---|
| Java | `createCallMarket(marketplaceId, symbol, name, price, units, Integer intervalSeconds, boolean carry[, String callBook[, String callRationing]])` | `MarketCall clearNow(marketplaceId, marketId)` | `List<MarketCall> clearAll(marketplaceId)` | `List<MarketCall> calls(marketplaceId)`, and `(…, long sessionId)` |
| Python | `create_call_market(marketplace_id, symbol, name, price, units=None, interval_seconds=None, carry=True, call_book=None, call_rationing=None)` | `clear_now(marketplace_id, market_id)` | `clear_all(marketplace_id)` | `calls(marketplace_id, session_id=None)` |
| TypeScript | `createCallMarket(marketplaceId, symbol, name, price, units?, intervalSeconds?, carry?, callBook?, callRationing?)` | `clearNow(marketplaceId, marketId)` | `clearAll(marketplaceId)` | `calls(marketplaceId, sessionId?)` |

Clear all (fm-server 4.48) clears every call market of the marketplace at
once, in one transaction at one timestamp, and answers their calls in the
marketplace's order. Each carries `callGroup` (`call_group`), the id of the
first; a call of one market carries null. `Marketplace.callIntervalSeconds`
(`call_interval_seconds`) is a schedule its call markets share, null when each
keeps its own.

`Market.isCall()` (Java), `Market.is_call()` (Python) and `isCall(market)`
(TypeScript) say whether a market is a call auction;
`Market.showsIndicative()`, `Market.shows_indicative()` and
`showsIndicative(market)` whether it publishes its indicative price, which
`indicative(marketplaceId, marketId)` reads in all three and the stream
delivers as a `CallIndicative`.

A market whose `mechanism` is `LMSR` trades against a house
that prices it on Hanson's logarithmic market scoring rule, so a prediction
market works with one participant. Every order fills at once, a unit at a time
at each unit's price on the curve, rounded to the tick (up to buy, down to
sell), as far as its limit or the range allows, and the rest is cancelled;
nothing rests, a fill-or-kill the curve cannot fill whole is refused, and so
is a `CANCEL`. Its `lmsrDepth` is b, 1 to 200 units, how many units bought
move the price from one half to about 0.73 (20 when the server does not say),
and `lmsrLevels` how many prices it shows each way (5); both are null for any
other market. It opens at one half, its range must include one half, and its
units are whole. The house's orders say `LMSR` in `clientDescription`; the
trades are ordinary trades. A client reads the curve on subscribe with
`GET markets/{marketId}/curve` and then applies `MARKET-CURVE` frames with a
higher `seq` for the same session.

LMSR markets of one marketplace with the same `lmsrGroup` (fm-server 4.64), a
number above 0, are n mutually exclusive outcomes of one event priced on one
joint curve: they open at 1/n, their prices sum to one before rounding to the
tick (three outcomes show 0.33 each), they share one `lmsrDepth`, and each
one's range must include 1/n rather than one half. A trade in one outcome
moves every outcome's price and sends every outcome's `MARKET-CURVE`; an
outcome's `asks` and `bids` are cut to what the house holds, so it can show
fewer asks, or none, once the others have been bought. A group changes, and an
outcome is added or removed, only between sessions. `lmsrGroup` is null for a
market in no group (the server's 0, which a save sends to take a market out of
its group) and for any market not LMSR; with no group, or alone in one, a
market is a single contract as above. `outcomes` lists a market's outcomes
from the marketplace's markets: its group's LMSR markets, by id, or the market
alone.

| | add an LMSR market | its curve | is it one | its outcomes |
|---|---|---|---|---|
| Java | `createLmsrMarket(marketplaceId, symbol, name, price, long unitMaximum, Integer depth, Integer levels)`, and `..., Integer group)` | `MarketCurve curve(marketplaceId, marketId)` | `Market.isLmsr()` | `market.outcomes(markets)` |
| Python | `create_lmsr_market(marketplace_id, symbol, name, price, unit_maximum, depth=None, levels=None, group=None)` | `curve(marketplace_id, market_id)` | `Market.is_lmsr()` | `market.outcomes(markets)` |
| TypeScript | `createLmsrMarket(marketplaceId, symbol, name, price, unitMaximum, depth?, levels?, group?)` | `curve(marketplaceId, marketId)` | `isLmsr(market)` | `outcomes(market, markets)` |

A market whose `mechanism` is `POSTED_OFFER` runs in rounds:
sellers post one resting order each, which nobody else sees; the posts are shown
together and stand; buyers' orders then trade at once or not at all, whatever
their time in force says. `POSTED_BID` swaps the sides. The server refuses an
order the phase does not allow, saying why. `postingSeconds` and
`shoppingSeconds` are how long each phase lasts, null when the manager moves it
on, and with `turnSeconds` set the shoppers go one at a time in a random order.
A client reads the phase on subscribe, applies `MARKET-PHASE` frames with a
higher `seq` for the same session, and reads it again when `SHOPPING` begins
with `turns` above 0, since only the read says its own place, `yourTurn`.

| | is it one | where it is | move it on (manager) | end your turn |
|---|---|---|---|---|
| Java | `Market.isPosted()` | `MarketPhase marketPhase(marketplaceId, marketId)` | `movePhase(marketplaceId, marketId, phase)` | `passTurn(marketplaceId, marketId)` |
| Python | `Market.is_posted()` | `market_phase(marketplace_id, market_id)` | `move_phase(marketplace_id, market_id, phase)` | `pass_turn(marketplace_id, market_id)` |
| TypeScript | `isPosted(market)` | `marketPhase(marketplaceId, marketId)` | `movePhase(marketplaceId, marketId, phase)` | `passTurn(marketplaceId, marketId)` |

### Sessions

| Method & path | Role | Notes |
|---|---|---|
| `GET sessions` | manager | every session, oldest first |
| `GET sessions/current` | user | the live session |
| `PATCH sessions/current` | manager | `{"state": "OPEN" \| "PAUSED" \| "CLOSED"}`; 200 with the session as it now stands, 400 `SESSION_INVALID` for a state it cannot reach |

Opening a **closed** session is what consumes a staged allocation — pausing and
re-opening does not. Resuming a paused session writes a new row, so its `id`
can change; `original` names the run.

### Orders and trades

| Method & path | Role | Notes |
|---|---|---|
| `POST orders` | user | submit a LIMIT (or a CANCEL, the older way to cancel) |
| `DELETE orders/{orderId}` | user | cancel what is left of an order; 200 with the CANCEL order, 404 `ORDER_NOT_IN_MARKETPLACE` |
| `GET orders?state=ACTIVE[&market=\|&symbol=]` | user | the resting book of the current session, with `x-fm-as-of-seq` |
| `GET orders?state=TRADED[&market=\|&symbol=][&limit=][&before=]` | user | the newest `limit` trade legs (default 1000, at most 5000), oldest first, with `x-fm-as-of-seq`; `before` pages back |
| `GET orders[?sessions=]` | manager | every LIMIT and CANCEL row of the runs, unfiltered: the audit and replay view |
| `GET orders?cancelled=false[&sessions=]` | manager | the same less cancelled orders, their CANCELs, and self-crosses |
| `DELETE orders?market=\|symbol=&state=ACTIVE` | manager | withdraw every standing order in one market of a **PAUSED** session; answers the count |
| `GET trades[?market=\|&symbol=][&limit=][&before=]` | user | the newest `limit` trades (default 500, at most 2500), each with both orders, oldest first; `before` pages back |

**The whole tape, a page at a time.** Both trade reads take
`?before={key}`: the newest `limit` trades before that key. A trade's key is
the larger id of its two legs. A full page answers
`Link: <...?before={key}>; rel="next"`, naming the page before it; a short
page is the session's first trades. Seed with the newest trades, then follow
`next` at your own pace. The answer is never cut short by the server's cache
(fm-server 4.6.3).

Submit a limit order:

```http
POST /api/v1/marketplaces/2540/orders
Authorization: Bearer <token>
Content-Type: application/json

{
  "marketId": 8801,
  "type": "LIMIT",
  "side": "BUY",
  "units": 1,
  "price": 950,
  "clientDescription": "my-bot"
}
```

The marketplace is the path's; a body that names a different one is refused.
Cancel with `DELETE /api/v1/marketplaces/2540/orders/771002`, naming any order
of the lineage — a split's remainder cancels the order it came from.

**Prices are integers at the market's `priceDecimals`**: at the default of 2,
`950` is 9.50; at 4 it is 0.0950. Prices must land on the market's
tick and inside its bounds, or the submit fails with `ORDER_INVALID`.
`clientDescription` is free text that surfaces in manager exports and the
connections view — set it to something you can grep for.

Reads default to the **current** run. `orders`, `holdings` and
`connections` take `sessions` to widen that:

| `sessions=` | Selects |
|-------------|---------|
| *(omitted)* | the current session only |
| `all` | every session of the marketplace |
| `last` or `current` | the current session, explicitly |
| `41,42` | those session ids |

Forgetting `sessions=all` is the usual reason an export "loses" a previous
run's orders.

### Holdings and allocations

| Method & path | Role | Notes |
|---|---|---|
| `GET participants/{userId}/holding` | user | one participant's holding; `me` for the caller's own |
| `GET holdings[?sessions=]` | user | every holding the caller may see: all of them to a manager, their own to a participant |
| `GET holdings[?sessions=]`, `Accept: text/csv` | manager | the holdings export |
| `POST allocations` | manager | stage an allocation from allotments (JSON) |
| `POST allocations`, `Content-Type: text/csv` | manager | stage one from a holdings CSV, the file as the body |
| `GET allocations/{allocationId}/allotments` | manager | an allocation's allotments |
| `GET allocations/impact` | manager | what re-allocating would reset |
| `DELETE allocations` | manager | drop the staged allocation |
| `DELETE participants/{userId}/allotments` | manager | remove one participant's allotments |
| `GET state` · `PUT state` (`text/csv`) | manager | the staged per-participant private state |
| `POST adjustments` | manager | give or take cash or one market's units, or change a participant's rights in a market, in the session under way (below) |
| `GET adjustments[?sessionId=]` | manager | the adjustments of one run, or of every run |

**Adjustments** change a holding while a session is open or paused, between
two orders, on the marketplace's order queue. The body names the participant
and one change; amounts are signed decimal text at the marketplace's places:

```json
{"ownerId": 42, "cash": "5.00", "reason": "late arrival"}
{"ownerId": 42, "marketId": 7, "units": "-2"}
{"ownerId": 42, "marketId": 7, "canSell": false}
{"ownerId": 42, "marketId": 7, "shortUnits": "3"}
```

The answer is the adjustment as recorded: `id` (from the order id sequence),
`kind` (`GRANT`, `JOIN` or `RIGHTS`), `marketplaceId`, `sessionId`,
`originalSessionId`, `ownerId`, `marketId`, `cash`, `units`, `shortUnits`
(whole counts at the marketplace's cash and the market's unit places, as a
holding's are), `canBuy`, `canSell`, `reason`, `actingManagerId`,
`createdDate`. Refused (400) with no session
under way, for someone with no allotment in it, for cash and units together
or neither, for zero, for more places than the marketplace keeps, for taking
more than is available (resting orders' reservations included), for taking
away a side with resting orders on it, and for lowering a short allowance
below what is used. The participant is sent a `HOLDING-UPDATE`.

A holding's `cash` and `units` include adjustments; `adjustedCash`, and each
position's `adjustedUnits` and `adjustedShortUnits`, are their net since the
open, so trading's change is `cash - initialCash - adjustedCash`. `canBuy` and
`canSell` are the current rights, and the short allowance is
`initialShortUnits + adjustedShortUnits`. The holdings export adds
`cash__adjusted` and each market's `<SYMBOL>_<id>__adjusted` with
`?adjusted=true`. Adjustments end with the run; a study carries the close,
adjustments included.

An upload or allocation **stages** the next allocation. It lands when a
**closed** session is opened. CSV column formats are documented in the in-app
guides (`/documentation/HOLDINGS-CSV`, `/documentation/USERS-CSV`,
`/documentation/ORDERS-CSV`).

### Widgets, panels and series

Content a robot pushes into a participant's view, and the price series the
server samples for a return chart. Both are shown by panels a manager places
in the marketplace's view (`fm.view`); a payload for a key no panel names is
stored and not shown, so a robot can start before the view is finished.

| Method & path | Role | Notes |
|---|---|---|
| `POST widgets` | manager | push one widget, or a JSON array of them (one request for sixty traders, not sixty) |
| `PUT widgets/{key}` | manager | the marketplace's widget at that key |
| `PUT participants/{userId}/widgets/{key}` | manager | one participant's |
| `DELETE widgets/{key}` · `DELETE participants/{userId}/widgets/{key}` | manager | take a key down; 204, or an empty 404 when nothing was there |
| `GET widgets` | user | the caller's snapshot: the marketplace's widgets and their own |
| `GET widgets?participant=all` | manager | everything pushed, both scopes |
| `GET participants/{userId}/widgets` | user | what one participant sees; `me` for the caller |
| `GET widget-limits` | user | the content caps and push rates |
| `GET panels` · `GET participants/{userId}/panels` | user | the panels' values: every participant's to a manager, the caller's own otherwise |
| `PUT config/fm.view?dryRun=true&participant={userId}` | manager | what a draft view would show that participant, saving nothing |
| `GET series` | user | the sampled price series of the current session, per market and period |

A widget is:

```jsonc
{ "target": { "scope": "USER", "userId": 8123 },   // or {"scope":"MARKETPLACE"}, the default
  "key": "role",                                    // [A-Za-z0-9_-]{1,64}; the panel's option
  "title": "Your role",                             // optional
  "emphasis": "strong",                             // normal | strong | warn
  "ttlSeconds": 60,                                 // optional: panels stop showing the widget this long after the push
  "content": { "kind": "text", "lines": ["You are a SELLER"] } }
```

`content` is one of four closed kinds; there is no markup kind and no
formula language:

| `kind` | Shape | Caps |
|--------|-------|------|
| `text` | `{"lines": [string]}` | 50 lines of 500 |
| `kv` | `{"items": [{"label", "value", "format"?}]}` | 50 items |
| `table` | `{"columns": [{"label", "align"?, "format"?}], "rows": [[cell]]}` | 8 columns × 50 rows, every row as wide as the columns |
| `log` | `{"lines": [string], "cap"?}` | appends to the log already there; keeps the newest `cap` (default 100, at most 500) |

Cells are strings, numbers or booleans. `format` is an enum — `plain`,
`price` (cents, shown in dollars), `units`, `percent`, `signed-percent` —
not a format string; the renderer owns presentation. `align` is `left`,
`right` or `center`. The whole `content` is at most 8 KB.

A push to the same `(scope, user, key)` **replaces** the last one — that is
how stale content is cleared. A participant's own widget outranks the
marketplace's of the same key for them. Widgets are cleared when the session
closes and kept across a pause. Rates: about 200 pushes a second per
marketplace and 2 a second per targeted participant, with a small burst; a
batch over either is refused whole with `429 WIDGET_RATE_LIMITED`, and a
malformed one with `400 WIDGET_INVALID` naming the field.

From the SDKs, on a manager's connection — the push, the take-down and the
read-back of everything; the participant snapshot, `widget-limits` and
`series` have no SDK call:

| | Push | Take down | Everything pushed |
|---|---|---|---|
| Java | `List<Widget> pushWidgets(long marketplaceId, List<WidgetPush> widgets)` | `boolean removeWidget(long marketplaceId, String key)`, and `(…, long userId)` | `List<Widget> allWidgets(long marketplaceId)` |
| Python | `push_widgets(marketplace_id, widgets) -> list[Widget]` | `remove_widget(marketplace_id, key, user_id=None) -> bool` | `all_widgets(marketplace_id) -> list[Widget]` |
| TypeScript | `pushWidgets(marketplaceId, widgets): Promise<Widget[]>` | `removeWidget(marketplaceId, key, userId?): Promise<boolean>` | `allWidgets(marketplaceId): Promise<Widget[]>` |

```python
from fm import WidgetPush, WidgetTarget

fm.push_widgets(marketplace_id, [
    WidgetPush(key="role", title="Your role", emphasis="strong",
               target=WidgetTarget("USER", user_id=8123),
               content={"kind": "text", "lines": ["You are a SELLER"]}),
])
fm.remove_widget(marketplace_id, "role", user_id=8123)   # True; False if nothing was there
```

`pushWidgets` always sends one array, however many widgets, since the rate
limit counts requests. `WidgetPush` and `WidgetTarget` are the body above,
field for field; `content` is passed through as a map and checked by the
server alone. `Widget` is what the server stored: the push's fields flattened
(`scope`, `userId`), plus `id`, `marketplaceId` and the `createdDate` /
`lastModifiedDate` of the first and latest push — `ttlSeconds` counts from the
latter. The server stores an absent `emphasis` as `normal`.

`removeWidget` answers `true` for a 204 and `false` for the empty 404 that
means nothing was there; a 404 with a failure body (`MARKETPLACE_NOT_FOUND`)
raises like any other failure. `400 WIDGET_INVALID` raises the SDK's
invalid-argument error. `429 WIDGET_RATE_LIMITED` has no type of its own: it
raises the generic HTTP error (`HttpException` / `HttpError`) with
`statusCode` 429 — back off and push the batch again.

### Robots

| Method & path | Role | Notes |
|---|---|---|
| `POST participants/me/robot-launches` | user | `{robotId, ...}` → 201 with `Location` |
| `GET robot-launches[?state=LIVE]` · `GET robot-launches/{launchId}` | user | launches, or one |
| `PATCH robot-launches/{launchId}` | manager | `{"state": "STOPPED"}` |
| `GET robots` | user | each robot the host offers: `{manifest, enabled, configuration}` |
| `PUT robots/{robotId}/parameters/{paramName}` | manager | `{value}` fixes it; `{value, min, max, step}` exposes it in that range |

A manager decides two things per parameter: its value, always, and whether
participants may move it. A fixed parameter shows read-only on the launch
form; an exposed one is a control over the manager's range, starting at
`value`. The server refuses a parameter the robot does not declare, a
`platform` one, and a range outside the robot's own `min`/`max`. Reading the
catalogue asks the robot host, so it fails when the host is down.

From the SDKs:

| | Read the catalogue | Fix or expose a parameter |
|---|---|---|
| Java | `List<MarketplaceRobot> marketplaceRobots(long marketplaceId)` | `RobotParameterConfig configureRobotParameter(long marketplaceId, String robotId, String paramName, String value, RobotParameterControl control)` |
| Python | `marketplace_robots(marketplace_id) -> list[MarketplaceRobot]` | `configure_robot_parameter(marketplace_id, robot_id, param_name, value, control) -> RobotParameterConfig` |
| TypeScript | `marketplaceRobots(marketplaceId): Promise<MarketplaceRobot[]>` | `configureRobotParameter(marketplaceId, robotId, paramName, value, control): Promise<RobotParameterConfig>` |

```java
// The study's penalty, fixed: participants see 0.03 and cannot change it.
fm.configureRobotParameter(marketplaceId, "fm-maker-mvo", "penalty", "0.03", null);

// Or exposed between 0.01 and 0.05, starting at 0.03.
fm.configureRobotParameter(marketplaceId, "fm-maker-mvo", "penalty", "0.03",
        new RobotParameterControl(new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("0.01")));

// Or exposed with no starting value: each participant picks their own.
fm.configureRobotParameter(marketplaceId, "fm-maker-mvo", "penalty", "",
        new RobotParameterControl(new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("0.01")));
```

A null `control` is fixed, and the SDK then sends the value alone: the server
reads any bound as a control. An empty value with a range (fm-server 4.61) gives no
starting point: a launch is refused, naming the range, until the participant
picks a value. `MarketplaceRobot.configuration` lists only the
parameters a manager has set; one with no entry runs on the manifest's
`defaultValue` (the wire's `default`) and is not shown to participants.
`RobotParameter.min`/`max` are the robot's hard bounds, null when it declares
none. Bounds are `BigDecimal` in Java and numbers in Python and TypeScript.

### Studies

A study is an experiment the platform can set up for a manager. The study's own
logic plans the marketplaces and the rotations, and the server creates and
stages them. See [the study contract](STUDY-CONTRACT.md) to write one.

| Method & path | Role | Notes |
|---|---|---|
| `GET /studies` · `GET /studies/{id}` | user | the studies this server can set up: id, name, description, parameters (the manifest's `ParameterSpec`, with defaults) |
| `POST /studies/{id}/runs` | manager | `{parameters, participantIds}` → creates the study's marketplaces (markets, `fm.view`, an initial session), stages each one's first rotation, and answers 201 with the run |
| `POST /studies/{id}/runs?dryRun=true` | manager | the same body → the plan it would make: marketplaces, rotations, roster — nothing created |
| `GET /studies/runs[?marketplace={marketplaceId}]` | manager | the account's runs, newest first |
| `GET /studies/runs/{runId}` | manager | one run: parameters, the whole plan, `marketplaceIds` by the study's key, `progress` |
| `PATCH /studies/runs/{runId}/rotations/{n}` | manager | `{"state": "STAGED"}` stages rotation `n` (1-based, across the run); `{"state": "SETTLED"}` settles it |
| `GET /studies/runs/{runId}/roster` | manager | the roster the study hands out, as CSV; empty when it has none |

`parameters` is a map of parameter name to its value as text; a missing name
takes the default. A parameter the study refuses answers `400
STUDY_SETUP_INVALID` naming it, and creates nothing. Every `participantId`
must be one of the caller's account's people. Smith 62 plans two
marketplaces, `private` and `public`, and runs its four rotations private,
public, public, private.

### Users and accounts

| Method & path | Role | Notes |
|---|---|---|
| `GET /users` · `GET /users/me` · `GET /users/{id}` | user | users in the account, the caller, one user |
| `POST /users` | manager | create a user; with `Content-Type: text/csv`, create many |
| `PATCH /users/{id}` | manager | change the fields sent |
| `PUT` · `DELETE /users/{id}/roles/{role}` | manager | grant · revoke a role |
| `PUT` · `DELETE /users/{id}/archive` | manager | archive · unarchive |
| `DELETE /users/{id}[?dryRun=true]` | manager | delete a user, or ask whether it can be |
| `PUT /users/me/password` | user | change the caller's password |
| `POST /accounts` | — | sign up |
| `GET /accounts[?approval=PENDING\|APPROVED\|SUSPENDED]` | manager | accounts (an administrator sees all) |
| `GET` · `DELETE /accounts/{id}` | admin | one account |
| `POST /accounts/{id}/approvals` | admin | `{approve, description}` → 201 |
| `PATCH` · `DELETE /accounts/me` | manager | change · close the caller's account |

### Configuration and notifications

| Method & path | Role | Notes |
|---|---|---|
| `GET config` · `PUT` · `DELETE config/{key}` | user · manager | a marketplace's configuration, raw strings |
| `GET /accounts/me/config` · `PUT` · `DELETE /accounts/me/config/{key}` | user · manager | the account's |
| `GET /users/me/notifications` · `GET notifications` | user | what is showing to the caller, and in a marketplace |
| `PUT /notifications/{id}/dismissals/me` | user | dismiss one, for the caller |

### Connections and version

| Method & path | Role | Notes |
|---|---|---|
| `GET connections[?open=true][&sessions=]` | manager | every client connection to the marketplace, terminated included, unless filtered |
| `GET /connections` | manager | open connections across the account |
| `GET /api/version` | — | server build version (unversioned, as the bootstrap routes are) |

## Snapshots and the sequence contract

The V1 snapshot endpoints exist so a client can seed local state without
receiving a large bulk push over the WebSocket. Both return a response header:

```
x-fm-as-of-seq: 41207
```

That is the value of the marketplace's monotonic `ORDERS-UPDATE` counter at the
moment the snapshot was read. The reconciliation rule is:

> **Apply** a WebSocket delta whose `seq` is **greater than** the snapshot's
> `as-of-seq`. **Skip** one whose `seq` is less than or equal.

The recommended seeding order is: subscribe first (buffer incoming deltas), then
`GET …/orders?state=ACTIVE`, then drain the buffer under the rule above. Subscribing
after the snapshot leaves a hole.

The counter is per-marketplace and advances once per logical broadcast, shared
across every subscriber — so two clients see the same `seq` for the same event.
The snapshot's own read is not locked against concurrent publishes, so a
narrow race window remains; treat a one-frame overlap as normal and re-snapshot
if your book detects a crossed state.

`orders?state=TRADED` accepts `limit` (default 1000, hard ceiling 5000) and returns
both legs of each trade, **oldest first**. Which trades and what order they
arrive in are separate decisions: you get the newest `limit` of them, handed
back in the order they happened, so appending the snapshot to a trade tape
leaves the newest trade at the end.

fm-server 4.3.1 and earlier answered newest-first. `Tape` sorts each batch by
time, so it is right against either.

## WebSocket (STOMP)

STOMP 1.2 over a raw WebSocket. No SockJS fallback.

```
wss://api.flexemarkets.com/api/v1/events
```

The same bearer token authenticates the connection, by either route:

- **HTTP handshake header** — `Authorization: Bearer <token>` on the WebSocket
  upgrade request. What the Python, Java and TypeScript SDKs do.
- **STOMP `CONNECT` header** — `authorization: Bearer <token>` in the CONNECT
  frame. What browsers must do, since they cannot set headers on a WebSocket
  handshake.

Two further `CONNECT` headers are conventional and worth sending: an
`agent-description` identifying your client, and `marketplace-id`. Both surface
in the manager's connections view.

Origins are allow-listed server-side, so browser clients must be served from a
registered origin; non-browser clients are unaffected.

### Destinations

Subscribe to all three when entering a marketplace:

| Destination | Carries |
|-------------|---------|
| `/user/queue/marketplaces/{id}` | everything addressed to *you* — the subscribe seed, `ORDERS-UPDATE`, `HOLDING-UPDATE`, `SESSION-LIST` |
| `/topic/marketplaces/{id}` | marketplace-wide broadcasts — `SESSION-UPDATE`, `PARTICIPANTS-UPDATE`, `CALL-UPDATE`, `CALL-INDICATIVE`, `SERIES-UPDATE` |
| `/app/marketplaces/{id}` *or* `/app/v1/marketplaces/{id}` | the trigger that makes the server send the seed |

The `/app` subscription is what selects the **wire version**:

- `/app/marketplaces/{id}` — **V0**. The seed includes a bulk `ORDERS-UPDATE`
  snapshot of the whole book.
- `/app/v1/marketplaces/{id}` — **V1**. Same lifecycle messages, but the bulk
  `ORDERS-UPDATE` is empty; pull the book from
  `GET /api/v1/marketplaces/{id}/orders?state=ACTIVE` instead. V1 exists because a
  busy marketplace's bulk snapshot could exceed the per-session outbound buffer
  and kill the connection. **Prefer V1 for anything that might see load.**

The `/user/queue` and `/topic` destinations are identical in both versions;
only the `/app` prefix flips.

Manager actions are sent, not subscribed:

| Send destination | Effect |
|------------------|--------|
| `/app/marketplaces/{id}/open` | open the session |
| `/app/marketplaces/{id}/pause` | pause the session |
| `/app/marketplaces/{id}/close` | close the session |
| `/app/marketplaces/{id}/sessions/current` | request a fresh `SESSION-LIST` |

### Orders over the socket

A limit or a cancel can go on the socket instead of REST:
`SEND /app/marketplaces/{id}/orders`, with the body `POST orders` takes and a
`submissionId` of your choosing. fm-server takes one socket's orders in the
order sent, so a client may send the next before the last is answered.

```json
{"marketplaceId": 2540, "marketId": 8801, "type": "LIMIT", "side": "BUY",
 "units": 1, "price": 950, "submissionId": "3f0c…"}
{"marketplaceId": 2540, "marketId": 8801, "type": "CANCEL", "original": 771002,
 "submissionId": "9a41…"}
```

A cancel names the order by its `original`, as the exchange matches it --
not, as `DELETE orders/{orderId}` does, by any order of its lineage. For an
order as it was answered, `original` is its `id`; the `id` of a split's
remainder matches nothing, and the CANCEL is recorded, consumed by itself.

Each order is answered on `/user/queue/marketplaces/{id}`, matched to it by
`submissionId`:

| Outcome | Answer |
|---|---|
| placed | the `ORDERS-UPDATE` fan-out, whose rows include the order with its `submissionId`. For a cancel, the CANCEL row carries the cancel's `submissionId`; the LIMIT it consumed carries its own |
| refused | `ORDER-REJECTED`, with a `submission-id` header and the body REST would have answered |
| sent again, already placed | `ORDER-ACCEPTED`, with a `submission-id` header and the order the first made |

An order sent again after a reconnect under the same `submissionId` makes
nothing new; the server answers with the order it already made.

The SDKs send this way with `sendLimit` and `sendCancel` (`send_limit`,
`send_cancel` in Python), the socket counterparts of `submitLimit` and
`submitCancel`, with the same arguments. Each returns a `PendingOrder` at
once, which completes with what the REST call returns, or fails with what it
throws. Both go on one socket per marketplace, opened by the first and closed
with the client, in the order sent:

- at most 64 are unanswered at once; the next waits for an answer;
- one the socket could not send waits up to 5 s for it to come back, then
  fails with `ConnectionFailed` and no status, as not sent;
- every one sent and still unanswered is sent again, in order, when the
  socket comes back;
- one sent and unanswered when the client closes fails with
  `OrderOutcomeUnknown`: it may have been placed.

A cancel names its order by its id or, since fm-server 4.20, by the submission
id it was sent with, so an order can be cancelled before it is answered:
`sendCancel(marketplaceId, marketId, pending.submissionId())`, or
`originalSubmissionId` on the CANCEL on the wire, in place of `original`. Only
the caller's own LIMIT orders are found. See [`SUBMIT-RATE.md`](SUBMIT-RATE.md)
for when to use which call.

### Message types

Every frame carries a `message-type` header naming the payload:

| `message-type` | Payload |
|----------------|---------|
| `VERSION` | wire version, currently `3` — sent first on subscribe |
| `SESSION-UPDATE` | the session and its state (`OPEN` / `PAUSED` / `CLOSED`) |
| `HOLDING-UPDATE` | the recipient's holding after a fill, an allocation, or a manager's adjustment to it (user queue; a manager is not sent other people's) |
| `PARTICIPANTS-UPDATE` | `{"sessionId": <run>, "joined": <how many>}` after people join a session under way, such as a load's robot participants (topic). It never says who: read the participants again |
| `ORDERS-UPDATE` | an array of order events — the book delta |
| `SESSION-LIST` | the marketplace's sessions |
| `PANELS-UPDATE` | the recipient's evaluated `score` panels, values only (user queue) |
| `SERIES-UPDATE` | a market's sampled price series on one period grid: a snapshot in the subscribe burst, then one point per boundary (topic) |
| `WIDGETS-UPDATE` | pushed widgets: a snapshot of what the recipient may see in the subscribe burst, then upserts and removals (topic for the marketplace's, user queue for their own) |
| `CALL-UPDATE` | a call of a call-auction market, as `GET calls` answers each (topic); its trades come as an `ORDERS-UPDATE`. The stream delivers it as a `MarketCall` |
| `MARKET-CURVE` | where an `LMSR` market is on its curve, as `GET markets/{marketId}/curve` answers it (topic), after each batch that moved it. The stream delivers it as a `MarketCurve`; keep the highest `seq` per session |
| `MARKET-PHASE` | where a posted market is in its round, as `GET markets/{marketId}/phase` answers it but with no `yourTurn` (topic), at each change. The stream delivers it as a `MarketPhase`; keep the highest `seq` per session |
| `CALL-INDICATIVE` | what an `INDICATIVE` call market's book would clear at now, as `GET markets/{marketId}/indicative` answers it (topic), sent only when it changed. The stream delivers it as a `CallIndicative`; keep the highest `seq` per session |
| `ORDER-REJECTED` | an order sent on the socket and refused: REST's failure body, with a `submission-id` header (user queue) |
| `ORDER-ACCEPTED` | an order sent on the socket again, already placed: the order, with a `submission-id` header (user queue) |
| `ERROR` | `{"error": "…"}`, e.g. the marketplace isn't available |

Additional headers on every frame: `system-current-time-millis`,
`local-datetime`, `instant-now`. `ORDERS-UPDATE` frames add `seq` (a string).

An `ORDERS-UPDATE` may legitimately carry an **empty** array: the server always
pushes, even when per-subscriber filtering drops every order, so that the `seq`
you receive never appears to skip. Treat empty as a no-op, not as a gap.

Self-crossing pairs are translated before delivery — the owner sees CANCEL
events rather than two raw LIMIT events that would render as fake trades.

### Transport limits

| Setting | Value |
|---------|-------|
| Heartbeat | server offers 30 s each way |
| Inbound message size limit | 500 KB |
| Per-session outbound buffer | 4 MB |
| Send time limit | 20 s |

Exceeding the outbound buffer terminates the session — which is precisely what
the V1 subscribe path is designed to avoid.

Negotiate a heartbeat **below** 30 s if anything between you and the server has
its own idle timeout. The web app uses 25 s each way.

### Reconnecting

On reconnect, re-subscribe and **re-seed**: a fresh `active` snapshot plus the
`as-of-seq` rule. Do not assume the local book survived the gap. A missing
`seq` in the delta stream means frames were dropped; the fix is the same
re-snapshot, not a replay request.

---

## See also

- [Sending orders at rate](SUBMIT-RATE.md)
- [The order model](ORDER-MODEL.md)
- [Writing a robot plugin](FM-ROBOTS.md)
- [`../sdks/python/README.md`](../sdks/python/README.md) · [`../sdks/java/README.md`](../sdks/java/README.md) · [`../sdks/typescript/README.md`](../sdks/typescript/README.md) — per-language quickstarts
