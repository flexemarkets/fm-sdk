# The order model, from the SDK side

Flexemarkets does not send you trades. It sends you **orders**, and expresses
everything that happens to them — a fill, a partial fill, a cancellation — as
orders referring to other orders by id.

This page has the short version of the model, a worked example of a book being
crossed, split and cancelled, the one question the data does not answer for
itself, and the calls that save you from reconstructing anything by hand.

## The short version

Every order row carries four ids. An export calls them ID, OID, SID and CID:

| field | is |
|---|---|
| `id` | this row (ID) |
| `original` | the originally submitted order this row descends from (OID) |
| `supplier` | the order that supplied this row's units (SID) |
| `consumer` | what happened to it (CID) |

For a freshly submitted order all three of `id`, `original` and `supplier` are
the same number — which is the whole of `OrderUtils.isSubmit`. They diverge when
an order is split more than once: `original` keeps pointing at the root, while
`supplier` points at the fragment this one was cut from.

`consumer` is **three states in one field**, and this is the most misread thing
in the API:

| `consumer` | means | SDK |
|---|---|---|
| `null` | nothing consumed it — it is resting on the book | `isAvailable` |
| `0` | this row is a split marker | `isSplit` |
| `> 0` | consumed by the order with that id | `isConsumed` |

A null check reads a split marker as resting. `isConsumed` and `isSplit` are
mutually exclusive; `isAvailable` excludes both.

A trade is a **pair** of consumed LIMIT rows naming each other through
`consumer`. A cancellation looks structurally similar — also a pair, also
cross-referenced — and is told apart by **type**: in a match both rows are
`LIMIT`, in a cancellation the types differ.

Two details that are easy to miss:

- A split marker carries the **original** size, not the traded size. The
  fragments say what became of those units.
- Matching has **no self-cross prevention**, so a trader's own orders can cross
  each other. fm-server strips such pairs from its read paths, so they do not
  reach you as trades — but the SDKs do not filter them, so if you obtain orders
  by some other route, a trader appearing on both sides of a "trade" is this and
  not a bug.

## The rules for each id

**`original`**

- On an order that has not been split, it is the order's own `id`.
- On every fragment, it is the `id` of the order as submitted.
- On a `CANCEL`, it is the order being cancelled.

**`supplier`**

- On an order that has not been split, it is the order's own `id`.
- On a fragment, it is the row the units were cut from. That includes the
  remainder left after a trade.
- On a `CANCEL`, it is the cancel's own `id`.

**`consumer`**

- `null` while the row is available for trading.
- `0` once the row has been split.
- The other row's `id` once it has been traded or cancelled.
- The cancel's own `id` on a `CANCEL` that found nothing left to cancel.

## A worked example

Six orders rest. Nothing has traded, so every `consumer` is null, shown as `-`.

```
 ID  OID  SID  CID    TYPE  SIDE UNITS PRICE
----------------------------------------------
  1    1    1    -   LIMIT  SELL   100  3000
  2    2    2    -   LIMIT  SELL   100  2500
  3    3    3    -   LIMIT  SELL   200  3000
  4    4    4    -   LIMIT  BUY    100  1500
  5    5    5    -   LIMIT  BUY    200  2000
  6    6    6    -   LIMIT  BUY    200  1500
```

Order 7 arrives: buy 250 at 3500. Three sell orders are at 3500 or lower. It
takes the best price first, then the earlier of the two at 3000.

```
 ID  OID  SID  CID    TYPE  SIDE UNITS PRICE
----------------------------------------------
  1    1    1    9   LIMIT  SELL   100  3000
  2    2    2    8   LIMIT  SELL   100  2500
  3    3    3    0   LIMIT  SELL   200  3000
  4    4    4    -   LIMIT  BUY    100  1500
  5    5    5    -   LIMIT  BUY    200  2000
  6    6    6    -   LIMIT  BUY    200  1500
  7    7    7    0   LIMIT  BUY    250  3500
  8    7    7    2   LIMIT  BUY    100  2500
  9    7    7    1   LIMIT  BUY    100  3000
 10    7    7   11   LIMIT  BUY     50  3000
 11    3    3   10   LIMIT  SELL    50  3000
 12    3    3    -   LIMIT  SELL   150  3000
```

- **100 from order 2, at 2500.** Order 7 is split into row 8. Rows 2 and 8 name
  each other. Row 7's `consumer` becomes 0, because it was split.
- **100 from order 1, at 3000.** Row 9, in the same way.
- **50 from order 3, at 3000.** Order 3 has 200, so it is split too: row 11 is
  the 50 that trades with row 10, and row 12 is the 150 left on the book.

