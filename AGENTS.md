# Working in this repository

Three SDKs — Java, Python, TypeScript — for one API. They are **hand-written,
not generated**, so every type, method and behaviour is declared three times and
nothing in the language keeps the copies honest. Most of the bugs this repo has
had were one SDK drifting from the other two, or all three agreeing on something
the server never promised.

## The one rule

**Anything you add to one SDK, add to all three.** A field, a method, an
exception, a default. If a difference is deliberate, record it in the matching
exemption map in `scripts/check-parity.py` with the reason — never leave it
unexplained, and never add an exemption to make the check quiet.

## Before you say you are done

```bash
make check          # parity, then each SDK's own checks
make test           # all three test suites
```

**GitHub Actions runs only part of these.** `ci.yml` runs each SDK's tests
(Java's through `mvn package`) but not `scripts/check-parity.py`, the fixture
audit, or the quickstart check. A green board means the three SDKs work on
their own, not that they agree. Run both locally or your change is unverified.

Each test run also fails if line coverage of the SDK's critical code drops
below a floor: `critical-coverage` in `sdks/java/fm-sdk/pom.xml`,
`fail_under` in `sdks/python/pyproject.toml`, `--test-coverage-lines` in
`sdks/typescript/package.json`. A floor is the coverage when it was last set;
raise it when tests land, never lower it to get a change through. Node reads
`--test-coverage-lines` as a whole number -- 93.9 is enforced as 93 -- so the
TypeScript floor is written as one.

Java additionally holds **zero javadoc warnings**. Check on a clean build; a
dirty build and `mvn -q` both report a false zero.

## What check-parity.py compares

| | |
|---|---|
| wire types | the same fields, with the same names, in all three |
| client surface | the same methods on `Flexemarkets` and its roles, with the same required arguments |
| read-side surface | the same members on `Desk`, `Book`, `Tape` and their containers |
| documentation | a ratchet: a method documented in one SDK and not the others |
| failure types | the same exceptions catchable in each |
| static surface | the same functions and constants on `Decimals`, the one place an amount becomes decimal text and back |

It cannot tell you the three are *right* — only that they say the same thing.
Being wrong together is this repo's most expensive failure mode and no
cross-SDK comparison can see it. That is what the fixtures are for.

## Fixtures: add once, all three run it

- `sdks/fixtures/*.json` — **wire** fixtures. A payload the server sends and the
  values every SDK must read out of it.
- `sdks/fixtures/behaviour/*.json` — **behaviour** fixtures. A sequence of
  updates and what `Book` or `Tape` must hold afterwards.
- `sdks/fixtures/decimals/*.json` — **decimal** fixtures. An integer amount, a
  number of decimal places, and the text `Decimals` must format it as or refuse.

Adding a fixture requires no code change in any SDK. Prefer one over three
hand-written tests: a fixture cannot be right in one language and wrong in
another without saying so.

Write `why` as what breaks when the fixture is absent. A fixture whose absence
breaks nothing is one nobody will maintain.

## Fixtures are held to fm-server's spec

`sdks/contract/openapi.json` is fm-server's OpenAPI spec of the V1 API,
generated from the routes and mapper it serves with (fm-server's
`OpenApiContractTest`); `sdks/contract/SOURCE` names the commit it came from.
`scripts/check-spec.py`, run by `make check`, holds every case in
`routes/routes.json` (path, query, JSON body, answer) and every wire fixture
(by the route it was captured from, else its `type`) to it. A fixture the spec
refuses stands for an answer the server does not give, and all three SDKs were
being tested against it.

- `make sync-spec FM_SERVER=../fm-server` takes the spec committed in that
  checkout. Sync from the fm-server a release targets, before the release.
- A difference kept on purpose goes in `EXEMPTIONS` in `check-spec.py`, with
  the reason. The SDKs stay hand-written: the spec checks them, it does not
  generate them.

## Understand the order model before touching order code

Read **[docs/ORDER-MODEL.md](docs/ORDER-MODEL.md)** first, and the canonical
[Order Data Format](https://github.com/adhocmarkets/fm-ui/blob/main/src/assets/docs/ORDERS-CSV.md)
it points at. The API does not send trades, it sends orders that refer to other
orders by id, and the reconstruction rules are not guessable. In particular:

- `consumer` holds three states in one field — `null`, `0`, and a real id. A
  null check answers the wrong question.
- A cancellation is two rows and a partial fill is three or more. Act on each
  set once; acting twice is silent and leaves a plausible, wrong book.
- Which side of a match was resting is `OrderUtils.isResting`, not "the lower
  id". They agree until an order is split, which is where it matters.

## Publishing

A tag matching `v*.*.*` pushed to the repository publishes to **PyPI, npm and
Maven Central** — `.github/workflows/release.yml`. There is no staging step and
no undo. Do not create or push a tag as part of ordinary work.

Each minor release adds a section at the top of `docs/UPGRADING.md`, headed
`## x.y: from x.(y-1).x`. `fm-release --sdk publish` refuses a minor without one.

`make check-vulnerabilities` asks OSV about every package the three SDKs ship
with, at the versions built and tested here, and `fm-release --sdk publish`
refuses a release tree it fails for. 0.22.0 shipped Jackson 3.1.5 six weeks
after seven CVEs against it were published: nothing here was looking.

## Two habits this codebase expects

- **No compatibility shims.** 0.1.0 removed accreted API on purpose;
  re-adding it under another name puts it back. See `docs/UPGRADING.md`, 0.1.
- **No test that cannot fail.** If you fix something, the test you add should
  fail against the code you just changed. Several bugs here survived for years
  under tests that passed either way — a cancel that removed twice, under a test
  using a single one-unit order where removing twice and once look identical.
