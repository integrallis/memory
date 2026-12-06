#!/usr/bin/env bash
# #278 / C12 MemoryAgentBench re-run: the timed one-segment pilot (README, "Pilot"). Its log sizes
# the main run's budget (sizebudget.py). MEMORY_DATASETS must name the directory holding
# cache/mab-ar-lme-turns.json, the export pinned below.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-12-06-278-c12-mab-rerun"
OUT="$HERE/raw/pilot"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
EXPORT="$DATASETS/cache/mab-ar-lme-turns.json"
EXPORT_SHA256="ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b"
FILTER=(python3 "$ROOT/memory-bench/harness/home_paths.py" filter)

# The pilot names exactly the code that ran: refuse any modified tracked file, and any untracked file
# under a module's sources or this record (other than its raw output).
dirty="$(git -C "$ROOT" status --porcelain --untracked-files=no; git -C "$ROOT" status --porcelain -- ':(glob)memory-*/src/**' "$HERE" ":!$HERE/raw" | grep '^??' || true)"
[[ -z "$dirty" ]] || { echo "refusing: the tree is dirty; commit first:" >&2; echo "$dirty" >&2; exit 2; }
[[ -e "$OUT" ]] && { echo "refusing: the pilot already ran" >&2; exit 2; }
actual="$(shasum -a 256 "$EXPORT" | cut -d' ' -f1)"
[[ "$actual" == "$EXPORT_SHA256" ]] \
  || { echo "refusing: export sha256 $actual, the record pins $EXPORT_SHA256" >&2; exit 2; }
mkdir -p "$OUT"
git -C "$ROOT" rev-parse HEAD > "$OUT/pilot.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$OUT/machine.txt"
echo "export sha256 $actual" > "$OUT/pilot.log"

for segment in ar19 ar20 ar17 ar21 ar18; do
  echo "pilot segment $segment" >> "$OUT/pilot.log"
  start=$(date +%s)
  set +e
  (cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 --no-daemon \
      -PleakOut="$REC/raw/pilot" -PleakLabel=pilot \
      -PleakDatasets=mab-ar-lme -PleakMabFile="$EXPORT" -PleakTiers=server -PleakSegments="$segment" \
      -PleakPolicies="session-facts:retire-exclusive,session-facts:off" \
      -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS") 2>&1 \
    | "${FILTER[@]}" | tee "$OUT/attempt.log"
  status=${PIPESTATUS[0]}
  set -e
  cat "$OUT/attempt.log" >> "$OUT/pilot.log"
  echo "wall seconds $(( $(date +%s) - start ))" >> "$OUT/pilot.log"
  refused=0
  grep -q "which no selected dataset runs" "$OUT/attempt.log" && refused=1
  rm -f "$OUT/attempt.log"
  if [[ $status -ne 0 && $refused -eq 1 && ! -f "$OUT/result-pilot.json" ]]; then
    echo "segment $segment has no sampled question; next" >> "$OUT/pilot.log"
    continue
  fi
  echo "exit $status" >> "$OUT/pilot.log"
  exit "$status"
done
echo "exit 3" >> "$OUT/pilot.log"
echo "no context carries a sampled question" >&2
exit 3