Each trade is at the resting order's price. Order 7 paid 700,000 for 250 units,
not the 875,000 it offered.

Now two more buys of 50 at 3000 arrive, then a cancel of order 3, then a cancel
of order 1. These are the rows that are new or changed:

```
 ID  OID  SID  CID    TYPE  SIDE UNITS PRICE
----------------------------------------------
 12    3    3    0   LIMIT  SELL   150  3000
 13   13   13   14   LIMIT  BUY     50  3000
 14    3   12   13   LIMIT  SELL    50  3000
 15    3   12    0   LIMIT  SELL   100  3000
 16   16   16   17   LIMIT  BUY     50  3000
 17    3   15   16   LIMIT  SELL    50  3000
 18    3   15   19   LIMIT  SELL    50  3000
 19    3   19   18  CANCEL  SELL    50  3000
 20    1   20   20  CANCEL  SELL    50  3000
```

- Row 14 descends from order 3 (`original`) and was cut from row 12
  (`supplier`).
- Cancel 19 names order 3. The 50 units still resting are row 18, so 18 and 19
  name each other.
- Cancel 20 names order 1, which has nothing left. It names itself.

The book is the rows whose `consumer` is null: 4, 5 and 6. The trades are the
pairs of `LIMIT` rows that name each other: 1 and 9, 2 and 8, 10 and 11, 13 and
14, 16 and 17.

## The question the data does not answer: who was the aggressor

Both sides of a match are limit orders. Nothing on either row says which one was
already resting and which came in and crossed it — and that is usually the
question being asked, because it is the one that names a buyer and a seller.

The rule, which the SDKs implement:

> An order that is a **consumed LIMIT** whose **consumer is also a LIMIT** is one
> side of a match. `OrderUtils.isResting(orders, order)` says which side. The
> *consumer of the resting order* is the aggressor.

`isResting` needs the whole batch rather than the single order, because resting
is a property of an order's relationships: a consumed order may have left a
remainder that is itself resting, and only the other rows say so.

For an ordinary full match the rule reduces to "the lower id was resting", since
ids increase with time. **Do not use that as your rule.** It agrees with
`isResting` on the simple case and disagrees exactly where an order was split —
the case you are least able to check by eye, and the one where being wrong names
a real trader, at a real price, in a sentence with nothing visibly wrong with it.

There is a second trap in the same place. When an incoming order is larger than
what it takes, the remainder **rests** — so an aggressor's leftover can become
its own best quote, better than anything it had resting beforehand. Code that
reconstructs "the book as it stood before this trade" answers plausibly and
wrongly here.

## Reach for these before reconstructing anything

| you want | use |
|---|---|
| the last trade, and who took it | `Desk.tape(marketId)` → `Tape.last()` → `Trade.aggressor` |
| both sides of every recent trade | `Tape.mostRecentTrades()` → `Trade.resting` / `Trade.aggressor` |
| the aggregated book | `Desk.book(marketId)` |
| which side of a pair was resting | `OrderUtils.isResting(orders, order)` |
| the three `consumer` states | `isAvailable` / `isSplit` / `isConsumed` |
| an order by id within a batch | `OrderUtils.findOrder(orders, id)` |

`Trade` keeps both sides and records which side each number came from: `price`
and `units` from the resting order, `at` from the aggressor — because the trade
happened when the incoming order arrived, not when the quote it took was posted.

## Things that will catch you out

- **`consumer == 0` is not "no consumer".**
- **A cancellation is two rows; a partial fill is three or more.** Act on each
  set once. Acting twice is silent: the book stays plausible and is wrong by a
  few units.
- **An aggressor's remainder can be its own best quote.**
- **Prices are integers at the market's `priceDecimals`.** At the default of 2,
  `950` is 9.50.
- **Timestamps are bare and mean UTC.** They serialise with no zone, so
  `new Date(value)` is off by your local offset and correct only on a UTC
  machine.
- **The trade snapshot's order is not fixed.** `/v1/orders/recent-trades`
  answered newest-first up to and including fm-server 4.3.1 and oldest-first
  after it. `Tape` sorts by time either way; if you read the snapshot list
  directly, sort it yourself.
- **`trades(marketplaceId, symbol)`** returns rows in
  ascending order id — neither chronological nor most-recent-first.

## Where the rules live

| | |
|---|---|
| the three `consumer` states, `isResting`, `findOrder` | `OrderUtils` (Java), `order_utils` (Python), `order-utils` (TypeScript) |
| the pairing rule, in prose and in code | `Trade` / `Tape` in each SDK |
| worked examples as executable fixtures | `sdks/fixtures/behaviour/` |

Each fixture is one document that all three SDKs run.
