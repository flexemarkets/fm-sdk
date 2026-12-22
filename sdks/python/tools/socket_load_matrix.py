"""The socket load run (W3, fm-sdk#14) as one command: every row of the table, on this machine.

On 2026-12-09 W3 ran on a laptop, by hand: several ``socket_orders.py load``
processes at once (one Python process saturates at about 300 orders a second),
their numbers put together afterwards. SUBMIT-RATE.md says to rerun it on the
benchmark host before quoting a number as production's. This runs that matrix:
for each row, ``--procs`` processes of ``--sockets`` sockets each, every socket
keeping ``--window`` orders in flight, for ``--seconds``; each process makes a
marketplace of its own, so orders never cross.

For each row it reports orders a second (the processes' sum), p50, p99 and max
over every order (exact: each process writes its orders' ms with --samples),
what went wrong (out of order, unanswered, sockets the server closed) and the
server's cores (its process's CPU time over the row, read from /proc: the
server must run on this machine).

  socket_load_matrix.py --url http://localhost:8080 --out ~/socket-load \\
      -- --account dev --manager credential --trader credential

Everything after ``--`` goes to each socket_orders.py process as it is. Writes
``<out>/<host>-<stamp>.jsonl`` (a line per row) and ``.md`` (the table).
Local servers only, as socket_orders.py.
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import re
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

HERE = Path(__file__).resolve().parent
ROWS = [(4, 1), (4, 64), (8, 1), (8, 64)]  # (processes, window): the 2026-12-09 table


def pct(values: list[float], q: float) -> float | None:
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, int(q * len(s)))]


def server_pid(port: int) -> int:
    """The process listening on the port: its CPU is the server's cores."""
    out = subprocess.run(["ss", "-ltnpH", f"sport = :{port}"], capture_output=True, text=True).stdout
    m = re.search(r"pid=(\d+)", out)
    if not m:
        sys.exit(f"nothing of this user's listens on :{port}; the server must run on this machine, as you")
    return int(m.group(1))


def cpu_seconds(pid: int) -> float:
    fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")  # utime + stime


def server_version(url: str) -> str:
    try:
        with urllib.request.urlopen(url.rstrip("/") + "/api/version", timeout=5) as r:
            v = json.load(r)
        return f"{v.get('version')}+{str(v.get('commit', ''))[:9]}"
    except Exception as e:  # noqa: BLE001 -- a label, not a gate
        return f"unknown ({e.__class__.__name__})"


def run_row(procs: int, window: int, args, passthrough: list[str], pid: int, scratch: Path) -> dict:
    children = []
    for i in range(procs):
        samples = scratch / f"p{procs}-w{window}-{i}.json"
        cmd = [sys.executable, str(HERE / "socket_orders.py"), "load", "--url", args.url,
               "--sockets", str(args.sockets), "--window", str(window), "--seconds", str(args.seconds),
               "--samples", str(samples), *passthrough]
        children.append((subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True), samples))
    # Each process signs in and builds its marketplace before it loads: start
    # the clock on the server's CPU once they are under way, and stop it
    # before they close their marketplaces.
    time.sleep(args.warmup)
    cpu0, t0 = cpu_seconds(pid), time.monotonic()
    time.sleep(max(0.0, args.seconds - args.warmup - 1))
    cores = (cpu_seconds(pid) - cpu0) / (time.monotonic() - t0)
    results, all_ms, failed = [], [], []
    for p, samples in children:
        out, err = p.communicate()
        load = next((json.loads(line)["load"] for line in out.splitlines() if line.startswith('{"load"')), None)
        if p.returncode != 0 or load is None:
            failed.append((err or out).strip().splitlines()[-1:] or [f"exit {p.returncode}"])
            continue
        results.append(load)
        all_ms += json.loads(samples.read_text())
    if failed:
        sys.exit(f"{len(failed)} of {procs} processes failed: {failed}")
    return {
        "procs": procs, "sockets_each": args.sockets, "sockets": procs * args.sockets, "window": window,
        "seconds": args.seconds, "orders": len(all_ms),
        "orders_per_s": round(sum(r["orders_per_s"] for r in results), 1),
        "p50_ms": pct(all_ms, .5), "p99_ms": pct(all_ms, .99), "max_ms": max(all_ms) if all_ms else None,
        "out_of_order": sum(r["out_of_order"] for r in results),
        "unanswered": sum(r["unanswered"] for r in results),
        "sockets_closed_by_server": sum(r["sockets_closed_by_server"] for r in results),
        "server_cores": round(cores, 1),
        "client_cores": round(sum(r["client_cpu_cores"] for r in results), 1),
    }


