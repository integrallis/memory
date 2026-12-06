#!/usr/bin/env python3
"""Tabulates raw/result-main.json and applies README.md's decision rule (C12's, as amended on
2026-12-05, on mab-ar-lme and tier server). If the run was stopped it reports the stop and no number.

The amended collateral loss leaves out a loss when none of the question's live gold turns contains
the answer; which losses those are is read from the same run's per-loss breakdown. No number is
typed by hand."""
import json, pathlib, re, sys

here = pathlib.Path(__file__).resolve().parent
raw = here / "raw"
ON, OFF, MAB, TIER = "session-facts:retire-exclusive", "session-facts:off", "mab-ar-lme", "server"
SHA = "ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b"
log = (raw / "main.log").read_text().splitlines()
exit_line = next(l for l in reversed(log) if l.startswith("exit "))
wall = next(l for l in reversed(log) if l.startswith("wall seconds "))
print("run commit:", (raw / "main.commit").read_text().strip()[:8])
print("runner:", exit_line + ",", wall, "of a budget of 1200 s")
if not (raw / "result-main.json").exists():
    stopped = [l for l in log if "stopped: the run passed its budget" in l]
    if stopped:
        print("cause:", re.sub(r"^.*?stopped:", "stopped:", stopped[0]))
    print("result file: none")
    print("decision rule (C12 as amended 2026-12-05): STOPPED (no verdict, no numbers)")
    sys.exit(0)
if exit_line != "exit 0":
    sys.exit("refusing: a result file beside a non-zero exit")
result = json.loads((raw / "result-main.json").read_text())


def excluded(loss):
    """The amendment: no live (not forgotten) gold turn contains the answer."""
    return not any(g["statesAnswer"] for g in loss["gold"] if not g["forgotten"])


void, failed = [], []
if result["datasetsSelected"] != [MAB]:
    void.append(f"datasetsSelected {result['datasetsSelected']}")
if result.get("tiersSelected") != [TIER]:
    void.append(f"tiersSelected {result.get('tiersSelected')}")
if "segmentsSelected" in result:
    void.append(f"segmentsSelected {result['segmentsSelected']} (a pilot, not the run)")
row = result["datasets"].get(MAB)
if row is None:
    void.append(f"{MAB} did not run")
    print("decision rule (C12 as amended 2026-12-05): VOID")
    for v in void:
        print("  void:", v)
    sys.exit(0)
if row["sha256"] != SHA:
    void.append(f"export sha256 {row['sha256']}")
print(f"dataset {MAB}: contexts {row['contexts']}, turns {row['turns']}, questions {row['questions']}, "
      f"eligible {row['eligible']}, sampled {row['sampled']}")
print()
keys = ["sampled", "leakAllExclusive", "leakAll", "evidenceCollateralPopulation",
        "evidenceCollateralPresentBefore", "evidenceCollateralLossAll"]
tail = ["turnsForgotten", "turnsNotFound", "factsPromoted", "factsRetired", "factsUntouched"]
print("| tier | arm | " + " | ".join(keys) + " | excluded by the amendment "
      "| collateral loss (amended) | " + " | ".join(tail) + " |")
print("|" + "---|" * (2 + len(keys) + 2 + len(tail)))
cells = row["cells"].get(TIER, {})
frozen = True
loss_rows = []
for arm in (ON, OFF):
    if arm not in cells:
        void.append(f"{TIER}/{arm} missing")
        continue
    cell = cells[arm]
    losses = cell["evidenceCollateralLosses"]
    if len(losses) != cell["evidenceCollateralLossAll"]:
        sys.exit(f"refusing: {arm} breaks down {len(losses)} losses of "
                 f"{cell['evidenceCollateralLossAll']}")
    out = sum(1 for loss in losses if excluded(loss))
    kept = cell["evidenceCollateralLossAll"] - out
    print(f"| {TIER} | {arm} | " + " | ".join(str(cell[k]) for k in keys)
          + f" | {out} | {kept} | " + " | ".join(str(cell[k]) for k in tail) + " |")
    if cell["turnsNotFound"] > 0:
        void.append(f"{arm}: turnsNotFound {cell['turnsNotFound']}")
    if arm == ON:
        frozen &= cell["leakAllExclusive"] == 0 and cell["evidenceCollateralLossAll"] == 0
        if cell["leakAllExclusive"] != 0:
            failed.append(f"{arm}: leakAllExclusive {cell['leakAllExclusive']}")
        if kept != 0:
            failed.append(f"{arm}: amended collateral loss {kept}")
        if cell["evidenceCollateralPresentBefore"] == 0:
            void.append(f"{arm}: no collateral question carried before the forget")
        loss_rows += losses
    else:
        frozen &= cell["leakAllExclusive"] > 0
        if cell["leakAllExclusive"] == 0:
            void.append(f"{arm}: the control leaks nothing")
print()
if loss_rows:
    print("| question | answer | gold turn | forgotten | states answer | excluded |")
    print("|---|---|---|---|---|---|")
    for loss in loss_rows:
        for g in loss["gold"]:
            print(f"| {loss['question']} | {loss['answer']} | {g['turn']} | {g['forgotten']} "
                  f"| {g['statesAnswer']} | {excluded(loss)} |")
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
