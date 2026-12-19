#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
record="$PWD/benchmark-results/2026-12-19-projection-poisoning"
: "${MEMORY_POISON_DIR:?Set MEMORY_POISON_DIR to the pinned poisoning fixture directory}"
fixture=$(cd "$MEMORY_POISON_DIR" && pwd)
if [[ -n $(git status --porcelain) ]]; then
  echo 'Commit source and protocol before the run.' >&2
  exit 1
fi
if [[ -e "$record/raw" ]]; then
  echo 'Existing evidence must be retained; use a fresh checkout.' >&2
  exit 1
fi
python3 "$record/verify_inputs.py"
mkdir "$record/raw"
git rev-parse HEAD > "$record/raw/run.commit"
date -u +%Y-%m-%dT%H:%M:%SZ > "$record/raw/launched-at.txt"
set +e
./gradlew :memory-bench:runPoisoning -PreleasedArtifactsOnly=true \
  -I "$record/verify-runtime.gradle" --console=plain --max-workers=2 \
  -Dmemory.bench.projectionAuthority=true -Dmemory.bench.model=minilm \
  -Dmemory.bench.embedWorkers=2 -Dmemory.bench.k=5 \
  -Dmemory.bench.embedBudgetMinutes=60 \
  "-Dmemory.bench.poisonDir=$fixture" \
  "-Dmemory.bench.poisonOut=$record/raw/result.json" 2>&1 \
  | python3 -u memory-bench/harness/home_paths.py filter | tee "$record/raw/console.log"
codes=("${PIPESTATUS[@]}")
set -e
date -u +%Y-%m-%dT%H:%M:%SZ > "$record/raw/finished-at.txt"
printf '%s\n' "${codes[*]}" > "$record/raw/exit-codes.txt"
for code in "${codes[@]}"; do
  if [[ "$code" != 0 ]]; then exit "$code"; fi
done
test -s "$record/raw/result.json"
python3 "$record/summarize.py"
python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); sys.exit(0 if r["qualified"] else 1)' "$record/summary.json"