def table(rows: list[dict]) -> str:
    def n(v, d=0):
        return "-" if v is None else f"{v:,.{d}f}"
    lines = ["| Clients | Sockets | Window | Orders/s | p50 ms | p99 ms | Max ms | Server cores | Client cores | Out of order | Unanswered | Closed |",
             "|---------|--------:|-------:|---------:|-------:|-------:|-------:|-------------:|-------------:|-------------:|-----------:|-------:|"]
    for r in rows:
        lines.append(f"| {r['procs']} processes x {r['sockets_each']} | {r['sockets']} | {r['window']} | {n(r['orders_per_s'])} | "
                     f"{n(r['p50_ms'])} | {n(r['p99_ms'])} | {n(r['max_ms'])} | {r['server_cores']} | {r['client_cores']} | "
                     f"{r['out_of_order']} | {r['unanswered']} | {r['sockets_closed_by_server']} |")
    return "\n".join(lines)


def main() -> None:
    argv = sys.argv[1:]
    passthrough = argv[argv.index("--") + 1:] if "--" in argv else []
    argv = argv[:argv.index("--")] if "--" in argv else argv
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", default="http://localhost:8080")
    p.add_argument("--out", default=".", help="directory for the .jsonl and .md")
    p.add_argument("--seconds", type=float, default=60, help="each row's length (default 60)")
    p.add_argument("--sockets", type=int, default=5, help="sockets per process (default 5)")
    p.add_argument("--warmup", type=float, default=5, help="seconds before the server's CPU is read (default 5)")
    p.add_argument("--rows", help="procs:window,... instead of 4:1,4:64,8:1,8:64")
    p.add_argument("--pause", type=float, default=10, help="seconds between rows (default 10)")
    args = p.parse_args(argv)
    host = urlparse(args.url).hostname
    if host not in {"localhost", "127.0.0.1", "::1"}:
        sys.exit(f"socket_load_matrix.py drives a server on this machine only, not {host}")
    if args.seconds <= args.warmup + 1:
        sys.exit("--seconds must be longer than --warmup + 1")
    rows = [tuple(int(x) for x in r.split(":")) for r in args.rows.split(",")] if args.rows else ROWS
    pid = server_pid(urlparse(args.url).port or 80)

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    machine = {"host": socket.gethostname(), "cores": os.cpu_count(), "cpu": platform.processor() or platform.machine(),
               "server": server_version(args.url), "at": stamp}
    try:
        model = next(line.split(":", 1)[1].strip() for line in open("/proc/cpuinfo") if line.startswith("model name"))
        machine["cpu"] = model
    except (OSError, StopIteration):
        pass
    out = Path(os.path.expanduser(args.out))
    out.mkdir(parents=True, exist_ok=True)
    base = out / f"{machine['host']}-{stamp}"
    print(json.dumps(machine), flush=True)

    done = []
    with tempfile.TemporaryDirectory() as scratch, open(f"{base}.jsonl", "w") as jl:
        jl.write(json.dumps({"machine": machine}) + "\n")
        for i, (procs, window) in enumerate(rows):
            if i:
                time.sleep(args.pause)
            row = run_row(procs, window, args, passthrough, pid, Path(scratch))
            done.append(row)
            jl.write(json.dumps(row) + "\n"); jl.flush()
            print(json.dumps(row), flush=True)
    md = (f"`socket_load_matrix.py` on {machine['host']} ({machine['cores']} cores, {machine['cpu']}), "
          f"fm-server {machine['server']}, {stamp}; each row {args.seconds:g} s.\n\n{table(done)}\n")
    Path(f"{base}.md").write_text(md)
    print(f"\n{md}\nwrote {base}.jsonl and {base}.md")


if __name__ == "__main__":
    main()
