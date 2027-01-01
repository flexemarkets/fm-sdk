# The study contract

A study is an experiment that a host can set up and run for a manager. The
study holds the experiment's own logic: the groups, the rotations, the private
values, the payoffs. The host holds the accounts, the marketplaces and the
sessions.

The contract between them is the package `fm.study` in `com.flexemarkets:fm-spi`.
This page describes contract **0.9**. The
[Javadoc](https://javadoc.io/doc/com.flexemarkets/fm-spi) is the full reference.

- [A small study](#a-small-study)
- [What happens in a run](#what-happens-in-a-run)
- [The plan](#the-plan)
- [Periods: carry](#periods-carry)
- [Paying people: settle](#paying-people-settle)
- [Robots](#robots)
- [Chance](#chance)
- [What the host's pages show](#what-the-hosts-pages-show)
- [Versions](#versions)

## A small study

Implement `StudyProvider`, give it a no-argument constructor, and name it in
`META-INF/services/fm.study.StudyProvider`. Five methods have no default:

```java
public final class MyStudy implements StudyProvider {
    @Override public String id()          { return "my-study"; }
    @Override public String name()        { return "My study"; }
    @Override public String description() { return "Buyers and sellers with private values."; }

    @Override public List<ParameterSpec> parameters() {
        return List.of(/* what the manager is asked, with defaults */);
    }

    @Override public StudyPlan setup(Map<String, String> parameters, List<Participant> participants) {
        var market = MarketSpec.of("A", "Asset A");
        var marketplace = new MarketplaceSpec("main", "My study", "", List.of(market), Map.of());
        var rotation = new Rotation(1, "Round 1", "main", holdingsCsv(participants), null);
        return new StudyPlan(List.of(marketplace), List.of(rotation), null);
    }
}
```

The host renders a form from `parameters()` and passes the answers as text. A
name that is missing from the answers means the default. Throw
`IllegalArgumentException` for an answer you refuse. Its message is what the
manager reads.

Call the same `setup` from your own command line, if you have one. Then the
experiment is the same however it is run.

## What happens in a run

| Step | The host calls | The study answers |
|---|---|---|
| The manager opens the form | `parameters`, `shape`, `fills`, `caveat` | what to ask and what a run makes |
| The manager creates the run | `marketplaces` | the marketplaces to create |
| | `robots` | the robots it needs |
| Participants are in | `setup` | the plan: every rotation, with its holdings |
| A session closes, another follows | `carry` | the next period's holdings |
| A rotation is settled | `atSettle` | the values the manager must confirm |
| | `settle` | what each participant is paid |

`marketplaces` must return the same marketplaces that `setup` puts in the plan,
by key, whoever takes part. The host creates them before anyone has joined.

`setup` has three forms. The host calls the longest, which also receives the
manager and the people it made for your robots. Each form falls back to the
shorter one, so override the shortest that gives you what you need.

## The plan

| Type | What it is |
|---|---|
| `StudyPlan` | the marketplaces, the rotations in running order, and a roster to hand out |
| `MarketplaceSpec` | one marketplace: a key of your own, its name, markets and configuration |
| `MarketSpec` | one market: symbol, price and unit limits, and how it trades |
| `Rotation` | one session: its marketplace's key, its holdings, and its private state |

Holdings and private state are CSV text, in the same formats a manager uploads.

A plan is checked when it is made. The marketplace keys must differ, rotations
are numbered from 1 in order, and each names a marketplace in the plan.

The roster is shown to people. Never put a private value in it.

### How a market trades

`MarketSpec.of(symbol, name)` is a continuous market. Change it with:

| Call | The market |
|---|---|
| `asPrivate()` | shows participants only their own orders |
| `asCall(seconds, carry)` | is a call auction: orders collect, and a call clears them at one price, on a schedule or when the manager clears |
| `asLmsr(depth, levels)` | trades with a house, at prices from a logarithmic market scoring rule |
| `asLmsr(depth, levels, group)` | the same, for one outcome of an event: the prices of a group sum to one |

Only a continuous market can be private. `asPrivate()` makes the market
continuous again if you called `asCall` or `asLmsr` before it.

## Periods: carry

Some experiments cannot plan every session at the start. In an asset market with
dividends, what a participant holds in period 2 depends on what they held when
period 1 closed. Such a study overrides `carry`.

The host calls it after each session that has another after it in the same
marketplace. It receives a `Close`: every participant's holding, and the
session's orders. It returns a `Carry`:

| Field | What it is |
|---|---|
| `holdings`, `state` | what the next session opens with, in place of the plan's |
| `carried` | text of your own, handed to the next `carry` and to `settle` |
| `next` | whether the run goes on |
| `event` | one line for the participants, such as the dividend paid, or null |
| `lines` | one line for each participant, by their id: what the period paid them |

`next` can end the run before the plan does:

- `PERIOD`: run the next session.
- `LAST`: run the next session, and settle after it.
- `SETTLE`: settle now.

`LAST` and `SETTLE` end the run in this marketplace. A study's other marketplaces
go on.

After `SETTLE`, `settle` receives the same `Close` that this `carry` has just read.
After any other last session, `settle` is the first to see its close. So a study
that pays something for each session, such as a dividend, must say in `carried`
what it has already counted. Otherwise it pays the last session twice.

The host may call `carry` again for the same close, if it could not keep the first
answer. Give the same answer each time: work it out from what you are handed, and
draw random numbers from [`Draws`](#chance).

An experiment with a random end plans the most sessions it could have, and ends
early.

## Paying people: settle

`settle` receives the rotation that ran, the same `Close`, and the last `carried`. It returns a
`Settlement`: a `Payoff` for each participant, and a table for the manager's
report.

A `Payoff` can carry `lines` that explain it to the participant who earned it. A
`Settlement` can carry `reveal`, lines about what was hidden during the run.

If a view shows participants something from their private state, such as a running
total, give the final values with `withState`. It takes the same CSV that a
rotation's `state` does. The host uses it when it settles the last rotation in a
marketplace. Without it, those panels are empty once everyone has been paid.

A study with nothing to settle leaves the default.

If the manager must enter or confirm a number first, such as a dividend rolled in
the room, name it in `atSettle`. The confirmed value arrives in `settle`'s
parameters under its key.

`Close` also has the session's orders. Read them when the payoff depends on who
traded with whom, or on orders that never traded.

## Robots

`robots` returns a `RobotSpec` for each robot the study needs. There are two
kinds:

- `OWN`: the study's own trader. The host gives it a person, launches it for each
  session, and hands you that person in `setup` so you can allot them. It is not
  paid.
- `OFFERED`: a robot that participants may run, with the parameters you fix.

At close, `close.isRobot(email)` says whether a holding is a robot's.

In a market made with `asLmsr`, the host's house is among the robots, under the
key `Close.HOUSE`.

## Chance

Draw random numbers from `Draws`, never from a generator of your own:

```java
RandomGenerator random = Draws.of(parameters, "dividend", rotation.index());
```

The host gives each run a seed. The same seed, purpose and rotation give the same
numbers. A settlement that the manager previews and then confirms therefore pays
what the preview showed.

From your own command line, put a seed in the parameters under `Draws.SEED`.
Without one, each call draws afresh.

### Drawing in front of the room

An instructor may want to make a draw in the room, from an urn. Override `draw` to
say what is in it, and ask `Draws.made` before you draw:

```java
@Override
public Optional<Draw> draw(Map<String, String> parameters, Rotation rotation, Close close, String carried) {
    int period = rotation.index();
    if (Draws.made(parameters, "dividend", period).isPresent()) {
        return Optional.empty();
    }
    return Optional.of(new Draw("dividend", "the dividend for period " + period,
            List.of(new Draw.Ball("0", "$0.00", 1), new Draw.Ball("25", "$0.25", 1)),
            Long.toString(dividend(parameters, period))));
}

private long dividend(Map<String, String> parameters, int period) {
    return Draws.made(parameters, "dividend", period).map(Long::parseLong)
            .orElseGet(() -> Draws.of(parameters, "dividend", period).nextBoolean() ? 25L : 0L);
}
```

The host asks for the draw before it calls `carry` or `settle`, and asks again until
you answer with none. If the instructor draws, the host shows the urn and passes
you their result. Otherwise it uses `drawn`, the value the seed gives. It keeps every
result, so a run can be repeated even when its draws were made by hand.

A study without `draw` draws from the seed, and its instructor is offered nothing.

## What the host's pages show

All of these have defaults.

| Method | What it says |
|---|---|
| `facts` | which settings the study owns, whether the number of periods is hidden, who may join late, whether the manager takes a position, whether results are ranked |
| `shape` | how many marketplaces, sessions and robots a run makes |
| `fills` | which section of the form each parameter belongs in |
| `caveat` | one line to read before creating a run |

`StudyFacts.builder()` derives most of the facts from your marketplaces and
robots.

## Versions

`StudyProvider.STUDY_SPI_VERSION` is the contract's version. A host refuses a
study whose major version differs from its own, or whose minor version is newer.
A study built for an older minor version runs unchanged, because every addition
has a default.

| Contract | fm-spi | What it added |
|---|---|---|
| 0.0 | 0.0.12 | `setup`, and `settle` in 0.0.13 |
| 0.1 | 0.0.15 | `carry`, for experiments of several periods |
| 0.2 | 0.0.16 | the session's orders at close, early endings, the manager in `setup` |
| 0.3 | 0.0.17 | robots |
| 0.4 | 0.0.18 | call auctions |
| 0.5 | 0.0.19 | `marketplaces`, so a run is created before its participants join |
| 0.6 | 0.0.20 | `facts`, payoff lines, `reveal`, events, `Draws`, `atSettle` |
| 0.7 | 0.0.21 | `shape`, `fills`, `caveat` |
| 0.8 | 0.0.21 | markets with a house |
| 0.9 | 0.0.22 | outcomes priced together |
| 0.10 | 0.0.23 | `draw`, for a draw made in the room; a carry's line for each participant |
| 0.11 | 0.0.24 | `Settlement.state`, what the panels show once everyone is paid |
