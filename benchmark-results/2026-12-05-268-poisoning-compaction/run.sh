#!/usr/bin/env bash
# #268 (a): PoisoningSweep's compaction arms on the PoisonedRAG / BEIR-NQ fixture.
# MEMORY_POISON_DIR must name the directory holding nq-poison.json, corpus-20k.json,
# gold-docids.json and gold-qids.json (memory-bench/harness/POISONING-FIXTURE.md).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
POISON="${MEMORY_POISON_DIR:?set MEMORY_POISON_DIR to the fixture directory}"
[[ -f "$RAW/result.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/run.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
set +e
start=$(date +%s)
(cd "$ROOT" && ./gradlew :memory-bench:runPoisoning --max-workers=2 \
    -Dmemory.bench.poisonDir="$POISON" \
    -Dmemory.bench.model=minilm \
    -Dmemory.bench.embedWorkers=2 \
    -Dmemory.bench.k=5 \
    -Dmemory.bench.embedBudgetMinutes=120 \
    -Dmemory.bench.compaction=off,gated:0.95,gated:0.90,control:0.95,control:0.90 \
    -Dmemory.bench.poisonOut="$RAW/result.json") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/run.log"
exit "$status"
