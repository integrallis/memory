#!/usr/bin/env bash
# Re-derive every number this record reports from committed artifacts: the two arms' replicate
# summaries, then the A/B table with the decision rule applied as written in the README.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
# The arms are read from this record (arm-*.json), pinned as they stood when the runs were made
# (commit 2796a6c2). The live definitions under memory-bench/vps/arms/ later gained a factsRoute
# requirement (#201) that these runs predate and could not have asserted (#303).
for arm in rank oldest-first; do
  python3 "$s" --manifest "$here/replicates-$arm.json" --arm "$here/arm-cr-bench-prompt-$arm.json" --out "$here/summary-$arm" --quiet
done
python3 - "$here" <<'PY'
import json, os, sys
here = sys.argv[1]
def agg(arm): return json.load(open(os.path.join(here, f"summary-{arm}/summary.json")))["aggregate"]
rank, old = agg("rank"), agg("oldest-first")
def f(a): return f"{a['score_mean']:.2f} ± {a['score_sd']:.2f} [{a['score_ci95'][0]:.2f}, {a['score_ci95'][1]:.2f}]"
revs = set()
for arm in ("rank", "oldest-first"):
    for r in json.load(open(os.path.join(here, f"summary-{arm}/summary.json")))["replicates"]:
        revs.add(r.get("dataset_revision") or "(not recorded)")
print("Conflict resolution under the benchmark prompt (E80 protocol), one jar, dataset revision(s):", ", ".join(sorted(revs)))
print("| arm | n | FC average (SubEM, mean ± sd, 95% t) | per sample |")
print("|---|---|---|---|")
for name, a in (("rank order (every cell before #77)", rank), ("oldest-first", old)):
    per = " / ".join(f"{k} {v:.1f}" for k, v in a["per_sample_mean"].items())
    print(f"| {name} | {a['completed']} | {f(a)} | {per} |")
lo, hi = rank["score_ci95"]
inside = lo <= old["score_mean"] <= hi
print(f"\nDecision rule: oldest-first mean {old['score_mean']:.2f} is {'inside' if inside else 'outside'} the rank arm's interval [{lo:.2f}, {hi:.2f}] -> "
      + ("null: rank order stays the default" if inside else "candidate: check FC-SH and FC-MH slices before adopting"))
PY
