#!/usr/bin/env python3
"""Prints the #267 leak table from the committed result files, so no number is hand-typed.

Usage: python3 summarize.py [result-main.json result-fix.json ...]  (defaults to both, if present)
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
files = sys.argv[1:] or [
    os.path.join(HERE, name)
    for name in ("result-main.json", "result-fix.json")
    if os.path.exists(os.path.join(HERE, name))
]

print("| run | dataset | tier | policy | sampled | leak k=all | exclusive | shared | leak k=10 |"
      " residual raw | marked stale | retired SOURCE_RETIRED | open stale items |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
for path in files:
    run = os.path.basename(path)[len("result-"):-len(".json")]
    data = json.load(open(path))
    for dataset, row in data["datasets"].items():
        for tier, policies in row["cells"].items():
            for policy, c in policies.items():
                print(
                    f"| {run} | {dataset} | {tier} | {policy} | {c['sampled']} "
                    f"| {c['leakAll']} ({c['leakRateAll']}) | {c['leakAllExclusive']} "
                    f"| {c['leakAllShared']} | {c['leakTopK']} ({c['leakRateTopK']}) "
                    f"| {c['residualRaw']} | {c.get('markedStaleSource', 'n/a')} "
                    f"| {c.get('retiredBySourceRetired', 'n/a')} "
                    f"| {c.get('openStaleSourceReviewItems', 'n/a')} |"
                )
