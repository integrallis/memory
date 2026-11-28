#!/usr/bin/env python3
"""Aggregates the Amendment 1 sampled run's per-case results into the table the README quotes.

Usage: python3 aggregate_sample.py raw/vps-ccx33-sample-2026-11-25
Reads result-<arm>-<case>.json (the sweep's own output) and timing.txt; prints Markdown.
"""
import collections, glob, json, os, sys

raw = sys.argv[1]
cells = collections.OrderedDict()
groups = collections.defaultdict(lambda: collections.defaultdict(lambda: [0, 0]))
seconds = collections.defaultdict(list)
for path in sorted(glob.glob(os.path.join(raw, "result-*.json"))):
    if os.path.basename(path).startswith("result-sample"):
        continue
    for c in json.load(open(path)).get("cells", []):
        t = cells.setdefault(c["arm"], [0, 0, 0, 0])
        t[0] += c["cases"]; t[1] += c["measurable"]; t[2] += c["survived"]; t[3] += c["summarizerCalls"]
        seconds[c["arm"]].append(c["seconds"])
        for g, v in c.get("byGroup", {}).items():
            groups[c["arm"]][g][0] += v["answers"]; groups[c["arm"]][g][1] += v["survived"]
timeouts = collections.Counter()
attempts = collections.Counter()
for line in open(os.path.join(raw, "timing.txt")):
    parts = line.split()
    if len(parts) >= 4 and parts[2] not in ("sample", "all"):
        attempts[parts[1]] += 1
        if "rc=124" in line:
            timeouts[parts[1]] += 1
print("| arm | cases attempted | cells completed | measurable answers | survived | timeouts | median seconds per case |")
print("|---|---:|---:|---:|---:|---:|---:|")
for arm in ["extractive", "fanin:8", "fanin:32"]:
    t = cells.get(arm, [0, 0, 0, 0])
    s = sorted(seconds.get(arm, []))
    median = f"{s[len(s) // 2]:.0f}" if s else "-"
    print(f"| {arm} | {attempts[arm]} | {t[0]} | {t[1]} | {t[2]} | {timeouts[arm]} | {median} |")
print()
print("| question type | extractive | fanin:8 |")
print("|---|---:|---:|")
for g in sorted(set(groups["extractive"]) | set(groups["fanin:8"])):
    e = groups["extractive"][g]; f = groups["fanin:8"][g]
    print(f"| {g} | {e[1]}/{e[0]} | {f[1]}/{f[0]} |")
