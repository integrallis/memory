#!/usr/bin/env bash
# #278 / C12 on MemoryAgentBench: the session-facts arms on longmemeval-s, locomo10 and mab-ar-lme.
# MEMORY_DATASETS must name the directory holding cache/longmemeval-s.json and cache/locomo10.json;
# the MemoryAgentBench export is written to cache/mab-ar-lme-turns.json there with MAB_PYTHON
# (default python3, which needs the `datasets` package). Every stop rule of README.md is enforced here
# or in DerivedLeakSweep (the time budget).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REC="benchmark-results/2026-12-05-c12-mab-collateral"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:?set MEMORY_DATASETS to the directory holding cache/}"
PY="${MAB_PYTHON:-python3}"
EXPORT="$DATASETS/cache/mab-ar-lme-turns.json"
EXPORT_SHA256="ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b"
BUDGET_SECONDS=3600
FILTER=(python3 "$ROOT/memory-bench/harness/home_paths.py" filter)

# Stop rule: the protocol is committed and nothing the run depends on differs from the commit.
git -C "$ROOT" ls-files --error-unmatch "$REC/README.md" > /dev/null 2>&1 \
  || { echo "refusing: $REC/README.md is not committed" >&2; exit 2; }
frozen=("$REC/README.md" "$REC/run.sh" memory-bench/src memory-bench/build.gradle.kts \
  memory-bench/harness/export_mab_lme_turns.py)
if [[ -n "$(git -C "$ROOT" status --porcelain -- "${frozen[@]}")" ]]; then
  echo "refusing: uncommitted changes to the protocol or the harness:" >&2
  git -C "$ROOT" status --porcelain -- "${frozen[@]}" >&2
  exit 2
fi
# Stop rule: one run per record.
[[ -f "$RAW/result-session-facts-mab.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"

# The export, at the pinned revision; any other bytes are refused.
if [[ ! -f "$EXPORT" ]]; then
  (cd "$ROOT/memory-bench/harness" && "$PY" export_mab_lme_turns.py "$EXPORT") 2>&1 \
    | { grep -v -e "couldn't be found on the Hugging Face Hub" -e "Found the latest cached" || true; } \
    | "${FILTER[@]}" > "$RAW/export.log"
fi
actual="$(shasum -a 256 "$EXPORT" | cut -d' ' -f1)"
echo "export sha256 $actual" >> "$RAW/export.log"
[[ "$actual" == "$EXPORT_SHA256" ]] \
  || { echo "refusing: export sha256 $actual, protocol pins $EXPORT_SHA256" >&2; exit 2; }

git -C "$ROOT" rev-parse --short HEAD > "$RAW/session-facts-mab.commit"
start=$(date +%s)
set +e
(cd "$ROOT" && ./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakOut="$REC/raw" -PleakLabel=session-facts-mab \
    -PleakDatasets="longmemeval-s,locomo10,mab-ar-lme" -PleakMabFile="$EXPORT" \
    -PleakBudgetSeconds="$BUDGET_SECONDS" \
    -PleakPolicies="session-facts:retire-exclusive,session-facts:off" \
    -PleakProtocol="$REC/README.md" -PmemoryDatasets="$DATASETS") 2>&1 \
  | "${FILTER[@]}" | tee "$RAW/session-facts-mab.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status" >> "$RAW/session-facts-mab.log"
echo "wall seconds $(( $(date +%s) - start ))" >> "$RAW/session-facts-mab.log"
exit "$status"
