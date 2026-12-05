#!/usr/bin/env python3
"""Re-scores the recorded C12 run under the owner's amendment of 2026-12-05 (README, "Amendment").

The amended rule leaves out a collateral loss whose live gold turns do not contain the answer.
Which losses those are is read from the diagnostic re-run's per-loss breakdown
(raw/diagnostic/result-session-facts-diagnostic.json). That re-run used the same sample and arms;
this script refuses to score unless every count it shares with the recorded run
(raw/result-session-facts.json) is equal, so the breakdown describes the recorded run's losses.
No new run is made and no number is typed by hand."""
import json, pathlib, sys
here = pathlib.Path(__file__).resolve().parent
recorded = json.loads((here / "raw" / "result-session-facts.json").read_text())
rerun = json.loads((here / "raw" / "diagnostic" / "result-session-facts-diagnostic.json").read_text())
shared = ["sampled", "leakAllExclusive", "leakAll", "evidenceCollateralPopulation",
          "evidenceCollateralPresentBefore", "evidenceCollateralLossAll", "turnsForgotten",
          "turnsNotFound", "factsPromoted", "factsRetired", "factsFlagged", "factsUntouched"]

def excluded(loss):
    """The amendment: no live (not forgotten) gold turn contains the answer."""
    return not any(g["statesAnswer"] for g in loss["gold"] if not g["forgotten"])

print("| dataset | tier | arm | leakAllExclusive | evidenceCollateralLossAll (frozen rule) "
      "| losses excluded by the amendment | evidenceCollateralLossAll (amended) | collateral population |")
print("|---|---|---|---|---|---|---|---|")
frozen, amended = True, True
no_data = []
measured = []
for name, row in recorded["datasets"].items():
    for tier, arms in row["cells"].items():
        for arm, cell in arms.items():
            again = rerun["datasets"][name]["cells"][tier][arm]
            differ = [k for k in shared if cell[k] != again[k]]
            if differ:
                sys.exit(f"refusing: the re-run differs from the recorded run in {name}/{tier}/{arm}: {differ}")
            losses = again["evidenceCollateralLosses"]
            if len(losses) != cell["evidenceCollateralLossAll"]:
                sys.exit(f"refusing: {name}/{tier}/{arm} breaks down {len(losses)} losses of "
                         f"{cell['evidenceCollateralLossAll']}")
            out = sum(1 for loss in losses if excluded(loss))
            kept = cell["evidenceCollateralLossAll"] - out
            print(f"| {name} | {tier} | {arm} | {cell['leakAllExclusive']} | "
                  f"{cell['evidenceCollateralLossAll']} | {out} | {kept} | "
                  f"{cell['evidenceCollateralPopulation']} |")
            if arm == "session-facts:retire-exclusive":
                frozen &= cell["leakAllExclusive"] == 0 and cell["evidenceCollateralLossAll"] == 0
                amended &= cell["leakAllExclusive"] == 0
                if cell["evidenceCollateralPopulation"] == 0:
                    no_data.append(f"{name}/{tier}")
                else:
                    measured.append(f"{name}/{tier}")
                    amended &= kept == 0
            if arm == "session-facts:off":
                frozen &= cell["leakAllExclusive"] > 0
                amended &= cell["leakAllExclusive"] > 0
print()
print("frozen rule:", "PASS" if frozen else "FAIL")
print("amended rule (2026-12-05):", "PASS" if amended else "FAIL",
      "(collateral loss measured only on:", ", ".join(measured) + ")")
print("collateral population 0 (no data, not zero):", ", ".join(no_data) if no_data else "none")
