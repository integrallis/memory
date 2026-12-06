#!/usr/bin/env bash
# #278 / C12 MemoryAgentBench re-run: the session-facts arms on mab-ar-lme, tier server, with the
# budget the pilot sized. MEMORY_DATASETS must name the directory holding cache/mab-ar-lme-turns.json
# (the export pinned below; memory-bench/harness/export_mab_lme_turns.py writes it). Every stop rule
# of README.md is enforced here or in DerivedLeakSweep (the time budget).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-12-06-278-c12-mab-rerun"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
EXPORT="$DATASETS/cache/mab-ar-lme-turns.json"
EXPORT_SHA256="ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b"
BUDGET_SECONDS=1200
FILTER=(python3 "$ROOT/memory-bench/harness/home_paths.py" filter)

# Stop rule: the run names exactly the code that ran.
dirty="$(git -C "$ROOT" status --porcelain --untracked-files=no; git -C "$ROOT" status --porcelain -- ':(glob)memory-*/src/**' "$HERE" ":!$HERE/raw" | grep '^??' || true)"
[[ -z "$dirty" ]] || { echo "refusing: the tree is dirty; commit first:" >&2; echo "$dirty" >&2; exit 2; }
# Stop rule: the protocol was committed after the pilot's raw output.
pilot="$(git -C "$ROOT" log -1 --format=%H --diff-filter=A -- "$REC/raw/pilot/pilot.log")"
protocol="$(git -C "$ROOT" log -1 --format=%H -- "$REC/README.md")"
if [[ -z "$pilot" || "$pilot" == "$protocol" ]] || ! git -C "$ROOT" merge-base --is-ancestor "$pilot" "$protocol"; then
  echo "refusing: the protocol commit ($protocol) does not postdate the pilot's ($pilot)" >&2
  exit 2
fi
# Stop rule: one run per record.
[[ -e "$RAW/result-main.json" || -e "$RAW/main.log" ]] && { echo "refusing: already ran" >&2; exit 2; }
actual="$(shasum -a 256 "$EXPORT" | cut -d' ' -f1)"
[[ "$actual" == "$EXPORT_SHA256" ]] \
  || { echo "refusing: export sha256 $actual, protocol pins $EXPORT_SHA256" >&2; exit 2; }

git -C "$ROOT" rev-parse HEAD > "$RAW/main.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
echo "export sha256 $actual" > "$RAW/main.log"
start=$(date +%s)
set +e
(cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 --no-daemon \
    -PleakOut="$REC/raw" -PleakLabel=main \
    -PleakDatasets=mab-ar-lme -PleakMabFile="$EXPORT" -PleakTiers=server \
    -PleakBudgetSeconds="$BUDGET_SECONDS" \
    -PleakPolicies="session-facts:retire-exclusive,session-facts:off" \
    -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS") 2>&1 \
  | "${FILTER[@]}" | tee -a "$RAW/main.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status" >> "$RAW/main.log"
echo "wall seconds $(( $(date +%s) - start ))" >> "$RAW/main.log"
exit "$status"
