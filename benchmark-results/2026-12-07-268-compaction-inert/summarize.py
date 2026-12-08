#!/usr/bin/env python3
"""Tabulates raw/result.json for #268 (b) and applies the protocol's decision rule.

Refuses a run whose dataset or vector cache hashes differ from the ones the protocol froze."""
import json, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
result = json.loads((here / "raw" / "result.json").read_text())

FROZEN = {
    "dataset": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
    "vectors": "fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617",
}
if result["inputs"] != FROZEN:
    sys.exit(f"refusing: input hashes {result['inputs']} differ from the protocol's")

arms = {a["arm"]: a for a in result["arms"]}
print(f"{result['dataset']}: {result['questions']} questions, {result['distinctTexts']} distinct "
      f"turn texts, {result['dimension']}-d vectors from the cache (none embedded); "
      f"{result['seconds']} s in all")
print()
print(f"gates: `{result['gates']}`")
print()
print("| arm | records | dedup retired (reference / gated) | only reference / only gated / "
      "survivor differs | folded (reference / gated) | only reference / only gated | "
      "questions differing (dedup / consolidate) | keptPinned (dedup / consolidate) | "
      "keptByTrust (dedup / consolidate) | refused passes (dedup / consolidate) | summaries | s |")
print("|" + "---|" * 12)
for a in result["arms"]:
    d, c = a["dedup"], a["consolidate"]
    print(f"| {a['arm']} | {a['records']} | {a['referenceDedup']} / {a['gatedDedup']} | "
          f"{a['dedupOnlyReference']} / {a['dedupOnlyGated']} / {a['survivorMismatch']} | "
          f"{a['referenceFolded']} / {a['gatedFolded']} | "
          f"{a['foldedOnlyReference']} / {a['foldedOnlyGated']} | "
          f"{a['questionsDedupDiffering']} / {a['questionsConsolidationDiffering']} | "
          f"{d['keptPinned']} / {c['keptPinned']} | {d['keptByTrust']} / {c['keptByTrust']} | "
          f"{d['passesRefusedByPolicy']} / {c['passesRefusedByPolicy']} | "
          f"{c['summariesWritten']} | {a['seconds']} |")
print()

void = []
expected = ["uniform:0.95", "uniform:0.9", "pinned:0.9", "mixed:0.9", "refused:0.9"]
for name in expected:
    if name not in arms:
        void.append(f"arm {name} missing")
notes = []
if not void:
    r = arms["refused:0.9"]
    if not (r["gatedDedup"] == 0 and r["gatedFolded"] == 0
            and r["dedup"]["passesRefusedByPolicy"] == r["questions"]
            and r["consolidate"]["passesRefusedByPolicy"] == r["questions"]
            and r["referenceDedup"] + r["referenceFolded"] > 0):
        void.append("refused control did not show the write-policy gate")
    p = arms["pinned:0.9"]
    if not (p["foldedOnlyReference"] > 0 and p["consolidate"]["keptPinned"] > 0):
        void.append("pinned control did not show the pin in consolidation")
    if p["pinnedInReferenceDedup"] > 0:
        if not (p["questionsDedupDiffering"] > 0 and p["dedup"]["keptPinned"] > 0):
            void.append("pinned control did not show the pin in dedup")
        else:
            notes.append(f"pin control, dedup: shown ({p['pinnedInReferenceDedup']} pinned records "
                         f"the reference retires; {p['dedup']['keptPinned']} kept by the gate)")
    else:
        notes.append("pin control, dedup: no data (the reference dedup retires no pinned record)")
    m = arms["mixed:0.9"]
    if not (m["foldedOnlyReference"] > 0 and m["consolidate"]["keptByTrust"] > 0):
        void.append("mixed control did not show the trust gate in consolidation")
    notes.append(f"trust control, dedup (reported, not judged): {m['questionsDedupDiffering']} "
                 f"questions differ, keptByTrust {m['dedup']['keptByTrust']}")
if void:
    print("decision rule: VOID (" + "; ".join(void) + ")")
    sys.exit(0)


def inert(a):
    return (a["dedupOnlyReference"] == 0 and a["dedupOnlyGated"] == 0
            and a["survivorMismatch"] == 0 and a["foldedOnlyReference"] == 0
            and a["foldedOnlyGated"] == 0 and a["questionsDiffering"] == 0
            and a["dedup"]["keptPinned"] == 0 and a["consolidate"]["keptPinned"] == 0
            and a["dedup"]["keptByTrust"] == 0 and a["consolidate"]["keptByTrust"] == 0
            and a["dedup"]["passesRefusedByPolicy"] == 0
            and a["consolidate"]["passesRefusedByPolicy"] == 0)


passed = inert(arms["uniform:0.95"]) and inert(arms["uniform:0.9"])
print("decision rule:", "PASS" if passed else "FAIL")
for note in notes:
    print("- " + note)
