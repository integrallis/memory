#!/usr/bin/env bash
# Re-derive every number this record reports from committed artifacts: the calibration comparison
# (our compact retrieval log against the upstream file, when the reference clone is present), the
# two judged arms' summaries, and the comparison table against E112's committed summaries.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
python3 "$s" --manifest "$here/replicates-k5.json" --arm "$root/memory-bench/vps/arms/lme-mempalace-k5.json" --out "$here/summary-k5" --quiet
python3 "$s" --manifest "$here/replicates-k10.json" --arm "$root/memory-bench/vps/arms/lme-mempalace-k10.json" --out "$here/summary-k10" --quiet
upstream="${MEMPALACE_REF:-$root/../memory-research/reference_repos/mempalace}/benchmarks/results_mempal_raw_session_20260414_1629.jsonl"
if [ -f "$upstream" ]; then
  python3 "$root/memory-bench/harness/mempalace_raw_retrieval.py" --compare "$here/raw/mempalace_raw_session_ours.compact.jsonl" "$upstream"
else
  echo "(upstream MemPalace file not present at $upstream; calibration comparison skipped -- the README records it)"
fi
python3 - "$here" "$root" <<'PY'
import json, os, sys
here, root = sys.argv[1], sys.argv[2]
def agg(path):
    return json.load(open(path))["aggregate"]
ours = agg(os.path.join(root, "benchmark-results/2026-11-01-w1.2-longmemeval-judged/summary.json"))
floor = agg(os.path.join(root, "benchmark-results/2026-11-01-w1.2-longmemeval-judged/summary-floor/summary.json"))
k5 = agg(os.path.join(here, "summary-k5/summary.json")); k10 = agg(os.path.join(here, "summary-k10/summary.json"))
def f(a): return f"{a['score_mean']:.2f}" + (f" ± {a['score_sd']:.2f}" if a.get('score_sd') is not None else "")
print("Judged accuracy (LongMemEval protocol, judge gpt-4o-2024-08-06, reader gpt-4o-mini-2024-07-18), one protocol:")
print("| arm | retrieval unit, budget | n | judged accuracy | task-avg | margin over floor |")
print("|---|---|---|---|---|---|")
print(f"| ours, E112 (hybrid, gemma-300m, no extraction) | 50 turns → rounds | {ours['completed']} | {f(ours)} | {ours['secondary_mean']:.2f} | {ours['score_mean']-floor['score_mean']:+.2f} |")
print(f"| MemPalace raw (MiniLM sessions) | 5 sessions | {k5['completed']} | {f(k5)} | {k5['secondary_mean']:.2f} | {k5['score_mean']-floor['score_mean']:+.2f} |")
print(f"| MemPalace raw (MiniLM sessions) | 10 sessions | {k10['completed']} | {f(k10)} | {k10['secondary_mean']:.2f} | {k10['score_mean']-floor['score_mean']:+.2f} |")
print(f"| floor (reader alone) | — | {floor['completed']} | {f(floor)} | {floor['secondary_mean']:.2f} | — |")
print("\nPer type (means over replicates):")
types = list(ours["per_sample_mean"])
print("| type | ours k=50 turns | MemPalace k=5 | MemPalace k=10 | floor |"); print("|---|---|---|---|---|")
for t in types:
    print(f"| {t} | {ours['per_sample_mean'][t]:.1f} | {k5['per_sample_mean'].get(t, float('nan')):.1f} | {k10['per_sample_mean'].get(t, float('nan')):.1f} | {floor['per_sample_mean'].get(t, float('nan')):.1f} |")
PY
