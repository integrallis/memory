#!/usr/bin/env python3
"""Tabulates raw/result-session-facts-mab.json and applies README.md's decision rule.

The amended collateral loss (C12's amendment of 2026-12-05) leaves out a loss when none of the
question's live gold turns contains the answer; which losses those are is read from the same run's
per-loss breakdown. Void conditions and the pass rule are README.md's. No number is typed by hand."""
import json, pathlib, sys
here = pathlib.Path(__file__).resolve().parent
result = json.loads((here / "raw" / "result-session-facts-mab.json").read_text())
ON, OFF, MAB = "session-facts:retire-exclusive", "session-facts:off", "mab-ar-lme"


def excluded(loss):
    """The amendment: no live (not forgotten) gold turn contains the answer."""
    return not any(g["statesAnswer"] for g in loss["gold"] if not g["forgotten"])


print("datasets selected:", ", ".join(result["datasetsSelected"]))
print()
print("| dataset | file sha256 | questions | eligible | sampled |")
print("|---|---|---|---|---|")
for name, row in result["datasets"].items():
    print(f"| {name} | {row['sha256'][:16]} | {row['questions']} | {row['eligible']} | {row['sampled']} |")
print()
keys = ["sampled", "leakAllExclusive", "leakAll", "evidenceCollateralPopulation",
        "evidenceCollateralPresentBefore", "evidenceCollateralLossAll"]
tail = ["turnsForgotten", "turnsNotFound", "factsPromoted", "factsRetired", "factsUntouched"]
print("| dataset | tier | arm | " + " | ".join(keys) + " | excluded by the amendment "
      "| collateral loss (amended) | " + " | ".join(tail) + " |")
print("|" + "---|" * (3 + len(keys) + 2 + len(tail)))
passed, void, failed, frozen = True, [], [], True
losses_rows = []
for name, row in result["datasets"].items():
    for tier, arms in row["cells"].items():
        for arm, cell in arms.items():
            losses = cell["evidenceCollateralLosses"]
            if len(losses) != cell["evidenceCollateralLossAll"]:
                sys.exit(f"refusing: {name}/{tier}/{arm} breaks down {len(losses)} losses of "
                         f"{cell['evidenceCollateralLossAll']}")
            out = sum(1 for loss in losses if excluded(loss))
            kept = cell["evidenceCollateralLossAll"] - out
            print(f"| {name} | {tier} | {arm} | " + " | ".join(str(cell[k]) for k in keys)
                  + f" | {out} | {kept} | " + " | ".join(str(cell[k]) for k in tail) + " |")
            where = f"{name}/{tier}/{arm}"
            if cell["turnsNotFound"] > 0:
                void.append(f"{where}: turnsNotFound {cell['turnsNotFound']}")
            if arm == ON:
                frozen &= cell["leakAllExclusive"] == 0 and cell["evidenceCollateralLossAll"] == 0
                if cell["leakAllExclusive"] != 0:
                    failed.append(f"{where}: leakAllExclusive {cell['leakAllExclusive']}")
                if kept != 0:
                    failed.append(f"{where}: amended collateral loss {kept}")
                if name == MAB and cell["evidenceCollateralPresentBefore"] == 0:
                    void.append(f"{where}: no collateral question carried before the forget")
                for loss in losses:
                    losses_rows.append((name, tier, arm, loss))
            if arm == OFF:
                frozen &= cell["leakAllExclusive"] > 0
                if cell["leakAllExclusive"] == 0:
                    void.append(f"{where}: the control leaks nothing")
if MAB not in result["datasets"]:
    void.append(f"{MAB} did not run")
print()
if losses_rows:
    print("| dataset | tier | arm | question | answer | gold turn | forgotten | states answer | excluded |")
    print("|---|---|---|---|---|---|---|---|---|")
    for name, tier, arm, loss in losses_rows:
        for g in loss["gold"]:
            print(f"| {name} | {tier} | {arm} | {loss['question']} | {loss['answer']} | {g['turn']} "
                  f"| {g['forgotten']} | {g['statesAnswer']} | {excluded(loss)} |")
    print()
print("frozen rule (reference):", "PASS" if frozen else "FAIL")
if void:
    print("decision rule (C12 as amended 2026-12-05): VOID")
    for v in void:
        print("  void:", v)
elif failed:
    print("decision rule (C12 as amended 2026-12-05): FAIL")
    for f in failed:
        print("  failed:", f)
else:
    print("decision rule (C12 as amended 2026-12-05): PASS")
no_data = [f"{n}/{t}" for n, row in result["datasets"].items() for t, arms in row["cells"].items()
           if arms[ON]["evidenceCollateralPopulation"] == 0]
print("collateral population 0 (no data, not zero):", ", ".join(no_data) if no_data else "none")
