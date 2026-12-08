#!/usr/bin/env python3
"""#339 write latency: derives every reported number from raw/ (README.md, frozen decision rule).

Usage: summarize.py [raw-dir]   prints the markdown that results.md holds.
       summarize.py --check     exits non-zero unless results.md equals what raw/ derives.
"""

import json
import pathlib
import re
import sys

HERE = pathlib.Path(__file__).resolve().parent
PLAN = {1000: 5, 10000: 3}  # forks per arm, README
WINDOW = {1000: (100, 1000), 10000: (100, 3000)}  # warm-up, measured remembers, README
ARMS = ("main", "logoff")


def percentile(sorted_values, p):
    """Linear interpolation between order statistics (numpy's default method)."""
    k = (len(sorted_values) - 1) * p / 100.0
    lo = int(k)
    hi = min(lo + 1, len(sorted_values) - 1)
    return sorted_values[lo] + (sorted_values[hi] - sorted_values[lo]) * (k - lo)


def median(values):
    return percentile(sorted(values), 50)


def load(raw):
    runs = {}
    for path in sorted(raw.glob("n*-*-r*.json")):
        m = re.fullmatch(r"n(\d+)-(main|logoff)-r(\d+)\.json", path.name)
        if not m:
            continue
        n, arm, rnd = int(m.group(1)), m.group(2), int(m.group(3))
        (doc,) = json.loads(path.read_text())
        pm = doc["primaryMetric"]
        assert doc["mode"] == "ss" and pm["scoreUnit"] == "us/op", path
        assert doc["measurementBatchSize"] == 1 and doc["forks"] == 1, path
        assert int(doc["params"]["records"]) == n, path
        wi, i = WINDOW[n]
        assert doc["warmupIterations"] == wi and doc["measurementIterations"] == i, path
        (samples,) = pm["rawData"]
        assert len(samples) == i, path
        side = [json.loads(line) for line in path.with_suffix(".sidecar.jsonl").read_text().splitlines() if line]
        assert len(side) == 1, path
        runs[(n, arm, rnd)] = {"samples": samples, "sidecar": side[0]}
    return runs


def arm_check(arm, side):
    """The arm is observable from the run (README, Validity)."""
    gens = side["generation_end"] - side["generation_start"]
    if arm == "logoff":
        return gens == side["remembers"] and side["write_log_bytes"] == -1
    return gens * 10 < side["remembers"] and side["write_log_bytes"] >= 0


def fmt(x):
    return f"{x:,.0f}"


def main(raw):
    out = []
    runs = load(raw)
    machine = (raw / "machine.txt").read_text()
    cpu = re.search(r"Model name:\s*(.+)", machine)
    kernel = machine.split("== uname\n", 1)[1].splitlines()[0] if "== uname\n" in machine else "?"
    java = re.search(r'version "([^"]+)"', machine)
    out.append(f"- machine: {cpu.group(1).strip() if cpu else '?'}; `{kernel}`; java {java.group(1) if java else '?'}")
    out.append(f"- build commit: {(raw / 'build.commit').read_text().strip()}")
    if (raw / "run.commit").exists():
        out.append(f"- run commit: {(raw / 'run.commit').read_text().strip()}")
    void = []
    out.append("")
    out.append("## Per fork (microseconds)")
    out.append("")
    out.append("| N | arm | round | median | p95 | mean | generations made in the trial (warm-up included) | remembers | log bytes at end | slowest measured sample (index) | arm check |")
    out.append("|---|---|---|---|---|---|---|---|---|---|---|")
    for key in sorted(runs):
        n, arm, rnd = key
        s = sorted(runs[key]["samples"])
        side = runs[key]["sidecar"]
        ok = arm_check(arm, side)
        if not ok:
            void.append(f"n{n}-{arm}-r{rnd}: arm check failed {side}")
        gens = side["generation_end"] - side["generation_start"]
        out.append(
            f"| {n:,} | {arm} | {rnd} | {fmt(percentile(s, 50))} | {fmt(percentile(s, 95))} | "
            f"{fmt(sum(s) / len(s))} | {gens} | {side['remembers']} | {side['write_log_bytes']} | "
            f"{fmt(max(runs[key]['samples']))} ({runs[key]['samples'].index(max(runs[key]['samples']))}) | "
            f"{'ok' if ok else 'FAIL'} |"
        )
    out.append("")
    out.append("## Pooled per cell, ratios and verdicts (frozen rule)")
    out.append("")
    out.append("| N | arm | forks | samples | p50 | p95 | mean | per-fork median min | max | generations per fork (warm-up included) |")
    out.append("|---|---|---|---|---|---|---|---|---|---|")
    verdicts = []
    for n in sorted(PLAN):
        cell = {}
        for arm in ARMS:
            keys = [k for k in runs if k[0] == n and k[1] == arm]
            if not keys:
                continue
            pooled = sorted(x for k in keys for x in runs[k]["samples"])
            medians = [median(runs[k]["samples"]) for k in keys]
            folds = [runs[k]["sidecar"]["generation_end"] - runs[k]["sidecar"]["generation_start"] for k in keys]
            cell[arm] = {
                "forks": len(keys),
                "p50": percentile(pooled, 50),
                "p95": percentile(pooled, 95),
                "mean": sum(pooled) / len(pooled),
                "mmin": min(medians),
                "mmax": max(medians),
            }
            c = cell[arm]
            out.append(
                f"| {n:,} | {arm} | {c['forks']} | {len(pooled):,} | {fmt(c['p50'])} | {fmt(c['p95'])} | "
                f"{fmt(c['mean'])} | {fmt(c['mmin'])} | {fmt(c['mmax'])} | {folds} |"
            )
        if any(arm not in cell or cell[arm]["forks"] < PLAN[n] for arm in ARMS):
            verdicts.append(f"- N={n:,}: forks short of the protocol; not decided.")
            continue
        m, o = cell["main"], cell["logoff"]
        ratios = {k: o[k] / m[k] for k in ("p50", "p95", "mean")}
        rtxt = ", ".join(f"{k} {v:.2f}x" for k, v in ratios.items())
        if all(m[k] < o[k] for k in ("p50", "p95", "mean")) and m["mmax"] < o["mmin"]:
            verdict = f"latency reduced, by logoff / main = {rtxt}"
        elif (m["p50"] > o["p50"] or m["mean"] > o["mean"]) and m["mmin"] > o["mmax"]:
            verdict = f"regression (kill criterion): logoff / main = {rtxt}"
        else:
            verdict = f"no difference resolvable with these forks (null): logoff / main = {rtxt}"
        verdicts.append(f"- N={n:,}: {verdict}")
    out.append("")
    out.append("## Verdict")
    out.append("")
    if void:
        out.append("VOID:")
        out.extend(f"- {v}" for v in void)
    out.extend(verdicts)
    decided = [v for v in verdicts if "latency reduced" in v]
    out.append("")
    out.append(
        "#339 latency criterion: "
        + ("MET at both N." if not void and len(decided) == len(PLAN) else "NOT met (see above).")
    )
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        text = main(HERE / "raw")
        if (HERE / "results.md").read_text() != text:
            sys.exit("results.md differs from what raw/ derives")
        print("results.md matches raw/")
    else:
        sys.stdout.write(main(pathlib.Path(sys.argv[1]) if sys.argv[1:] else HERE / "raw"))
