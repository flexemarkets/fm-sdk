# Sending orders at rate

There are three ways to place a limit order. They differ in when the call
returns, and so in how many orders a robot can place in a second.

| Call | Returns | Rate |
|---|---|---|
| `submit_limit` | when the server has answered | one order per round trip |
| `send_limit` | at once, with a pending order | up to 64 orders waiting for an answer |
| `submit_limits` | when the server has answered them all | up to 64 orders per round trip |

`submit_limit` is the right call for most robots. Reach for the others when a
robot places several orders in a row, or when it is far from the server: a
robot 200 ms away can place five orders a second one at a time, whatever the
server can do.

Use one of them at a time and the server matches your orders in the order they
were sent. Sending them together does not make the server faster. It saves the
waiting between them.

The examples are in Python. Java and TypeScript have the same calls:
`submitLimit`, `sendLimit`, `submitLimits`, `sendCancel`.

## Send without waiting

`send_limit` sends the order over a WebSocket and returns a `PendingOrder`. Its
`result()` is the order the server made, or raises the refusal `submit_limit`
would have raised.

```python
pending = [fm.send_limit(marketplace_id, market_id, "BUY", 1, price)
           for price in (400, 395, 390)]

for p in pending:
    try:
        order = p.result(timeout=10)
    except InvalidArgumentError as refusal:
        print("refused:", refusal)
```

- **Java**: `PendingOrder` is a `CompletableFuture<Order>`.
- **TypeScript**: `await pending.result()`.
- **Python with asyncio**: `await asyncio.wrap_future(pending)`.

The socket opens with the first order sent this way and stays open until you
close the client. In Java the refusal is `InvalidArgumentException`.

**At most 64 orders wait for an answer at once.** The next `send_limit` then
waits until one is answered.

**`send_cancel` uses the same socket.** Give it the order's `original`, or the
pending order's `submission_id` before the order is answered. So a cancel and the limit sent after it
reach the book in that order. Mixing `send_limit` with `submit_limit` does not
keep that order: the two travel separately.

### When the connection drops

- An order sent and not yet answered is sent again when the socket is back. It
  carries the same submission id, so the server places it once.
- An order not yet sent waits up to 5 seconds for the socket. After that it is
  refused as not sent, so an old price does not reach the book late.
- An order still unanswered when you close the client raises
  `OrderOutcomeUnknownError`. It may or may not have been placed: read your
  active orders to find out.

## Over REST

Some networks do not let a client hold a WebSocket open. Connect with the REST
route, and `send_limit` and `send_cancel` go over REST instead:

```python
from fm import Flexemarkets, OrderRoute

fm = Flexemarkets.connect(None, None, "my-bot", order_route=OrderRoute.REST)
```

One request is in flight at a time. Orders sent while it is out go together in
the next one, up to 64 of them, so the order you sent them in is kept.

Choose the route when you connect. It holds for the client's whole life, because
orders on two routes can overtake each other.

This needs fm-server 4.19 or later.

## Place a list in one request

`submit_limits` posts a list you already have, and returns when every order is
answered:

```python
from fm import Limit

answers = fm.submit_limits(marketplace_id, [
    Limit(market_id, "BUY", 1, 400),
    Limit(market_id, "SELL", 1, 420),
])
for a in answers:
    print(a.result().id)
```

The orders are matched in the order given. Each has its own answer, and one
refusal does not stop the rest. A list longer than 64 goes as several requests,
one after the other. If the answer to a request is lost, the request is sent once
more, and the server places nothing twice.

This also needs fm-server 4.19 or later.

## How fast to go

Faster is not better in a market shared with others. An order that a robot
replaces before anyone could take it adds traffic and no liquidity. See
[Your first trading robot](FIRST-ROBOT.md) for a robot that acts every two
seconds and trades well.
