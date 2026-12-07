#!/usr/bin/env python3
"""Tabulates raw/ for #458 S1's resolution cost and applies the protocol's rule (README.md).

Usage: summarize.py [raw-dir]. Every number comes from the committed wrk outputs; the run is void if a fork is missing or any
measured run reports socket errors or non-2xx responses."""
import pathlib, re, statistics, sys

here = pathlib.Path(__file__).resolve().parent
# The run's raw directory: raw (the first run) by default, or the one named, e.g. a re-run's.
raw = here / (sys.argv[1] if len(sys.argv) > 1 else "raw")
SEQUENCE = ["aa1:token", "aa2:token", "f1:token", "f2:principals", "f3:token", "f4:principals",
            "f5:token", "f6:principals", "f7:token", "f8:principals"]
WORKLOADS = ["whoami", "records"]
UNITS = {"us": 1e-3, "ms": 1.0, "s": 1e3}


def millis(text):
    m = re.fullmatch(r"([\d.]+)(us|ms|s)", text)
    return float(m.group(1)) * UNITS[m.group(2)]


def parse(path):
    text = path.read_text()
    if "Socket errors" in text or "Non-2xx" in text:
        sys.exit(f"void: {path.name} reports socket errors or non-2xx responses")
    rps = float(re.search(r"Requests/sec:\s+([\d.]+)", text).group(1))
    pct = {p: millis(v) for p, v in re.findall(r"^\s+(50|99)%\s+(\S+)$", text, re.M)}
    total = int(re.search(r"(\d+) requests in", text).group(1))
    return {"rps": rps, "p50": pct["50"], "p99": pct["99"], "requests": total}


runs = {}
for step in SEQUENCE:
    fork, arm = step.split(":")
    for w in WORKLOADS:
        f = raw / f"{fork}-{arm}-{w}.txt"
        if not f.exists():
            sys.exit(f"void: {f.name} is missing")
        runs[(fork, arm, w)] = parse(f)

print("machine:", " | ".join(l.strip() for l in (raw / "machine.txt").read_text().splitlines()[:3]))
print("bootJar sha256:", (raw / "bootjar.sha256").read_text().strip())
print("commit:", (raw / "run.commit").read_text().strip())
print()
print("| workload | fork | arm | requests/s | p50 ms | p99 ms | requests |")
print("|---|---|---|---|---|---|---|")
for w in WORKLOADS:
    for step in SEQUENCE:
        fork, arm = step.split(":")
        r = runs[(fork, arm, w)]
        print(f"| {w} | {fork} | {arm} | {r['rps']:.1f} | {r['p50']:.3f} | {r['p99']:.3f} | {r['requests']} |")
print()
print("| workload | metric | token median | principals median | principals / token | A/A spread (token forks) | verdict |")
print("|---|---|---|---|---|---|---|")
for w in WORKLOADS:
    for metric in ["rps", "p50", "p99"]:
        tok = [runs[(s.split(':')[0], 'token', w)][metric] for s in SEQUENCE if s.endswith(":token")]
        pri = [runs[(s.split(':')[0], 'principals', w)][metric] for s in SEQUENCE if s.endswith(":principals")]
        mt, mp = statistics.median(tok), statistics.median(pri)
        spread = (max(tok) - min(tok)) / mt
        # A positive cost is a slower principals mode: fewer requests/s, or more latency.
        cost = (mt / mp - 1) * 100 if metric == "rps" else (mp / mt - 1) * 100
        if abs(mp - mt) <= spread * mt:
            verdict = "no cost resolvable at this noise"
        else:
            verdict = f"cost measured: {cost:+.1f} %"
        fmt = "{:.1f}" if metric == "rps" else "{:.3f}"
        print(f"| {w} | {metric} | {fmt.format(mt)} | {fmt.format(mp)} | {mp / mt:.3f} | {spread * 100:.1f} % | {verdict} |")
