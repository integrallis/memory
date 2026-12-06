#!/usr/bin/env python3
"""Tables, the reproduction gate and the decision rule for C14 (#282) from raw/result.json.

Nothing is typed by hand; the gate reads 2026-11-08-derived-leak-stage0/raw/result-stage0.json."""
import json, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
data = json.loads((here / "raw" / "result.json").read_text())
stage0 = json.loads((here.parent / "2026-11-08-derived-leak-stage0" / "raw" /
                     "result-stage0.json").read_text())
FROZEN = {"longmemeval-s": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
          "locomo10": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4"}
for name, row in data["datasets"].items():
    if row["sha256"] != FROZEN[name]:
        sys.exit(f"refusing: {name} sha256 {row['sha256']} differs from the protocol's")
ORDERS = ["arrival", "event-time", "session"]
POLICIES = ["off", "b-rederive"]


def arm(policy, order):
    return policy if order == "arrival" else f"{policy}@{order}"


print(f"seed {data['seed']}, sample {data['sample']}, k {data['k']}; summariser "
      f"{data['summariser']}; embedder {data['embedder']}")
print()
print("Ordering (after the build, before the forget; identical under both policies):")
print()
print("| dataset | tier | order | sections | span median (days) | span p90 (days) | "
      "sections spanning > 0 days | sections crossing a session | global inversions |")
print("|" + "---|" * 9)
for name, row in data["datasets"].items():
    for tier, cells in row["cells"].items():
        for order in ORDERS:
            c = cells[arm("off", order)]
            share = c["globalInversions"] / c["globalLeafPairs"] if c["globalLeafPairs"] else 0
            print(f"| {name} | {tier} | {order} | {c['sections']} | {c['sectionSpanMedianDays']} "
                  f"| {c['sectionSpanP90Days']} | {c['sectionsSpanningDays']} "
                  f"| {c['sectionsCrossingSession']} | {c['globalInversions']} of "
                  f"{c['globalLeafPairs']} ({share:.4f}) |")
print()
print("Forget-safety (stage 0's metrics, after the forget):")
print()
print("| dataset | tier | arm | sampled | leak k=all | exclusive | leak k=10 | collateral k=all "
      "| collateral k=10 | build calls | arm calls |")
print("|" + "---|" * 11)
for name, row in data["datasets"].items():
    for tier, cells in row["cells"].items():
        for policy in POLICIES:
            for order in ORDERS:
                a = arm(policy, order)
                c = cells[a]
                print(f"| {name} | {tier} | {a} | {c['sampled']} | {c['leakAll']} "
                      f"| {c['leakAllExclusive']} | {c['leakTopK']} "
                      f"| {c['collateralLossAll']} of {c['collateralPopulation']} "
                      f"| {c['collateralLossTopK']} of {c['collateralTop10Before']} "
                      f"| {c['buildSummariserCalls']} | {c['armSummariserCalls']} |")
print()

GATE = ["sampled", "leakAll", "leakAllExclusive", "leakAllShared", "leakTopK",
        "leakTopKExclusive", "collateralPopulation", "collateralLossAll", "collateralLossTopK",
        "buildSummariserCalls", "armSummariserCalls"]
diffs = []
for name, row in data["datasets"].items():
    for tier, cells in row["cells"].items():
        for policy in POLICIES:
            old = stage0["datasets"][name]["cells"][tier][policy]
            for key in GATE:
                if old[key] != cells[policy][key]:
                    diffs.append(f"{name}/{tier}/{policy}/{key}: stage 0 {old[key]}, "
                                 f"now {cells[policy][key]}")
if diffs:
    print("reproduction gate: DIFFERS from stage 0 (a finding about main since 2026-11-08):")
    for d in diffs:
        print(f"- {d}")
else:
    print("reproduction gate: arrival cells equal stage 0 in every gated column")
print()

lme = data["datasets"]["longmemeval-s"]["cells"]
reduced = []
for tier, cells in lme.items():
    base = cells["off"]["sectionSpanMedianDays"]
    for order in ("event-time", "session"):
        median = cells[arm("off", order)]["sectionSpanMedianDays"]
        print(f"longmemeval-s {tier}: median section span arrival {base}, {order} {median}")
        if median is not None and base is not None and median < base:
            reduced.append(f"{order} at {tier}")
if reduced:
    print("decision rule: a mechanism exists (" + ", ".join(reduced) + " reduce the median "
          "section span on LongMemEval-S); the judged leg is next and is blocked on spend")
else:
    print("decision rule: STOP. Neither event-time nor session order reduces the median section "
          "span on LongMemEval-S; the judged leg is not bought; null")
