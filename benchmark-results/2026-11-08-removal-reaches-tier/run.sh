#!/usr/bin/env bash
# #267 / #309 removal-reaches-tier staged runner (E127). Each stage refuses to run before its
# prerequisite's artifact exists.
#
#   run.sh gate           stage 0b's controls (forget) with this harness; must equal stage 0b's file
#   run.sh before-delete  the controls under delete                           (needs a passed gate)
#   run.sh after          the +tier arms, forget then delete                  (needs before-delete)
#   run.sh trunks         Part B: trunk options, delete then forget           (needs after)
#
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json, cache/locomo10.json and
# cache/mab-cr-claims.json.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-11-08-removal-reaches-tier"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
SAMPLE=(-PleakSeed=20261108 -PleakExcludeSeed=267)
CONTROLS=off,flag,retire-exclusive
TIER_ARMS=off+tier,flag+tier,retire-exclusive+tier

need() {
  [[ -f "$RAW/$1" ]] || { echo "refusing: $RAW/$1 does not exist (run the previous stage)" >&2; exit 2; }
}

refuse_rerun() {
  [[ -f "$RAW/$1" ]] && { echo "refusing: $RAW/$1 already exists" >&2; exit 2; }
  return 0
}

gradle() { # label task [args...]
  local label="$1" task="$2"
  shift 2
  mkdir -p "$RAW"
  git -C "$ROOT" rev-parse --short HEAD > "$RAW/$label.commit"
  set +e
  (cd "$ROOT" && ./gradlew "$task" --max-workers=2 -PmemoryDatasets="$DATASETS" "$@") 2>&1 \
    | tee "$RAW/$label.log"
  local status=${PIPESTATUS[0]}
  set -e
  echo "exit $status" >> "$RAW/$label.log"
  if [[ $status -ne 0 ]]; then
    echo "=== $label FAILED (exit $status); its output is not a result ===" >&2
  fi
  return "$status"
}

leak() { # label arms removal
  gradle "$1" :memory-bench:derivedLeakSweep -PleakOut="$REC/raw" -PleakLabel="$1" \
    -PleakPolicies="$2" -PleakRemoval="$3" -PleakProtocol="$REC/README.md" "${SAMPLE[@]}"
}

case "${1:-}" in
  gate)
    refuse_rerun result-gate.json
    leak gate "$CONTROLS" forget
    python3 "$HERE/summarize.py" --gate
    ;;
  before-delete)
    need result-gate.json
    python3 "$HERE/summarize.py" --gate
    refuse_rerun result-before-delete.json
    leak before-delete "$CONTROLS" delete
    ;;
  after)
    need result-before-delete.json
    refuse_rerun result-after-forget.json
    leak after-forget "$TIER_ARMS" forget
    leak after-delete "$TIER_ARMS" delete
    ;;
  trunks)
    need result-after-delete.json
    refuse_rerun result-trunks-delete.json
    gradle trunks-delete :memory-bench:trunkRemovalSweep -PtrunkOut="$REC/raw" \
      -PtrunkLabel=trunks-delete -PtrunkRemoval=delete
    gradle trunks-forget :memory-bench:trunkRemovalSweep -PtrunkOut="$REC/raw" \
      -PtrunkLabel=trunks-forget -PtrunkRemoval=forget
    ;;
  *)
    echo "usage: run.sh gate|before-delete|after|trunks" >&2
    exit 64
    ;;
esac
