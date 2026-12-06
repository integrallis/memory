#!/usr/bin/env bash
# Diagnostic added after the C11 run (README "Diagnostic"): the three claims arms on the 11 sampled
# LongMemEval-S cases whose evidence is dated after their question, with the invalidated and
# not-yet-valid counters. Not part of the frozen decision rule.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$HERE/raw/diagnostic"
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
[[ -f "$OUT/result.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$OUT"
git -C "$ROOT" rev-parse HEAD > "$OUT/run.commit"
set +e
(cd "$ROOT" && perl -e 'alarm shift; exec @ARGV' 1900 ./gradlew :memory-bench:summarySurvivalSweep \
    --max-workers=2 --no-daemon \
    -PmemoryDatasets="$DATASETS" \
    -Psurvival.arms=claims,claims:spo-episodic,claims:bare-episodic \
    -Psurvival.datasets=longmemeval-s \
    -Psurvival.summarizer=verbatim \
    -Psurvival.wallSeconds=1800 \
    -Psurvival.caseIds=2133c1b5,gpt4_2f56ae70,gpt4_6ed717ea,gpt4_78cf46a3,gpt4_5dcc0aab,gpt4_2f584639,a3045048,gpt4_2312f94c,gpt4_65aabe59,c9f37c46,gpt4_1a1dc16d \
    -Psurvival.protocol=benchmark-results/2026-12-05-277-c11-claim-survival/README.md \
    -PsurvivalOut="$OUT/result.json") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$OUT/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status" >> "$OUT/run.log"
exit "$status"
