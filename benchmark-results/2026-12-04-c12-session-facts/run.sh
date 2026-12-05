#!/usr/bin/env bash
# #278 / C12: the session-facts arms of DerivedLeakSweep on stage 0's sample.
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and cache/locomo10.json.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-12-04-c12-session-facts"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
[[ -f "$RAW/result-session-facts.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse --short HEAD > "$RAW/session-facts.commit"
set +e
(cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakOut="$REC/raw" -PleakLabel=session-facts \
    -PleakPolicies="session-facts:retire-exclusive,session-facts:off" \
    -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS") 2>&1 | tee "$RAW/session-facts.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status" >> "$RAW/session-facts.log"
exit "$status"
