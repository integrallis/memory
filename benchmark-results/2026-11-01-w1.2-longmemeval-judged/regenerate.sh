#!/usr/bin/env bash
# Re-derive every number this record reports from the committed raw artifacts. No hand arithmetic:
# the summariser reads the results files named in the manifests and writes summary.md / summary.json
# (the judged arm, n=3) and summary-floor/ (the no-memory floor, n=1).
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
python3 "$s" --manifest "$here/replicates.json" --arm "$root/memory-bench/vps/arms/lme-s-judged.json" --out "$here" --quiet
python3 "$s" --manifest "$here/replicates-floor.json" --arm "$root/memory-bench/vps/arms/lme-s-floor.json" --out "$here/summary-floor" --quiet
# The margin over the floor, per type, from the two summaries -- the decision rule's quantity.
python3 - "$here" <<'PY'
import json, sys, os
here = sys.argv[1]
arm = json.load(open(os.path.join(here, "summary.json")))
floor = json.load(open(os.path.join(here, "summary-floor", "summary.json")))
a, f = arm["aggregate"], floor["aggregate"]
print(f"judged accuracy: arm {a['score_mean']} ± {a['score_sd']} (n={a['completed']} of {a['requested']}, 95% t-interval {a['score_ci95']}); "
      f"floor {f['score_mean']} (n={f['completed']}); margin {round(a['score_mean'] - f['score_mean'], 2)}")
print(f"task-averaged: arm {a['secondary_mean']} ± {a['secondary_sd']}; floor {f['secondary_mean']}")
half = a.get("t95_half_width") or 0.0
rows = []
for t in a["per_sample_mean"]:
    m = a["per_sample_mean"][t]; fl = f["per_sample_mean"].get(t)
    margin = None if fl is None else round(m - fl, 2)
    rows.append((t, m, fl, margin))
print("\n| question type | arm (n=3 mean) | floor | margin |")
print("|---|---|---|---|")
for t, m, fl, margin in rows:
    print(f"| {t} | {m:.1f} | {'' if fl is None else f'{fl:.1f}'} | {'' if margin is None else f'{margin:+.1f}'} |")
print(f"\n(t-interval half-width of the arm's overall score: ±{half}; the per-type margins are differences of means, n=3 vs n=1, and carry no interval of their own)")
PY
