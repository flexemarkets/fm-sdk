#!/usr/bin/env python3
"""Hold this repository's text to what a public repository should say.

It looks for what a reader outside cannot use: an issue of a private
repository, a link into one, a path on someone's own machine.

  scripts/check-hygiene.py                     every tracked text file
  scripts/check-hygiene.py --stdin             the text on standard input
  scripts/check-hygiene.py --messages RANGE    the commit messages of a range

A maintainer can also keep a list of names that must not appear, one regular
expression a line, outside this repository. Pass it with --names, or set it once
with `git config hygiene.names FILE`.

Prints file:line for each hit. Exit: 0 clean, 1 hits, 2 a names file is missing.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

PATTERNS = [
    (re.compile(r"\bfm-(?!sdk\b)[a-z][\w-]*#\d+"), "an issue of another repository"),
    (re.compile(r"(?<![\w&/#-])#[1-9]\d{2,}\b"), "an issue number this repository does not have"),
    (re.compile(r"\badhocmarkets/fm-|github\.com[:/]adhocmarkets\b", re.I), "a private repository"),
    (re.compile(r"\bfm-(?!sdk\b)[a-z][\w-]*@[0-9a-f]{7,}"), "a commit of another repository"),
    (re.compile(r"/home/\w+/|/Users/\w+/|~/src/"), "a path on someone's own machine"),
]

# Generated from the server, or about this check itself.
SKIP = {"sdks/contract/openapi.json", "sdks/typescript/package-lock.json", "scripts/check-hygiene.py"}
# Who wrote it, and what they wrote it at, belongs in a citation.
NO_NAMES = {"CITATION.cff", ".mailmap", "LICENSE"}


def names_file(given: str | None) -> Path | None:
    if given is None:
        asked = subprocess.run(["git", "config", "--get", "hygiene.names"],
                               cwd=ROOT, capture_output=True, text=True)
        given = asked.stdout.strip() or None
    return Path(os.path.expanduser(given)) if given else None


def read_names(path: Path | None) -> list[re.Pattern[str]]:
    if path is None:
        return []
    if not path.is_file():
        print(f"hygiene: the names list {path} is missing, so names were NOT checked", file=sys.stderr)
        raise SystemExit(2)
    lines = (line.strip() for line in path.read_text().splitlines())
    return [re.compile(line, re.I) for line in lines if line and not line.startswith("#")]


def hits(where: str, text: str, names: list[re.Pattern[str]]) -> list[str]:
    found = []
    for number, line in enumerate(text.splitlines(), 1):
        for pattern, what in PATTERNS:
            if match := pattern.search(line):
                found.append(f"{where}:{number}: {what}: {match.group(0)}")
        for pattern in names:
            if match := pattern.search(line):
                found.append(f"{where}:{number}: a name from the private list: {match.group(0)}")
    return found


def tracked(names: list[re.Pattern[str]]) -> list[str]:
    listed = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, capture_output=True, text=True, check=True)
    found = []
    for name in filter(None, listed.stdout.split("\0")):
        path = ROOT / name
        if name in SKIP or not path.is_file():
            continue
        try:
            text = path.read_text()
        except UnicodeDecodeError:
            continue
        found += hits(name, text, [] if name in NO_NAMES else names)
    return found


def messages(range_: str, names: list[re.Pattern[str]]) -> list[str]:
    log = subprocess.run(["git", "log", "--format=%h%x00%B%x01", *range_.split()],
                         cwd=ROOT, capture_output=True, text=True, check=True)
    found = []
    for entry in filter(str.strip, log.stdout.split("\x01")):
        commit, _, message = entry.strip().partition("\0")
        found += hits(f"commit {commit}", message, names)
    return found


def main() -> int:
    parser = argparse.ArgumentParser(description="Hold public text to what a public repository should say.")
    parser.add_argument("--names", help="a file of names that must not appear, one regular expression a line")
    parser.add_argument("--stdin", action="store_true", help="check the text on standard input")
    parser.add_argument("--messages", metavar="RANGE", help="check the commit messages of a range")
    args = parser.parse_args()

    names = read_names(names_file(args.names))
    if args.stdin:
        found = hits("stdin", sys.stdin.read(), names)
    elif args.messages:
        found = messages(args.messages, names)
    else:
        found = tracked(names)

    if found:
        print("\n".join(found), file=sys.stderr)
        print(f"\nhygiene: {len(found)} to reword. State the constraint, not where it was met; "
              "see AGENTS.md.", file=sys.stderr)
        return 1
    print(f"hygiene ok, {len(names)} private names checked" if names
          else "hygiene ok (patterns only: no names list is set)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
