"""fm's kept sign-in, for the load tools: a token without a password.

``fm auth token --json`` (fm-robots 0.74.0 or later) prints the kept
sign-in's access token, renewed first when it has under five minutes left,
with its server, account, email, role and expiry. The tools take it in place
of a credential file, so none of them reads ``~/.fm/credential``'s password::

    signin = kept_signin(args.profile, server=args.url)
    fm = Flexemarkets(token=signin["token"], endpoint=signin["server"] + "/api")

A profile signs in once: ``fm --profile dev auth login --server
http://localhost:8080``. ``FM_CMD`` names the fm command when it is not
``java [@~/.fm/fm-java-opts] -jar ~/.fm/fm-manager.jar`` (the shell's ``fm``
alias is not a program a tool can run).

The token is good for at least five minutes and for 24 hours when fresh: a
tool that runs longer than the token has left asks again.
"""

from __future__ import annotations

import json
import os
import shlex
import subprocess
import sys
from urllib.parse import urlparse


def fm_command() -> list[str]:
    named = os.environ.get("FM_CMD")
    if named:
        return shlex.split(named)
    home = os.path.expanduser("~/.fm")
    opts = os.path.join(home, "fm-java-opts")
    return ["java"] + ([f"@{opts}"] if os.path.isfile(opts) else []) + ["-jar", os.path.join(home, "fm-manager.jar")]


def server_of(url: str) -> str:
    """``http://host:port`` of a URL or endpoint, 127.0.0.1 written as localhost."""
    u = urlparse(url)
    host = "localhost" if u.hostname == "127.0.0.1" else u.hostname
    return f"{u.scheme}://{host}" + (f":{u.port}" if u.port else "")


def kept_signin(profile: str | None = None, server: str | None = None) -> dict:
    """The sign-in as ``fm [--profile P] auth token --json`` gives it, or exits saying why not.

    *server*, when given, is the server the tool is about to talk to: a
    sign-in for another one is refused, rather than its token sent there.
    """
    args = fm_command() + (["--profile", profile] if profile else []) + ["auth", "token", "--json"]
    try:
        done = subprocess.run(args, capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as e:
        sys.exit(f"could not run fm ({' '.join(args[:3])} ...): {e}")
    if done.returncode != 0:
        sys.exit(f"no token from fm{f' (profile {profile})' if profile else ''}: {done.stderr.strip()}")
    try:
        signin = json.loads(done.stdout)
        signin["token"], signin["server"]  # noqa: B018 -- both are needed
    except (ValueError, KeyError, TypeError):
        sys.exit(f"fm auth token --json answered something else: {done.stdout[:200]!r}")
    if server is not None and server_of(signin["server"]) != server_of(server):
        sys.exit(f"the sign-in{f' of profile {profile}' if profile else ''} is for {signin['server']}, "
                 f"not {server_of(server)}: sign in to it (fm --profile <name> auth login --server "
                 f"{server_of(server)}) and pass --profile <name>")
    return signin
