#!/usr/bin/env bash
# Re-derive this record's table from committed artifacts: the chunked arm's replicates beside E110
# (the window chunker, deployable prompt), both axes named, never one in place of the other.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
# The arm is read from this record (arm-cr-chunked-4096.json), pinned as it stood when the runs were
# made (commit 6997fcb3). The live definition later gained a factsRoute requirement (#201) that these
# runs predate and could not have asserted (#303).
python3 "$root/memory-bench/vps/summarize_replicates.py" --manifest "$here/replicates.json" --arm "$here/arm-cr-chunked-4096.json" --out "$here/summary" --quiet
python3 - "$here" "$root" <<'PY'
import json, os, sys
here, root = sys.argv[1], sys.argv[2]
def agg(p): return json.load(open(p))["aggregate"]
chunked = agg(os.path.join(here, "summary/summary.json"))
e110 = agg(os.path.join(root, "benchmark-results/2026-10-31-w0-rebaseline/summary.json")) if os.path.exists(os.path.join(root, "benchmark-results/2026-10-31-w0-rebaseline/summary.json")) else None
def f(a): return f"{a['score_mean']:.2f} ± {a['score_sd']:.2f} [{a['score_ci95'][0]:.2f}, {a['score_ci95'][1]:.2f}]"
print("Conflict resolution, deployable prompt, one jar; two ingestion axes:")
print("| arm | ingestion axis | n | FC average (SubEM) | per sample |"); print("|---|---|---|---|---|")
print(f"| this record | the benchmark's 4,096-token sentence chunks (no overlap) | {chunked['completed']} | {f(chunked)} | " + " / ".join(f"{k} {v:.1f}" for k, v in chunked["per_sample_mean"].items()) + " |")
if e110:
    print(f"| E110 (headline) | 1,000/100-token windows | {e110['completed']} | {f(e110)} | " + " / ".join(f"{k} {v:.1f}" for k, v in e110["per_sample_mean"].items()) + " |")
else:
    print("| E110 (headline) | 1,000/100-token windows | 3 | 62.79 ± 2.25 (EVIDENCE.md E110) | — |")
PY
