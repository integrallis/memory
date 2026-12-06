#!/usr/bin/env bash
# C14 (#282): DerivedLeakSweep with the tier cut in arrival, event-time and session order, policies
# off and b-rederive, stage 0's tiers and sample. MEMORY_DATASETS names the memory-datasets
# directory (default: beside the repository). Stop rule (README): the sweep stops itself once
# 5,400 s have passed and writes no result (leak.budgetSeconds, checked per segment, which replaced
# this record's own leak.wallSeconds when #278's budget landed on main); the Gradle client is
# killed at 5,700 s.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:-$(cd "$ROOT/.." && pwd)/memory-datasets}"
[[ -f "$RAW/result.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
# The recorded commit must be what ran (review of #602): an uncommitted change would run under a
# commit that does not contain it.
if [[ -n "$(git -C "$ROOT" status --porcelain --untracked-files=normal)" ]]; then
  echo "refusing: the working tree has uncommitted changes; commit them so run.commit is what ran" >&2
  git -C "$ROOT" status --short >&2
  exit 2
fi
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/run.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
set +e
start=$(date +%s)
(cd "$ROOT" && perl -e 'alarm shift; exec @ARGV' 5700 ./gradlew :memory-bench:derivedLeakSweep \
    --max-workers=2 --no-daemon \
    -PmemoryDatasets="$DATASETS" \
    -PleakOut=benchmark-results/2026-12-05-282-event-time-sections/raw \
    -PleakLabel=orders \
    -PleakPolicies=off,off@event-time,off@session,b-rederive,b-rederive@event-time,b-rederive@session \
    -PleakBudgetSeconds=5400 \
    -PleakProtocol=benchmark-results/2026-12-05-282-event-time-sections/README.md) 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/run.log"
if [[ "$status" -eq 0 ]]; then mv "$RAW/result-orders.json" "$RAW/result.json"; fi
exit "$status"
