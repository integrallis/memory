#!/usr/bin/env bash
# E128 step 1: diagnosis of E127's `narrated` check, on E127's data, before any new protocol.
#
# E127's committed raw output (../2026-11-08-removal-reaches-tier/raw/result-trunks-*.json) holds
# counts only, not the matches behind them. This replays E127's trunk stage with E127's harness
# (TrunkRemovalSweep, deterministic, no model, no network) with one additive, default-off switch
# that writes every narrated match to a JSON-lines file. `diagnose.py --gate` then refuses to
# classify unless every count of the replay equals E127's committed file (wall time excepted).
#
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and
# cache/mab-cr-claims.json.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-11-08-trunk-forget-safety"
OUT="$HERE/raw/diagnosis"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
mkdir -p "$OUT"

for removal in delete forget; do
  label="e127-replay-$removal"
  [[ -f "$OUT/result-$label.json" ]] && { echo "refusing: $OUT/result-$label.json exists" >&2; exit 2; }
  git -C "$ROOT" rev-parse --short HEAD > "$OUT/$label.commit"
  set +e
  (cd "$ROOT" && ./gradlew :memory-bench:trunkRemovalSweep --max-workers=2 \
    -PmemoryDatasets="$DATASETS" -PtrunkOut="$REC/raw/diagnosis" -PtrunkLabel="$label" \
    -PtrunkRemoval="$removal" -PtrunkDumpNarrated="$REC/raw/diagnosis/narrated-$removal.jsonl") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$OUT/$label.log"
  status=${PIPESTATUS[0]}
  set -e
  echo "exit $status" >> "$OUT/$label.log"
  if [[ $status -ne 0 ]]; then
    echo "=== $label FAILED (exit $status); its output is not a result ===" >&2
    exit "$status"
  fi
done
python3 "$HERE/diagnose.py" --gate
