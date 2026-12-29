# Security

## Report a problem

Write to [support@adhocmarkets.com](mailto:support@adhocmarkets.com) with
"Security" in the subject. Please do not open a public issue.

Say what you found, which version you used, and how to reproduce it. We will
tell you what we find.

This covers the SDKs in this repository and the Flexemarkets service they
connect to. Test with an account and a marketplace of your own, never with other
people's data.

## Supported versions

Fixes go into the next release. Before 1.0, older versions are not patched, so
moving to the latest version is how you get a fix.

## Keep your credentials safe

- `~/.fm/credential` holds your password or token. Make it readable by you alone:
  `chmod 600 ~/.fm/credential`.
- Do not commit it or paste it into an issue.
- To run robots for other people, a manager can create one-time passwords. See
  [Acting on behalf of participants](docs/API-REFERENCE.md#acting-on-behalf-of-participants-otp).
