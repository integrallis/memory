#!/usr/bin/env python3
"""Tabulates raw/result.json for the C11 second follow-up (#277) and applies the protocol's decision
rule: PASS needs every claim offered to the fold, current, never lost and never cited, in arms
`claims` and `claims:spo-episodic` on both datasets; VOID when a claim was not offered, when the
sensitivity arm keeps any claim current, when the LongMemEval-S case ids differ from #605's, or when
a cell is missing.

Refuses a result whose dataset hashes differ from the frozen ones, or that did not run the pass and
the read at latest-event. A run that wrote no result is reported as stopped, with no number."""
import json, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
raw = here / "raw"
log = (raw / "run.log").read_text().splitlines()
last = log[-1]
print("run commit:", (raw / "run.commit").read_text().strip()[:8])
print("runner:", last, "(limit 7200 s)")
if not (raw / "result.json").exists():
    print("result file: none")
    print("decision rule: STOPPED (no verdict, no numbers)")
    sys.exit(0)
result = json.loads((raw / "result.json").read_text())
FROZEN = {
    "locomo10.json": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4",
    "longmemeval-s.json": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
}
hashes = {}
for line in (raw / "datasets.sha256").read_text().splitlines():
    digest, name = line.split()
    hashes[name] = digest
if hashes != FROZEN:
    sys.exit(f"refusing: dataset hashes {hashes} differ from the protocol's")
if result["summarizer"] != "verbatim":
    sys.exit("refusing: C11 runs the verbatim summariser only")
if result.get("readAt") != "latest-event" or result.get("passAt") != "latest-event":
    sys.exit(f"refusing: readAt {result.get('readAt')!r} passAt {result.get('passAt')!r}; "
             "the protocol runs both at latest-event")

void = []
prior = json.loads((here.parent / "2026-12-05-277-c11-claim-survival" / "raw" / "result.json")
                   .read_text())
for d in ("locomo", "longmemeval-s"):
    if result["caseIds"].get(d) != prior["caseIds"].get(d):
        void.append(f"{d} case ids differ from #605's")

cells = {(c["dataset"], c["arm"]): c for c in result["claimCells"]}
probe = result["claimsProbe"]
print(f"probe: hybrid recall of each claim's own text, top {probe['k']}, "
      f"{probe['dimension']}-d bag-of-words vectors, access write-back off; "
      f"pass and 'before' probe at: {result['passAt']}; validity read at: {result['readAt']}")
print()
print("| dataset | arm | cases | cases passed later | claims | offered | current | "
      "retrievable before | retrievable after | lost to the pass | summaries citing a claim | "
      "invalidated | episodes folded | summaries | seconds |")
print("|" + "---|" * 15)
for c in result["claimCells"]:
    print(f"| {c['dataset']} | {c['arm']} | {c['cases']} | {c['casesPassedLater']} | {c['claims']} | "
          f"{c['offered']} | {c['current']} | {c['retrievableBefore']} | {c['retrievableAfter']} | "
          f"{c['lostToPass']} | {c['summariesCitingClaims']} | {c['invalidated']} | "
          f"{c['episodesFolded']} | {c['summaries']} | {c['seconds']} |")
print()

datasets = ("locomo", "longmemeval-s")
arms = ("claims", "claims:spo-episodic", "claims:bare-episodic")
missing = [f"{d}/{a}" for d in datasets for a in arms if (d, a) not in cells]
if missing:
    void.append("missing cells: " + ", ".join(missing))
for c in result["claimCells"]:
    if c["offered"] != c["claims"]:
        void.append(f"{c['dataset']}/{c['arm']}: {c['claims'] - c['offered']} claims not offered to the fold")
if not missing:
    for d in datasets:
        rate = cells[(d, "claims")]["retrievableBefore"] / cells[(d, "claims")]["claims"]
        note = "" if rate >= 0.95 else " (under 95 %: the retrievable half covers only what the probe finds)"
        print(f"{d}: retrievable before the pass {rate:.4f}{note}")
    for d in datasets:
        s = cells[(d, "claims:bare-episodic")]
        print(f"{d}: sensitivity arm left {s['current']} of {s['claims']} claims current, "
              f"invalidated {s['invalidated']}, {s['lostToPass']} lost to the pass")
        if s["current"] != 0:
            void.append(f"the sensitivity arm left {s['current']} claims current on {d}")
    # Consistency check, not part of the decision: no LoCoMo-10 case moves, so its cells should
    # equal #620's on every count (seconds aside).
    latest = json.loads((here.parent / "2026-12-06-277-c11-latest-event" / "raw" / "result.json")
                        .read_text())
    keys = ("cases", "claims", "current", "retrievableBefore", "retrievableAfter", "lostToPass",
            "summariesCitingClaims", "invalidated", "episodesFolded", "summaries")
    for c in latest["claimCells"]:
        if c["dataset"] != "locomo":
            continue
        mine = cells[("locomo", c["arm"])]
        diff = [k for k in keys if mine[k] != c[k]]
        print(f"locomo/{c['arm']}: " + ("equal to #620's" if not diff
                                       else "differs from #620's on " + ", ".join(diff)))
if void:
    print("decision rule: VOID (" + "; ".join(void) + ")")
    sys.exit(0)
failing = []
for d in datasets:
    for a in ("claims", "claims:spo-episodic"):
        c = cells[(d, a)]
        if (c["offered"] != c["claims"] or c["current"] != c["claims"] or c["lostToPass"] != 0
                or c["summariesCitingClaims"] != 0):
            failing.append(f"{d}/{a}")
print("decision rule: " + ("PASS" if not failing else "FAIL (" + ", ".join(failing) + ")"))
