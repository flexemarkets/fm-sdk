# Public API changes under consideration, and where they stand

**Status (2026-10-20):** the SDK is at ~~0.6.0~~ 0.7.0 (released 2026-10-20: an order carries its counterparty's id, `ownerTargetId`; nothing below). Shipped: item 1 in 0.4.0
(d245f1c, 2026-10-08); item 2's Java `System.Logger` and item 4's SDK half in
0.3.1 (9d43ad3, 2026-09-23). Not done and not rescheduled: item 2's TypeScript
logger and both questions in item 3. Item 4's consumer side is done in
fm-robots (16a3de3de, 2026-10-23): Venture reports a stale book through
`StreamHealth`, which can now write to a study's `RunLog`, because `fm-lib-robot`
has reached `fm-lib-cli` since; the `System.Logger` turn below was not needed.

**0.4.0 ships with fm-server 4.6 and moves straight onto its model-REST
routes** (fm-server `docs/API-V1.md` §4, decided 2026-10-07). That release and
this one are the same release: item 1 lands on the model forms, not on today's
V1 routes, so the SDK migrates once. The panel calls (`participants/me/panels`,
the filtered `GET panels`, the `config/fm.view?dryRun=true` preview) were to
arrive then too; none is in the SDK as of 0.7.0. Widgets and `uploadState` ship earlier, in 0.3.x, on routes 4.6 keeps
as aliases.

What 0.3.0 left on the table. Each item carries the reasoning that produced it,
so a later reader can tell what has not been got to from what was looked at and
declined. Nothing here is scheduled, and everything under **Open** breaks a
consumer, which is why none of it fits a patch release.

What 0.3.0 *settled* is in [UPGRADING.md](UPGRADING.md#03-from-02x) and is not
revisited. This file replaces `DESIGN-0.3.md`: 0.3.0 shipped without taking any
of it, so both of that file's items carry forward unchanged in substance, with
their status brought up to date. Items 2, 3 and 4 are new.

---

## Open

### 1. HAL-less and V1-only — done in 0.4.0

*Shipped: see [UPGRADING.md](UPGRADING.md#04-from-03x) for the route each call
moved to and the four calls that answer differently. Three decisions taken
while building it, 2026-10-08: `deleteMarketplace` needed a V1 route and
`orders(marketplaceId)` a server-side filter, both added in fm-server 4.6.3
rather than worked around here; `approveAccount` keeps taking the name and
looks the id up. `sdks/fixtures/routes/routes.json` holds all three SDKs to
the same requests. What follows is the reasoning as it stood before the work.*

*Carried from DESIGN-0.3 §1. Still the headline item, and no longer blocked:
every route it needs has been served since fm-server 4.5.0. What is left is
SDK work.*

The SDK reads `GET /api`, pulls hrefs out of `_links` and rebases them onto the
configured endpoint. It should call versioned `/v1` routes and mention HAL
nowhere.

**Why it should not wait.** fm-server 4.5.6 (2026-09-25) stopped exporting
three Spring Data repositories, and the `marketplaces`, `orders` and `users`
links left the API root with them. From that deploy until 4.5.7 restored them
48 minutes later, every SDK client failed with "Link 'marketplaces' not found
in API root": fm-manager, the Python SDK, the robots. Nothing on the server
noticed, because the root still answered 200; it just lacked the links.
fm-server now checks the root against the links released SDKs navigate
(`RepositoryExportTest`), but a client that finds its routes through the root
stays one server refactor away from the same outage.

**The server side is done.** fm-server#968 was then still open, but only for this
SDK half (closed 2026-10-09 with 0.4.0). The note this item used to carry ("three routes are still missing")
was wrong by the time it was written: the routes shipped in 4.5.0 (fm-server
`e2305ea29`, `7c45832a0`), and #964, #965 and #966 closed into #968 because it
covered them, not because it had not been done. See the 2026-09-08 comments
on #968.

**What the SDK resolves is seven links, not five.** `accounts`,
`marketplaces`, `orders`, `usersJson`, `sessionOrdersJson`, `symbolOrdersJson`
and `symbolTradesJson`. The Python SDK also uses `users`, which Java and
TypeScript do not, so the switch has to be audited in all three languages, not
against one. Every other path is built by appending segments. A `_v1()`
helper already exists and is used at three call sites.

**Where each one goes**, checked against fm-server 4.5.7:

| Root link | v1 route | Note |
|---|---|---|
| `accounts` | `POST` and `GET /api/v1/accounts`, `GET` and `DELETE /api/v1/accounts/{id}` | all four verbs the SDKs use. Sign-up (`POST`) is anonymous |
| `usersJson` | `GET /api/v1/users` | same handler as `/api/users-json`, unpaginated, keeps the owner flag |
| `users` (Python only) | `DELETE /api/v1/users/{id}` | |
| `orders` | `POST /api/v1/marketplaces/{id}/orders` | submit, and cancel as an order with `type: CANCEL`. The marketplace moves from the body to the path, and a body that disagrees is refused |
| `marketplaces` | `/api/v1/marketplaces/...` | `symbols()` is retired: read `symbol` off `/{id}/markets`. `privateTraders` is `/{id}/private-names`, a segment rather than a link, which is why a link count missed it |
| `symbolOrdersJson` | `GET /api/v1/marketplaces/{id}/orders/active?symbol=` | |
| `symbolTradesJson` | `GET /api/v1/marketplaces/{id}/orders/recent-trades?symbol=` | |
| `sessionOrdersJson` | `GET /api/v1/marketplaces/{id}/orders/by-sessions` | **the one shape change:** MANAGER-gated and `List<Order>`, where V0 was ungated and returned `List<OrderDto>` |

**Everything else the SDK reaches is already versioned.** `MarketplaceV1Controller`
publishes `/{id}/markets`, `/{id}/markets/{marketId}`, `/{id}/holdings` with
`me`, `uploads` and `downloads`, `/{id}/allocations`, `/{id}/allotments`, and
`/{id}/sessions` with `open`, `pause`, `close` and `current`. `TradeV1Controller`
covers trades.

Once all seven are gone, `ApiRoot` and `_process_template` go with them.
`ApiRoot` is already private in all three languages, so deleting it needs no
version bump.

### 2. Diagnostics: three languages, three postures

*New in 0.4. Raised by the run of 2026-09-22, where a study ran through a
dropped stream and left no evidence it had.*

The SDK narrates what it cannot keep to itself — a transport error, an
unreadable frame, a failed reseed, a sequence gap, a proxy that is not
forwarding the request scheme. Where that narration goes differs by language,
and one of the three was made consistent in 0.3.x:

| SDK | Narration | Assessment |
|---|---|---|
| Python | `logging.getLogger(__name__)` in `desk.py`, `events.py` | the canonical library pattern; nothing to do |
| Java | `System.Logger` | brought level with Python in 0.3.1 (9d43ad3); was `System.err.println` |
| TypeScript | `console.warn` / `console.error` | the Node idiom, but the only one a host cannot redirect |

**The question for 0.4 is whether TypeScript needs an injectable logger.** It is
the one of the three where a host has no way to route SDK output into its own
logs: Python's `logging` and Java's `System.Logger` both defer to whatever the
application configured, and `console.warn` defers to nothing. The counter-argument
is that `console.warn` *is* what Node libraries do, and that adding a
`logger?: Logger` option is new public API in an alpha SDK to solve a problem
nobody has filed.

**What is NOT the question.** All three SDKs already expose typed hooks for the
events that matter — `onGap`/`on_gap` and `onRecovery`/`on_recovery` — and those
are the interface. The narration is the fallback for a caller who subscribed to
neither. Anyone who wants these events in their own telemetry can have them
today, in any of the three languages, without this change; fm-robots simply
never subscribed until 2026-09-23.

So this is a convenience question, not a capability one, and it should be priced
that way.

**Decided 2026-12-09: yes, in TypeScript and Python (fm-sdk#15, 0.29).**
TypeScript's `connect` takes `options.logger` (`warn` and `error`, which
`console` has and stays the default); Python's takes `logger=`, a
`logging.Logger` or `LoggerAdapter`, in place of the module loggers -- so an
adapter per robot can name it on every line. Java's `System.Logger` already
defers to the application and is unchanged.

### 3. Per-market subscriptions have no all-markets form

*New in 0.4. Raised while reviewing the Desk surface on 2026-09-23.*

The seven subscriptions split two ways, and the split is clean:

| Scope | Subscriptions | Bulk read |
|---|---|---|
| Per market | `onBookChange(marketId, ...)`, `onTrade(marketId, ...)` | `books()`, `tapes()` |
| Marketplace-wide | `onSessionChange`, `onHoldingChange`, `onGap`, `onRecovery`, `onStreamDropped` | — |

So a caller watching a whole marketplace loops:

```java
for (var m : desk.markets()) desk.onBookChange(m.id(), handler);
```

Note this is **not** a book-versus-tape asymmetry. Books and tapes are treated
identically: both have a per-market subscription and an all-markets bulk read,
in all three languages, with no overload anywhere. Whatever is decided applies
to both or neither.

**The case for an overload** is that the loop is boilerplate every consumer
writes, and the handler then has no idea which market fired — so the signature
is not the obvious one. `Consumer<Book>` would have to become
`BiConsumer<Long, Book>`, or `Book` would have to carry its market id, and the
second is a change to a published type rather than an addition beside it. That
is three languages times two events, plus a decision about the payload.

**The case against** is that the loop is exactly equivalent and one line. Which
brings up the thing actually worth noticing:

> **A desk's market set is fixed for its lifetime.** `markets()` is documented
> as "captured when the desk was opened" — `List.copyOf` in the constructor,
> with `BookIndex` and `TapeIndex` built from that list and never refreshed. A
> market added to the marketplace after the desk opened has no book, no tape,
> and cannot be subscribed to.

An all-markets subscription would therefore **not** fix the case it looks like
it fixes. Built on the same fixed index, it would miss a new market exactly as
the loop does. So the two questions are separable, and the second is the
interesting one:

1. *Convenience.* Should the per-market subscriptions have an all-markets form?
   Low value, real cost, and the loop is equivalent.
2. *Lifetime.* Should a desk notice a market added while it is open, or is
   "re-open the desk" the answer? That is a behaviour question, not a signature
   one, and nobody has hit it — every study creates its markets before opening a
   desk. Worth settling before anything is built on the assumption either way.

Taking (1) without (2) would ship an API whose name promises what it does not
do, which is worse than the loop.

### 4. One place for diagnostics, via `System.Logger` and a JUL handler

*New in 0.4. Raised on 2026-09-23 while removing a duplicated reporter in
fm-robots. Mostly CONSUMER-SIDE work: the SDK's half shipped in 0.3.1 and
this item asks nothing further of it. Recorded here because it is the
reason the SDK's posture matters, and because a reader of item 2 will
want it.*

The SDK reports transport trouble two ways, and they are not the same
thing:

| | Carries | Reaches |
|---|---|---|
| the listen queue | `StreamDropped`, `StreamReconnected`, `FrameUnreadable` | anyone who drains the queue |
| `Desk.onRecovery` | `DeskRecovery` — re-seeded, or **stale** | only a Desk subscriber |
| `Desk.onStreamDropped` | `StreamDropped` — being restored, or **lost for good** | only a Desk subscriber |

`DeskRecovery` is built inside `DefaultDesk._reseedAfterReconnect` and
dispatched to its own handlers; it never reaches a queue. That matters,
because the failure case is the one nobody else can report:
`success=false` means the socket came back and the re-seed did not, so the
book is stale and every price read from it is wrong. `StreamReconnected`
alone says the opposite.

**So a consumer that wants the whole picture needs both, and fm-robots
ended up with two implementations of the second** -- `StreamHealth` for
the robots and a hand-rolled handler in the Venture study -- because they
live in modules that cannot reach each other. They have already diverged
once: a fix making a successful recovery visible on the terminal had to be
applied to each.

**The JDK already solves this shape**, and the SDK is on the right side of
it since 0.3.1. `System.Logger` with a `LoggerFinder` is a specialised
`ServiceLoader`: a component logs, a host decides where that goes, neither
knows the other. Turn the consumer-side reporters around the same way --

```
today:   reporter ──► RunLog        (so it must live where RunLog is reachable)
with it: reporter ──► System.Logger ──► whatever the host installed
```

-- and the reachability problem that forced the duplicate disappears, because
a reporter that logs depends on nothing but the JDK. One implementation can
then live in a module depending only on fm-sdk.

The host side is one `java.util.logging.Handler` installed at startup,
piping into the run's own log file. Without a `LoggerFinder` on the path
`System.Logger` delegates to JUL, so a handler captures everything --
**including the SDK's own narration, which is today the one source that
cannot reach a run log**. A study's file would then carry its period lines
and the SDK's reconnect narration, interleaved and timestamped, which is
exactly what was missing on 2026-09-22.

**The trap, for whoever takes this.** JUL's default console handler must be
REPLACED, not added to, or every line prints twice -- once from the new
handler and once from JUL's own. That failure passes every test and
surprises an operator, which is the worst combination.

Not scheduled — partly done: the SDK half shipped in 0.3.1; the consumer-side
reporters are unchanged as of 2026-10-19. It moves every reporter's output path at once, and the
value is tidiness plus one genuine gain (the SDK's narration reaching the
run log) rather than a capability nobody has.

---

## Rejected for 0.4: an `Endpoint` value type

*Carried from DESIGN-0.3, where it was rejected for 0.3 after being live for
0.2. The argument has not changed and neither has the answer.*

`Endpoints` is a holder of statics over `String` guarding a distinction the type
system does not carry: its own doc says provider selection *"has to happen
against the resolved endpoint, not the argument as typed"*. Nothing stops a
caller passing the raw argument where the resolved one is meant. A value type
would hold that as a type rather than a convention.

The case for taking it in 0.2 was sequencing: that release rewrote every import
anyway, so the two call sites outside this repo — fm-robots' `fm-tokens redeem`
and fm-server's `LoopbackProvider` — were being touched regardless and the
marginal cost was near zero. 0.2 shipped without it, so that argument is gone.
It is now new API, priced at full cost, guarding a convention that has not
actually been violated.

Revisit if a third consumer appears, or if the convention is broken in practice.
Neither has happened since this was written for 0.3.

---

## Not revisited

**Study views staying Java-only.** Asked and answered in 0.3: the two readers
are the study CLI and fm-server, both JVM, and a copy on PyPI or npm would be a
third copy to keep level with no reader for it. See
[UPGRADING.md](UPGRADING.md#03-from-02x). Revisit only if a study is written in
Python or TypeScript.
