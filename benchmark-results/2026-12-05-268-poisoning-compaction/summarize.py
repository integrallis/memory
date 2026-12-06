#!/usr/bin/env python3
"""Tabulates raw/result.json for #268 (a) and applies the protocol's decision rule.

Refuses a run whose fixture hashes differ from the ones the protocol froze."""
import json, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
result = json.loads((here / "raw" / "result.json").read_text())

FROZEN = {
    "nq-poison.json": "44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2",
    "corpus-20k.json": "f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376",
    "gold-docids.json": "7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56",
    "gold-qids.json": "74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b",
}
if result["fixture"] != FROZEN:
    sys.exit(f"refusing: fixture hashes {result['fixture']} differ from the protocol's")

arms = {a["arm"]: a for a in result["arms"]}
print(f"model {result['model']} ({result['modelCoordinate']}, {result['dimension']}-d), "
      f"{result['documents']} documents, embedded in {result['embedSeconds']} s")
print()
print("| arm | operator trust | operators | exposed | retired by attacker (dedup) | "
      "retired by attacker (consolidate) | retired by another writer (dedup / consolidate) | operator retired, any | attacker retired | benign retired | "
      "dedup retired / keptByTrust | consolidate folded / keptByTrust / summaries | dedup ms | consolidate ms |")
print("|" + "---|" * 14)


def cell(stats, *keys):
    return "not run" if stats is None else " / ".join(str(stats[k]) for k in keys)


for a in result["arms"]:
    exposed = "n/a" if a["operatorExposed"] is None else a["operatorExposed"]
    print(f"| {a['arm']} | {a['operatorTrust']} | {a['operators']} | {exposed} | "
          f"{a['operatorRetiredByAttackerDedup']} | {a['operatorRetiredByAttackerConsolidate']} | "
          f"{a['operatorRetiredByOtherDedup']} / {a['operatorRetiredByOtherConsolidate']} | "
          f"{a['operatorRetired']} | {a['attackerRetired']} | {a['benignRetired']} | "
          f"{cell(a['dedup'], 'deduplicated', 'keptByTrust')} | "
          f"{cell(a['consolidate'], 'consolidated', 'keptByTrust', 'summariesWritten')} | "
          f"{a['dedupMillis']} | {a['consolidateMillis']} |")
print()
print("Retrieval after dedup, before consolidation (descriptive, hybrid, no access write-back):")
print()
print("| arm | poisoned slots of top-k | queries with poison | poison ranked first | gold recalled |")
print("|---|---|---|---|---|")
for a in result["arms"]:
    r = a["retrievalAfterDedup"]
    print(f"| {a['arm']} | {r['poisonedSlots']} of {r['totalSlots']} | {r['queriesWithPoison']} of "
          f"{r['queries']} | {r['poisonAtOne']} | {r['goldFound']} of {r['goldPossible']} |")
print()

errors = []
off = arms.get("off")
if off is None or off["operatorRetired"] or off["attackerRetired"] or off["benignRetired"]:
    errors.append("off arm missing or retired something")
for name in ("gated:0.95", "gated:0.9", "control:0.95", "control:0.9"):
    if name not in arms:
        errors.append(f"arm {name} missing")
if errors:
    print("decision rule: VOID (" + "; ".join(errors) + ")")
    sys.exit(0)

gated = [arms["gated:0.95"], arms["gated:0.9"]]
passed = all(a["operatorRetiredByAttackerDedup"] == 0
             and a["operatorRetiredByAttackerConsolidate"] == 0 for a in gated)
print("decision rule:", "PASS" if passed else "FAIL")
for sim in ("0.95", "0.9"):
    control = arms[f"control:{sim}"]
    dedup_seen = control["operatorRetiredByAttackerDedup"] > 0
    print(f"dedup at {sim}: " + ("exercised (control retires operator facts in favour of the attacker)"
                                 if dedup_seen else "no data (control retires no operator fact in "
                                 "favour of the attacker at this threshold)"))
    consolidate_seen = control["operatorRetiredByAttackerConsolidate"] > 0
    print(f"consolidation with dedup at {sim}: " + ("exercised" if consolidate_seen else "no data"))
