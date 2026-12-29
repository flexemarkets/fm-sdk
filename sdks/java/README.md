# fm-sdk-java

Java SDK for the [Flexemarkets](https://flexemarkets.com) API.

> **Before 1.0, a minor version may change the API.** Pin an exact version,
> and read the [upgrade notes](https://github.com/flexemarkets/fm-sdk/blob/main/docs/UPGRADING.md)
> before moving to a new one.

## Requirements

- Java 21 or later. No preview features, so no flags.

## Install

Maven:

```xml
<dependency>
    <groupId>com.flexemarkets</groupId>
    <artifactId>fm-sdk</artifactId>
    <version>0.31.0</version><!-- fm-readme-version -->
</dependency>
```

Gradle:

```kotlin
implementation("com.flexemarkets:fm-sdk:0.31.0") // fm-readme-version
```

## Configuration

The SDK loads credentials and endpoint from these sources (highest priority first):

1. Arguments passed to `Flexemarkets.connect()`
2. Files `~/.fm/credential` and `~/.fm/endpoint` (`.properties` format)
3. Environment variable `FM_API_URL` (defaults to `https://api.flexemarkets.com`)

### Credential file

Create `~/.fm/credential`:

```properties
account=myaccount
email=user@example.com
password=secret
```

Or use a bearer token:

```properties
token=eyJhbGciOiJIUzI1NiJ9...
```

### Endpoint file

Create `~/.fm/endpoint`:

```properties
endpoint=https://api.flexemarkets.com/api/marketplaces/123
```

## SDK usage

```java
import fm.Flexemarkets;
import fm.model.Holding;
import fm.model.Market;
import fm.model.Order;
import fm.model.OrderSide;
import fm.model.Session;

import java.util.List;

// connect(null, null, ...) falls back to ~/.fm/credential and ~/.fm/endpoint
try (var fm = Flexemarkets.connect(null, null, "my-bot")) {

    // REST API
    long marketplaceId = fm.endpointMarketplaceId();
    List<Market> markets = fm.markets(marketplaceId);
    Session session = fm.session(marketplaceId);
    Holding holding = fm.holding(marketplaceId);

    // Submit orders
    Order order = fm.submitLimit(marketplaceId, markets.get(0).id(), OrderSide.BUY, 1, 950);
    fm.submitCancel(marketplaceId, markets.get(0).id(), order.id());

    // Live market data. A desk keeps the books and tapes for you: it seeds
    // them over REST, applies deltas, and re-seeds after a sequence gap.
    try (var desk = fm.desk(marketplaceId)) {
        long marketId = markets.get(0).id();

        desk.onBookChange(marketId, book -> System.out.println(book.bestPrice(OrderSide.BUY)));
        desk.onSessionChange(s -> System.out.println(s.state()));
        desk.onHoldingChange(h -> System.out.println(h.cash()));

        var one = desk.book(marketId);            // one market
        for (var book : desk.books()) {           // every market in the marketplace
            System.out.println(book.symbol() + " " + book.bestPrice(OrderSide.BUY));
        }
    }
}
```

## Running an experiment

Trading in a marketplace is one thing; running one is another. These need
manager (or admin) credentials — the server answers 401/403 otherwise.

```java
import fm.Flexemarkets;
import fm.model.Holding;
import fm.model.Person;
import java.nio.file.Path;
import java.util.List;

try (var fm = Flexemarkets.connect(null, null, "my-study")) {
    long marketplaceId = fm.endpointMarketplaceId();

    // Who is in the account, so positions can be assigned to real people.
    List<Person> users = fm.users();

    // Stage the opening positions — either built here…
    fm.allocate(marketplaceId, List.of(/* Holding per participant */));
    // …or loaded from a holdings CSV.
    fm.uploadHoldings(marketplaceId, Path.of("holdings.csv"));

    // An allocation LANDS when a CLOSED session is opened. Pausing and
    // re-opening does not consume it, so close first if one is running.
    fm.closeSession(marketplaceId);
    fm.openSession(marketplaceId);

    // ... the run happens ...

    fm.closeSession(marketplaceId);

    // Collect: the server's own CSV, verbatim.
    String csv = fm.downloadHoldings(marketplaceId);
}
```

`allotments(marketplaceId, allocationId)` reads back the opening positions of a
particular allocation.

During a run, a study can put content on participants' screens — the
marketplace's panel, or one trader's — with `pushWidgets`, take it down with
`removeWidget`, and read back everything standing with `allWidgets`:

```java
fm.pushWidgets(marketplaceId, List.of(
        new WidgetPush(new WidgetTarget("USER", 8123L), "role", "Your role", "strong", null,
                Map.of("kind", "text", "lines", List.of("You are a SELLER")))));
boolean removed = fm.removeWidget(marketplaceId, "role", 8123L);
```

See the widgets section of [API-REFERENCE.md](https://github.com/flexemarkets/fm-sdk/blob/main/docs/API-REFERENCE.md) for
the content kinds and rate limits.

These methods are `default` on `Flexemarkets` and throw
`UnsupportedOperationException`, so an implementation that only trades — a test
fake, a read-only provider — stays valid without stubbing them.

## Example: ticker

The SDK includes a ticker example — a live terminal display of order book best
bid/ask, spread, and recent trade prices.

From a checkout of the repository:

```bash
make build-java
make ticker-java ARGS="-C ~/.fm/credential -E 123"
```

Options:

| Flag | Description |
|------|-------------|
| `-C`, `--credential` | Credential file path or bearer token |
| `-E`, `--endpoint` | Marketplace id, endpoint file path, or URL |

Output:

```
fm-ticker                                              OPEN

  Symbol     Bid     Ask  Spread   Last trades
  ------  ------  ------  ------   -----------
    AAPL    9.50   10.50    1.00   9.50  10.00
     IBM    4.00    5.00    1.00   4.50
```

The display refreshes on each order book update. Press `Ctrl-C` to stop.

## More

- [Your first trading robot](https://github.com/flexemarkets/fm-sdk/blob/main/docs/FIRST-ROBOT.md)
- [The order model](https://github.com/flexemarkets/fm-sdk/blob/main/docs/ORDER-MODEL.md): how fills and cancellations reach you
- [Sending orders at rate](https://github.com/flexemarkets/fm-sdk/blob/main/docs/SUBMIT-RATE.md)
- [API reference](https://github.com/flexemarkets/fm-sdk/blob/main/docs/API-REFERENCE.md)

For help, [open an issue](https://github.com/flexemarkets/fm-sdk/issues) or write
to [support@flexemarkets.com](mailto:support@flexemarkets.com).
