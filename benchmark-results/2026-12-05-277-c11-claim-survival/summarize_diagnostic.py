#!/usr/bin/env python3
"""The diagnostic added after the C11 run (README "Diagnostic"): on the sampled LongMemEval-S
cases whose evidence is dated after their question, how many claims each arm invalidated and how
many were simply not yet valid at the instant validity is read. Not part of the frozen rule."""
import json, pathlib

here = pathlib.Path(__file__).resolve().parent
d = json.loads((here / "raw" / "diagnostic" / "result.json").read_text())
main = json.loads((here / "raw" / "result.json").read_text())
ids = d["caseIds"]["longmemeval-s"]
missing = [i for i in ids if i not in main["caseIds"]["longmemeval-s"]]
if missing:
    raise SystemExit(f"refusing: diagnostic cases {missing} are not in the run's sample")
print(f"diagnostic: {len(ids)} sampled LongMemEval-S cases with evidence dated after the question")
print()
print("| arm | claims | current | invalidated | not yet valid at the read instant | lost to the pass | "
      "summaries citing a claim |")
print("|---|---|---|---|---|---|---|")
for c in d["claimCells"]:
    print(f"| {c['arm']} | {c['claims']} | {c['current']} | {c['invalidated']} | {c['notYetValid']} | "
          f"{c['lostToPass']} | {c['summariesCitingClaims']} |")
print()
guarded = [c for c in d["claimCells"] if c["arm"] in ("claims", "claims:spo-episodic")]
explained = all(c["invalidated"] == 0 and c["current"] + c["notYetValid"] == c["claims"] for c in guarded)
print("guarded arms: " + ("every claim not current is dated after the read instant; none was invalidated"
                          if explained else "some claim not current is unexplained by its date"))
