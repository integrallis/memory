#!/usr/bin/env bash
# Re-derive this record's curve from committed artifacts: both arms' replicates summarised, then
# accuracy by distance bin per arm (means over replicates) with the compaction counts beside.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
if [ ! -f "$here/replicates-ls-raw.json" ] && [ ! -f "$here/replicates-ls-compact.json" ]; then
  # Not run (#303): spend stopped before this arm's queue stage (README, Log), so no replicate
  # manifest and no raw result exist, and this record reports no number. Nothing to derive.
  echo "W1.5 not run: no replicates-ls-*.json and no raw/ results; this record reports no number (README, Log)."
  exit 0
fi
for arm in ls-raw ls-compact; do
  python3 "$root/memory-bench/vps/summarize_replicates.py" --manifest "$here/replicates-$arm.json" --arm "$root/memory-bench/vps/arms/$arm.json" --out "$here/summary-$arm" --quiet
done
python3 - "$here" <<'PY'
import collections, glob, json, os, statistics, sys
here = sys.argv[1]
curves = {}
for arm in ("ls-raw", "ls-compact"):
    reps = [json.load(open(f)) for f in sorted(glob.glob(os.path.join(here, "raw", f"{arm}-r*-*", "results_*.json")))]
    if not reps:
        continue
    bins = collections.defaultdict(list); comp = []
    for r in reps:
        j = r["judged"]
        for b, v in j["by_distance"].items():
            bins[b].append(100 * v["accuracy"])
        comp.append((j["compactions_total"], j["questions_with_compaction"], j["n"], 100 * j["overall"]))
    curves[arm] = (bins, comp)
if not curves:
    raise SystemExit("no raw results yet")
order = sorted({b for bins, _ in curves.values() for b in bins}, key=lambda b: int(b.split("-")[0]))
print("Judged accuracy by turns since the last evidence turn (means over replicates; n per bin in the summaries):")
print("| distance bin | " + " | ".join(curves) + " |"); print("|---|" + "---|" * len(curves))
for b in order:
    print(f"| {b} | " + " | ".join(f"{statistics.mean(bins[b]):.1f} (n={len(bins[b])} reps)" if b in bins else "—" for bins, _ in curves.values()) + " |")
for arm, (_, comp) in curves.items():
    print(f"\n{arm}: overall " + " / ".join(f"{c[3]:.1f}" for c in comp) + f"; compactions per replicate " + " / ".join(str(c[0]) for c in comp) + f"; questions with a compaction " + " / ".join(f"{c[1]}/{c[2]}" for c in comp))
PY
