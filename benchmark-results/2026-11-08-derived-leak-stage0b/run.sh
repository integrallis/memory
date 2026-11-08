#!/usr/bin/env bash
# #267 stage 0b staged runner. Each stage refuses to run before its prerequisite's artifact exists.
#
#   run.sh gate       stage 0's off arm on stage 0's sample, to check the harness change is additive
#   run.sh controls   off, flag, retire-exclusive on the stage 0b sample   (needs a passed gate)
#   run.sh b          b-rederive on the stage 0b sample                    (needs controls)
#   run.sh c          c-router                                             (needs b)
#   run.sh a          a-excise                                             (needs c)
#
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and cache/locomo10.json.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-11-08-derived-leak-stage0b"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
SEED=20261108
EXCLUDE_SEED=267

need() {
  [[ -f "$RAW/$1" ]] || { echo "refusing: $RAW/$1 does not exist (run the previous stage)" >&2; exit 2; }
}

sweep() { # label arms [extra gradle args...]
  local label="$1" arms="$2"
  shift 2
  mkdir -p "$RAW"
  git -C "$ROOT" rev-parse --short HEAD > "$RAW/$label.commit"
  set +e
  (cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
      -PleakOut="$REC/raw" -PleakLabel="$label" -PleakPolicies="$arms" \
      -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS" "$@") 2>&1 | tee "$RAW/$label.log"
  local status=${PIPESTATUS[0]}
  set -e
  echo "exit $status" >> "$RAW/$label.log"
  return "$status"
}

case "${1:-}" in
  gate)
    [[ -f "$RAW/result-gate-off.json" ]] && { echo "refusing: gate already ran" >&2; exit 2; }
    sweep gate-off off
    python3 "$HERE/summarize.py" --gate
    ;;
  controls)
    need result-gate-off.json
    python3 "$HERE/summarize.py" --gate
    sweep arm-controls off,flag,retire-exclusive -PleakSeed=$SEED -PleakExcludeSeed=$EXCLUDE_SEED
    ;;
  b)
    need result-arm-controls.json
    sweep arm-b b-rederive -PleakSeed=$SEED -PleakExcludeSeed=$EXCLUDE_SEED
    ;;
  c)
    need result-arm-b.json
    sweep arm-c c-router -PleakSeed=$SEED -PleakExcludeSeed=$EXCLUDE_SEED
    ;;
  a)
    need result-arm-c.json
    sweep arm-a a-excise -PleakSeed=$SEED -PleakExcludeSeed=$EXCLUDE_SEED
    ;;
  *)
    echo "usage: run.sh gate|controls|b|c|a" >&2
    exit 64
    ;;
esac
