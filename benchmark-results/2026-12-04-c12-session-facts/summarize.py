#!/usr/bin/env python3
"""Tabulates raw/result-session-facts.json and applies the protocol's decision rule."""
import json, pathlib, sys
here = pathlib.Path(__file__).resolve().parent
result = json.loads((here / "raw" / "result-session-facts.json").read_text())
keys = ["sampled", "leakAllExclusive", "leakAll", "evidenceCollateralPopulation",
        "evidenceCollateralPresentBefore", "evidenceCollateralLossAll", "turnsForgotten",
        "factsPromoted", "factsRetired", "factsUntouched"]
print("| dataset | tier | arm | " + " | ".join(keys) + " |")
print("|" + "---|" * (3 + len(keys)))
verdict = True
for name, row in result["datasets"].items():
    for tier, arms in row["cells"].items():
        for arm, cell in arms.items():
            print(f"| {name} | {tier} | {arm} | " + " | ".join(str(cell[k]) for k in keys) + " |")
            if arm == "session-facts:retire-exclusive":
                verdict &= cell["leakAllExclusive"] == 0 and cell["evidenceCollateralLossAll"] == 0
            if arm == "session-facts:off":
                verdict &= cell["leakAllExclusive"] > 0
print()
print("decision rule:", "PASS" if verdict else "FAIL")
