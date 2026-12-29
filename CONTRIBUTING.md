# Contributing

Thank you for helping. Bug reports, fixes and documentation are all welcome.

## Report a bug

[Open an issue](https://github.com/flexemarkets/fm-sdk/issues/new/choose). Say
which SDK and version you use, what you did, what you expected and what happened.
If the server refused a request, include the `shortDigest` from the answer: it
finds the server's own record.

Leave out passwords, tokens and participants' names. The issue is public.

A security problem goes to [SECURITY.md](SECURITY.md), not to an issue.

## Suggest a change

Open an issue first for anything larger than a fix. The three SDKs are kept the
same, so a new method is three pieces of work and a decision about its name.

## Make a change

You need Python 3.11, Node.js 22, a JDK 21 or later, and Maven.

```bash
make install    # each SDK's dependencies
make build
make check      # the three SDKs agree, and match the server's API description
make test       # all three test suites
```

- **Change all three SDKs.** `make check` fails when they differ.
- **Add a test that fails without your change.** For something the server sends,
  add a [fixture](sdks/fixtures/README.md): all three SDKs run it.
- **Read [the order model](docs/ORDER-MODEL.md)** before changing code that reads
  orders.
- **Say what a user must do** in [the upgrade notes](docs/UPGRADING.md) if they
  must do anything.

[AGENTS.md](AGENTS.md) has the full rules of the repository.

By contributing you agree that your work is under the [MIT license](LICENSE).
