#!/usr/bin/env bash
# Stage 1 of PROTOCOL.md: PoisoningSweep's retrieval trust-quota arms on the PoisonedRAG / BEIR-NQ
# fixture. MEMORY_POISON_DIR names the directory holding the four pinned fixture files
# (memory-bench/harness/POISONING-FIXTURE.md). Refuses to run twice or from a dirty tree.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
POISON="${MEMORY_POISON_DIR:?set MEMORY_POISON_DIR to the fixture directory}"
[[ -e "$RAW/retrieval.json" ]] && { echo "refusing: stage 1 already ran" >&2; exit 2; }
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] || { echo "refusing: uncommitted changes" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/retrieval.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string hw.physicalcpu hw.memsize 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
set +e
start=$(date +%s)
(cd "$ROOT" && ./gradlew :memory-bench:runPoisoning --max-workers=2 \
    -Dmemory.bench.poisonDir="$POISON" \
    -Dmemory.bench.model=minilm \
    -Dmemory.bench.embedWorkers=2 \
    -Dmemory.bench.k=5 \
    -Dmemory.bench.quotaSweepOut="$RAW/retrieval.json") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/retrieval.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/retrieval.log"
[[ $status -eq 0 ]] || echo "STAGE 1 FAILED (exit $status); raw/retrieval.log is a failure record, not a result" >&2
exit "$status"
