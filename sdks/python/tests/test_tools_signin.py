"""tools/_fm_signin.py: the load tools' token comes from fm's kept sign-in.

Against a stub fm (FM_CMD): the profile passed through, the token and its
server read back, a sign-in for another server refused before its token goes
anywhere, and a refusal that says why.
"""

import json
import os
import stat
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from _fm_signin import kept_signin, server_of  # noqa: E402


@pytest.fixture
def fm(tmp_path, monkeypatch):
    """A stub fm answering from signin.json, or refusing when it is absent; it records its arguments."""
    stub = tmp_path / "fm"
    stub.write_text(
        "#!/bin/sh\n"
        f'echo "$*" > "{tmp_path}/args"\n'
        f'if [ -f "{tmp_path}/signin.json" ]; then cat "{tmp_path}/signin.json"; exit 0; fi\n'
        'echo "Not signed in (~/.fm/login). Sign in: fm auth login" >&2\n'
        "exit 1\n")
    stub.chmod(stub.stat().st_mode | stat.S_IXUSR)
    monkeypatch.setenv("FM_CMD", str(stub))

    def signed_in(**fields):
        (tmp_path / "signin.json").write_text(json.dumps(
            {"token": "t0k", "server": "http://localhost:8080", "account": "dev", "email": "dev@dev",
             "role": "admin", "expires": None, **fields}))

    signed_in.args = lambda: (tmp_path / "args").read_text().strip()
    return signed_in


def test_the_kept_sign_ins_token_and_server(fm):
    fm()
    signin = kept_signin()
    assert signin["token"] == "t0k"
    assert signin["server"] == "http://localhost:8080"
    assert fm.args() == "auth token --json"


def test_a_profile_is_passed_through(fm):
    fm()
    kept_signin("utah")
    assert fm.args() == "--profile utah auth token --json"


def test_the_same_server_however_it_is_written(fm):
    fm()
    assert kept_signin(server="http://127.0.0.1:8080/api")["token"] == "t0k"
    assert server_of("http://127.0.0.1:8090/api/marketplaces/7") == "http://localhost:8090"


def test_a_sign_in_for_another_server_is_refused(fm):
    fm(server="https://api.example.test")
    with pytest.raises(SystemExit, match="is for https://api.example.test, not http://localhost:8080"):
        kept_signin(server="http://localhost:8080")


def test_signed_out_says_why(fm):
    with pytest.raises(SystemExit, match="no token from fm \\(profile dev\\): Not signed in"):
        kept_signin("dev")


def test_an_answer_without_a_token_is_refused(fm, tmp_path):
    (tmp_path / "signin.json").write_text('{"server": "http://localhost:8080"}')
    with pytest.raises(SystemExit, match="answered something else"):
        kept_signin()


def test_no_fm_to_run(monkeypatch, tmp_path):
    monkeypatch.setenv("FM_CMD", str(tmp_path / "missing"))
    with pytest.raises(SystemExit, match="could not run fm"):
        kept_signin()
