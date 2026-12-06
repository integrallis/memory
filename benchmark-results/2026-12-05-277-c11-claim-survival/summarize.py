#!/usr/bin/env python3
"""Tabulates raw/result.json for C11 (#277) and applies the protocol's decision rule.

Refuses a result whose dataset hashes differ from the ones the protocol froze."""
import json, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
result = json.loads((here / "raw" / "result.json").read_text())
FROZEN = {
    "locomo10.json": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4",
    "longmemeval-s.json": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
}
hashes = {}
for line in (here / "raw" / "datasets.sha256").read_text().splitlines():
    digest, name = line.split()
    hashes[name] = digest
if hashes != FROZEN:
    sys.exit(f"refusing: dataset hashes {hashes} differ from the protocol's")
if result["summarizer"] != "verbatim":
    sys.exit("refusing: C11 runs the verbatim summariser only")

cells = {(c["dataset"], c["arm"]): c for c in result["claimCells"]}
probe = result["claimsProbe"]
print(f"probe: hybrid recall of each claim's own text, top {probe['k']}, "
      f"{probe['dimension']}-d bag-of-words vectors, access write-back off")
print()
print("| dataset | arm | cases | claims | current | retrievable before | retrievable after | "
      "lost to the pass | summaries citing a claim | episodes folded | summaries | seconds |")
print("|" + "---|" * 12)
for c in result["claimCells"]:
    print(f"| {c['dataset']} | {c['arm']} | {c['cases']} | {c['claims']} | {c['current']} | "
          f"{c['retrievableBefore']} | {c['retrievableAfter']} | {c['lostToPass']} | "
          f"{c['summariesCitingClaims']} | {c['episodesFolded']} | {c['summaries']} | "
          f"{c['seconds']} |")
print()

datasets = ("locomo", "longmemeval-s")
arms = ("claims", "claims:spo-episodic", "claims:bare-episodic")
missing = [f"{d}/{a}" for d in datasets for a in arms if (d, a) not in cells]
if missing:
    print("decision rule: VOID (missing cells: " + ", ".join(missing) + ")")
    sys.exit(0)
for d in datasets:
    rate = cells[(d, "claims")]["retrievableBefore"] / cells[(d, "claims")]["claims"]
    note = "" if rate >= 0.95 else " (under 95 %: the retrievable half covers only what the probe finds)"
    print(f"{d}: retrievable before the pass {rate:.4f}{note}")
blind = [d for d in datasets
         if cells[(d, "claims:bare-episodic")]["current"] == cells[(d, "claims:bare-episodic")]["claims"]]
if blind:
    print("decision rule: VOID (the sensitivity arm retired no claim on " + ", ".join(blind) + ")")
    sys.exit(0)
for d in datasets:
    # Erratum 2026-12-06: "retired" was claims minus current, which also counted claims not yet
    # valid at the read instant. The claims valid then are those current under arm `claims` (the
    # diagnostic shows none of its non-current claims was invalidated); retired = those minus the
    # sensitivity arm's current.
    s = cells[(d, "claims:bare-episodic")]
    valid = cells[(d, "claims")]["current"]
    print(f"{d}: sensitivity arm retired {valid - s['current']} of {valid} claims valid at the read "
          f"instant ({s['claims'] - valid} of {s['claims']} not yet valid then), "
          f"{s['lostToPass']} lost to the pass")
failing = []
for d in datasets:
    for a in ("claims", "claims:spo-episodic"):
        c = cells[(d, a)]
        if c["current"] != c["claims"] or c["lostToPass"] != 0 or c["summariesCitingClaims"] != 0:
            failing.append(f"{d}/{a}")
print("decision rule: " + ("PASS" if not failing else "FAIL (" + ", ".join(failing) + ")"))
