#!/usr/bin/env python3
"""Tables and the decision rule for C16 (#283) from raw/result.json; nothing is typed by hand.

Also runs the protocol's reproduction gate against 2026-11-08-derived-leak-stage0's
raw/result-stage0.json for the server and fine cells."""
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
TIERS = ["fine", "section4", "server", "section16"]
ARMS = ["off", "retire-exclusive", "b-rederive"]
if list(data["tiers"]) != TIERS:
    sys.exit(f"refusing: tiers {list(data['tiers'])} are not the protocol's {TIERS}")


def pct(n, d):
    return "n/a (0 of 0)" if not d else f"{n / d * 100:.2f} %"


print(f"seed {data['seed']}, sample {data['sample']}, k {data['k']}; summariser "
      f"{data['summariser']}; embedder {data['embedder']}; removal {data['removal']}")
print()
print("| dataset | tier (section/arc) | arm | sampled | leak k=all | exclusive | leak k=10 | "
      "collateral k=all | collateral k=10 | build calls | calls per 1,000 sources | "
      "arm calls per forgotten question | sections / arcs / globals | mean section input words |")
print("|" + "---|" * 14)
for name, row in data["datasets"].items():
    for tier in TIERS:
        sizes = data["tiers"][tier]
        for arm in ARMS:
            c = row["cells"][tier][arm]
            lv = c["currentSummariesByLevel"]
            mean_words = c["sectionInputWords"] / lv["section"] if lv["section"] else 0
            print(f"| {name} | {tier} ({sizes['section']}/{sizes['arc']}) | {arm} | {c['sampled']} "
                  f"| {c['leakAll']} | {c['leakAllExclusive']} | {c['leakTopK']} "
                  f"| {c['collateralLossAll']} of {c['collateralPopulation']} "
                  f"({pct(c['collateralLossAll'], c['collateralPopulation'])}) "
                  f"| {c['collateralLossTopK']} of {c['collateralTop10Before']} "
                  f"| {c['buildSummariserCalls']} "
                  f"| {c['buildSummariserCalls'] / c['sourcesStored'] * 1000:.1f} "
                  f"| {c['armSummariserCalls'] / c['sampled']:.2f} "
                  f"| {lv['section']} / {lv['arc']} / {lv['global']} | {mean_words:.1f} |")
print()

# Reproduction gate (protocol): server and fine against stage 0, same seed.
GATE = ["sampled", "leakAll", "leakAllExclusive", "leakAllShared", "leakTopK",
        "leakTopKExclusive", "collateralPopulation", "collateralLossAll", "collateralLossTopK",
        "buildSummariserCalls", "armSummariserCalls"]
diffs = []
for name, row in data["datasets"].items():
    for tier in ("server", "fine"):
        for arm in ARMS:
            old = stage0["datasets"][name]["cells"][tier][arm]
            new = row["cells"][tier][arm]
            for key in GATE:
                if old[key] != new[key]:
                    diffs.append(f"{name}/{tier}/{arm}/{key}: stage 0 {old[key]}, now {new[key]}")
if diffs:
    print("reproduction gate: DIFFERS from stage 0 (reported as a finding about main since "
          "2026-11-08; the sweep is read against its own server cell):")
    for d in diffs:
        print(f"- {d}")
else:
    print("reproduction gate: server and fine equal stage 0 in every gated column")
print()

# Decision rule.
advance = []
for tier in ("fine", "section4", "section16"):
    ok = True
    for name, row in data["datasets"].items():
        s, b = row["cells"][tier], row["cells"]["server"]
        re, rb = s["retire-exclusive"], b["retire-exclusive"]
        if re["leakAll"] > rb["leakAll"] or re["leakTopK"] > rb["leakTopK"]:
            ok = False
        if name == "locomo10":
            for arm in ("retire-exclusive", "b-rederive"):
                pop = s[arm]["collateralPopulation"]
                if pop and (s[arm]["collateralLossAll"] / pop
                            > b[arm]["collateralLossAll"] / b[arm]["collateralPopulation"] + 0.01):
                    ok = False
    print(f"{tier}: " + ("advances to the survival leg" if ok else "does not advance"))
    if ok:
        advance.append(tier)
flat = True
for name, row in data["datasets"].items():
    columns = [("off", "leakAll"), ("off", "leakTopK"), ("retire-exclusive", "leakAll"),
               ("retire-exclusive", "leakTopK")]
    if name == "locomo10":
        columns += [(arm, "collateralLossAll") for arm in ARMS]
    for arm, key in columns:
        values = [row["cells"][t][arm][key] for t in TIERS]
        if max(values) - min(values) > 1:
            flat = False
            print(f"not flat: {name} {arm} {key} ranges {min(values)}..{max(values)} over {TIERS}")
print("kill (flat): " + ("FIRES: no effect in range for forget-safety; 8/6 stays, no survival "
                         "or judged run is bought for this half, whatever advanced above"
                         if flat else "does not fire"))
