#!/usr/bin/env bash
# C11 second follow-up (#277): the survival sweep's claims arms on LoCoMo-10 and LongMemEval-S, verbatim
# summariser, the pass run and validity read after each case's latest event (passAt, readAt=latest-event).
# MEMORY_DATASETS names the memory-datasets directory (default: beside the repository).
# Stop rule (README): the sweep stops itself between cases at 7,200 s and writes no result; the
# gradle client is also killed at 7,500 s as a backstop. A run that leaves raw/run.log refuses a second.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:-$(cd "$ROOT/.." && pwd)/memory-datasets}"
# Refuse a dirty tree (carried over from #620): raw/run.commit must name exactly the code that ran.
# Any modified tracked file, or an untracked file under a module's sources or this record (other
# than its raw output), stops the run.
dirty="$(git -C "$ROOT" status --porcelain --untracked-files=no; git -C "$ROOT" status --porcelain -- ':(glob)memory-*/src/**' "$HERE" ":!$HERE/raw" | grep '^??' || true)"
if [[ -n "$dirty" ]]; then
  echo "refusing: the tree is dirty; commit first:" >&2
  echo "$dirty" >&2
  exit 2
fi
[[ -e "$RAW/result.json" || -e "$RAW/run.log" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/run.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
( cd "$DATASETS/cache" && shasum -a 256 locomo10.json longmemeval-s.json ) > "$RAW/datasets.sha256"
set +e
start=$(date +%s)
(cd "$ROOT" && perl -e 'alarm shift; exec @ARGV' 7500 ./gradlew :memory-bench:summarySurvivalSweep \
    --max-workers=2 --no-daemon \
    -PmemoryDatasets="$DATASETS" \
    -Psurvival.arms=claims,claims:spo-episodic,claims:bare-episodic \
    -Psurvival.datasets=locomo,longmemeval-s \
    -Psurvival.summarizer=verbatim \
    -Psurvival.wallSeconds=7200 \
    -Psurvival.sample=100:277 \
    -Psurvival.readAt=latest-event \
    -Psurvival.passAt=latest-event \
    -Psurvival.protocol=benchmark-results/2026-12-08-277-c11-fold-at-latest-event/README.md \
    -PsurvivalOut="$RAW/result.json") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/run.log"
exit "$status"
