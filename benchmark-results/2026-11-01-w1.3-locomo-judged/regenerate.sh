#!/usr/bin/env bash
# Re-derive every number this record reports from the committed raw artifacts. The summariser reads
# the results files named in the manifests and writes summary.md / summary.json (judged k=50, n=3),
# summary-k10/ (k=10, n=3) and summary-floor/ (floor, n=1); the block below prints the per-category
# table for both scorers, the floor and the margins, read from the same files.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
python3 "$s" --manifest "$here/replicates.json" --arm "$root/memory-bench/vps/arms/locomo-judged.json" --out "$here" --quiet
python3 "$s" --manifest "$here/replicates-k10.json" --arm "$root/memory-bench/vps/arms/locomo-judged-k10.json" --out "$here/summary-k10" --quiet
python3 "$s" --manifest "$here/replicates-floor.json" --arm "$root/memory-bench/vps/arms/locomo-floor.json" --out "$here/summary-floor" --quiet
python3 - "$here" <<'PY'
import glob, json, os, statistics, sys
here = sys.argv[1]
def load(manifest):
    m = json.load(open(os.path.join(here, manifest)))
    out = []
    for r in m["replicates"]:
        files = sorted(glob.glob(os.path.join(here, r["dir"], "results_*.json")))
        if files:
            out.append(json.load(open(files[-1])))
    return out
arms = {"judged k=50": load("replicates.json"), "judged k=10": load("replicates-k10.json"), "floor": load("replicates-floor.json")}
cats = ["single-hop", "multi-hop", "temporal", "open-domain", "adversarial"]
def mean_sd(xs):
    xs = [x for x in xs if x is not None]
    if not xs: return None, None
    return statistics.mean(xs), (statistics.stdev(xs) if len(xs) > 1 else None)
def fmt(m, sd):
    if m is None: return "—"
    return f"{100*m:.2f}" + (f" ± {100*sd:.2f}" if sd is not None else "")
print("Mem0-judge accuracy, categories 1-4 (mean ± sd over replicates):")
for name, runs in arms.items():
    m, sd = mean_sd([r["judged"]["overall"] for r in runs]); print(f"  {name:12s} n={len(runs)}  {fmt(m, sd)}")
print("LoCoMo F1, all categories:")
for name, runs in arms.items():
    m, sd = mean_sd([r["judged"]["locomo_f1"]["overall"] for r in runs]); print(f"  {name:12s} n={len(runs)}  {fmt(m, sd)}")
print("\n| category | n | judge k=50 | judge k=10 | judge floor | margin k=50 | F1 k=50 | F1 k=10 | F1 floor |")
print("|---|---|---|---|---|---|---|---|---|")
for c in cats:
    row = [c, str(arms["judged k=50"][0]["judged"]["per_type_n"].get(c, "")) if arms["judged k=50"] else ""]
    j = {}
    for name, runs in arms.items():
        jm, jsd = mean_sd([r["judged"]["judge_per_category"].get(c) for r in runs]); j[name] = jm
        row.append(fmt(jm, jsd))
    margin = None if (j.get("judged k=50") is None or j.get("floor") is None) else j["judged k=50"] - j["floor"]
    row.append("—" if margin is None else f"{100*margin:+.1f}")
    for name, runs in arms.items():
        fm, fsd = mean_sd([r["judged"]["locomo_f1"]["per_category"].get(c) for r in runs]); row.append(fmt(fm, fsd))
    print("| " + " | ".join(row) + " |")
print("\n(adversarial has no judge column: the Mem0 protocol skips category 5; its LoCoMo-rule score is in the F1 columns)")
PY
