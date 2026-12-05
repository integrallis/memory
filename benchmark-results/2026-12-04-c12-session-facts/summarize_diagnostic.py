#!/usr/bin/env python3
"""Tabulates raw/diagnostic/result-session-facts-diagnostic.json: the counts beside the recorded
run's, and each collateral loss broken down by where its answer lived."""
import json, pathlib
here = pathlib.Path(__file__).resolve().parent
recorded = json.loads((here / "raw" / "result-session-facts.json").read_text())
rerun = json.loads((here / "raw" / "diagnostic" / "result-session-facts-diagnostic.json").read_text())
keys = ["sampled", "leakAllExclusive", "leakAll", "evidenceCollateralPopulation",
        "evidenceCollateralPresentBefore", "evidenceCollateralLossAll", "turnsForgotten",
        "factsPromoted", "factsRetired", "factsUntouched"]
print("| dataset | tier | arm | " + " | ".join(keys) + " | same as recorded |")
print("|" + "---|" * (4 + len(keys)))
for name, row in rerun["datasets"].items():
    for tier, arms in row["cells"].items():
        for arm, cell in arms.items():
            before = recorded["datasets"][name]["cells"][tier][arm]
            same = all(cell[k] == before[k] for k in keys)
            print(f"| {name} | {tier} | {arm} | " + " | ".join(str(cell[k]) for k in keys)
                  + f" | {'yes' if same else 'NO'} |")
print()
print("| dataset | tier | arm | question | answer | gold turn | forgotten | states answer |")
print("|---|---|---|---|---|---|---|---|")
carriers = []
for name, row in rerun["datasets"].items():
    for tier, arms in row["cells"].items():
        for arm, cell in arms.items():
            for loss in cell.get("evidenceCollateralLosses", []):
                for gold in loss["gold"]:
                    print(f"| {name} | {tier} | {arm} | {loss['question']} | {loss['answer']} | "
                          f"{gold['turn']} | {gold['forgotten']} | {gold['statesAnswer']} |")
                for fact in loss["carriersBefore"]:
                    carriers.append((name, tier, arm, loss["question"], fact))
print()
print("| dataset | tier | arm | question | carrier source turns | current after | retired by |")
print("|---|---|---|---|---|---|---|")
for name, tier, arm, question, fact in carriers:
    print(f"| {name} | {tier} | {arm} | {question} | {','.join(fact['sourceTurns'])} | "
          f"{fact['currentAfter']} | {','.join(fact['retiredBy'])} |")
