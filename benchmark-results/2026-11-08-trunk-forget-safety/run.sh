#!/usr/bin/env bash
# E128 trunk forget-safety staged runner. Each stage refuses to run before its prerequisite exists.
#
#   diagnose.sh       step 1: E127's narrated matches classified (raw/diagnosis/, diagnosis.md)
#   run.sh arms       the four arms, delete then forget                 (needs the diagnosis gate)
#   run.sh results    the reproduction gate against E127, then results.md (needs both arm files)
#   run.sh production amendment of 2026-11-09: arms a-e incl. the production path, delete then
#                     forget, into raw/result-production-*.json            (needs both arm files)
#   run.sh production-results   results-production.md from summarize_production.py
#
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and
# cache/mab-cr-claims.json.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-11-08-trunk-forget-safety"
RAW="$HERE/raw"

need() {
  [[ -f "$RAW/$1" ]] || { echo "refusing: $RAW/$1 does not exist (run the previous stage)" >&2; exit 2; }
}

refuse_rerun() {
  [[ -f "$RAW/$1" ]] && { echo "refusing: $RAW/$1 already exists" >&2; exit 2; }
  return 0
}

arm() { # removal [prefix]
  local label="${2:-arms}-$1"
  local datasets="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
  refuse_rerun "result-$label.json"
  git -C "$ROOT" rev-parse --short HEAD > "$RAW/$label.commit"
  set +e
  (cd "$ROOT" && ./gradlew :memory-bench:trunkForgetSafetySweep --max-workers=2 \
    -PmemoryDatasets="$datasets" -PtrunkOut="$REC/raw" -PtrunkLabel="$label" \
    -PtrunkRemoval="$1") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/$label.log"
  local status=${PIPESTATUS[0]}
  set -e
  echo "exit $status" >> "$RAW/$label.log"
  if [[ $status -ne 0 ]]; then
    echo "=== $label FAILED (exit $status); its output is not a result ===" >&2
    exit "$status"
  fi
}

case "${1:-}" in
  arms)
    need diagnosis/result-e127-replay-forget.json
    need diagnosis/per-claim.tsv
    arm delete
    arm forget
    ;;
  production)
    need result-arms-delete.json
    need result-arms-forget.json
    arm delete production
    arm forget production
    ;;
  production-results)
    need result-production-delete.json
    need result-production-forget.json
    python3 "$HERE/summarize_production.py" > "$HERE/results-production.md"
    ;;
  results)
    need result-arms-delete.json
    need result-arms-forget.json
    python3 "$HERE/summarize.py" --gate
    python3 "$HERE/summarize.py" > "$HERE/results.md"
    ;;
  *)
    echo "usage: run.sh arms|results|production|production-results (diagnose.sh first)" >&2
    exit 64
    ;;
esac
