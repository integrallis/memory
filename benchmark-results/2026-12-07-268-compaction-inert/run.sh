#!/usr/bin/env bash
# #268 (b): the compaction gates against the ungated reference on the LongMemEval-S retrieval set.
# No model, no network, no spend: vectors come from the 2026-11-10 embedding job's merged cache.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
PARENT="$(cd "$ROOT/.." && pwd)"
RAW="$HERE/raw"
LME="${MEMORY_LME_FILE:-$PARENT/memory-datasets/cache/longmemeval-s.json}"
VECTORS="${MEMORY_LME_VECTORS:-$PARENT/memory-datasets/embeddings/longmemeval-full-2026-11-10/8abc2805873cd76c6771768874f08411.vec}"
[[ -f "$RAW/result.json" ]] && { echo "refusing: already ran" >&2; exit 2; }
mkdir -p "$RAW"
git -C "$ROOT" rev-parse HEAD > "$RAW/run.commit"
{ uname -srm; sysctl -n machdep.cpu.brand_string 2>/dev/null || true; java -version 2>&1; } > "$RAW/machine.txt"
set +e
start=$(date +%s)
(cd "$ROOT" && ./gradlew :memory-bench:runCompactionInert --max-workers=2 \
    -Dmemory.bench.inert.dataset="$LME" \
    -Dmemory.bench.inert.vectors="$VECTORS" \
    -Dmemory.bench.inert.arms=uniform:0.95,uniform:0.90,pinned:0.90,mixed:0.90,refused:0.90 \
    -Dmemory.bench.inert.out="$RAW/result.json") 2>&1 \
    | python3 "$ROOT/memory-bench/harness/home_paths.py" filter | tee "$RAW/run.log"
status=${PIPESTATUS[0]}
set -e
echo "exit $status wall $(( $(date +%s) - start ))s" >> "$RAW/run.log"
exit "$status"
