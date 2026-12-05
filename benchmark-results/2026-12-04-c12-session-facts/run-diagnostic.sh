#!/usr/bin/env bash
# #278 / C12 diagnostic re-run (#512 review): the same arms, with each collateral loss broken down.
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and cache/locomo10.json.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-12-04-c12-session-facts"
RAW="$HERE/raw/diagnostic"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
[[ -f "$RAW/result-session-facts-diagnostic.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse --short HEAD > "$RAW/session-facts-diagnostic.commit"
set +e
(cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakOut="$REC/raw/diagnostic" -PleakLabel=session-facts-diagnostic \
    -PleakPolicies="session-facts:retire-exclusive,session-facts:off" \
    -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS") 2>&1 | tee "$RAW/session-facts-diagnostic.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status" >> "$RAW/session-facts-diagnostic.log"
exit "$status"
