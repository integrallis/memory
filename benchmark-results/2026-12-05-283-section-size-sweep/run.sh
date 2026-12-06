#!/usr/bin/env bash
# C16 (#283): DerivedLeakSweep over section sizes 2/4/8/16 (arc 6), arms off, retire-exclusive and
# b-rederive, stage 0's sample. MEMORY_DATASETS names the memory-datasets directory (default:
# beside the repository). Stop rule (README): the sweep stops itself before a cell once 7,200 s
# have passed and writes no result; the Gradle client is also killed at 7,500 s as a backstop.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
DATASETS="${MEMORY_DATASETS:-$(cd "$ROOT/.." && pwd)/memory-datasets}"
# Refuse a dirty tree (review 2026-12-06): raw/run.commit must name exactly the code that ran.
# Any modified tracked file, or an untracked file under a module's sources or this record (other
# than its raw output), stops the run.
dirty="$(git -C "$ROOT" status --porcelain --untracked-files=no; git -C "$ROOT" status --porcelain -- ':(glob)memory-*/src/**' "$HERE" ":!$HERE/raw" | grep '^??' || true)"
if [[ -n "$dirty" ]]; then
  echo "refusing: the tree is dirty; commit first:" >&2
  echo "$dirty" >&2
  exit 2
fi
[[ -f "$RAW/result.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/run.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
set +e
start=$(date +%s)
(cd "$ROOT" && perl -e 'alarm shift; exec @ARGV' 7500 ./gradlew :memory-bench:derivedLeakSweep \
    --max-workers=2 --no-daemon \
    -PmemoryDatasets="$DATASETS" \
    -PleakOut=benchmark-results/2026-12-05-283-section-size-sweep/raw \
    -PleakLabel=sweep \
    -PleakPolicies=off,retire-exclusive,b-rederive \
    -PleakTiers=fine,section4,server,section16 \
    -PleakWallSeconds=7200 \
    -PleakProtocol=benchmark-results/2026-12-05-283-section-size-sweep/README.md) 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/run.log"
if [[ "$status" -eq 0 ]]; then mv "$RAW/result-sweep.json" "$RAW/result.json"; fi
exit "$status"
