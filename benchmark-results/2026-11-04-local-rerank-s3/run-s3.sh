#!/bin/bash
# #134 S3: run one arm over W0.1's three shards on this machine.
#
#   run-s3.sh <arm> <embedding cache directory>
#
# <arm> is a memory.bench.rerank value: off | identity | minilm-l6-rerank | mxbai-rerank-xsmall.
# Each shard writes raw/<arm>/shard-<offset>.log (OK / FAILED banner, the command's own exit status
# via PIPESTATUS, as memory-bench/vps/runarm.sh does) and raw/<arm>/shard-<offset>.tsv (per query).
set -uo pipefail

arm=${1:?usage: run-s3.sh <arm> <embedding cache directory>}
cache=${2:?usage: run-s3.sh <arm> <embedding cache directory>}
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
groups="retrievers"
[[ $arm == off ]] && groups="retrievers fusion"

for shard in "0 75" "75 15" "90 35"; do
  set -- $shard
  offset=$1 limit=$2
  out="$here/raw/$arm"
  log="$out/shard-$offset.log"
  mkdir -p "$out"
  if [[ -f $log ]] && grep -q "=== .* OK: " "$log"; then
    echo "skip $log: already OK"; continue
  fi
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: arm=$arm offset=$offset limit=$limit groups=$groups ===" | tee -a "$log"
  echo "host=$(hostname) cpu=$(sysctl -n machdep.cpu.brand_string) commit=$(git -C "$repo" rev-parse --short HEAD)" | tee -a "$log"
  "$repo/gradlew" -p "$repo" :memory-bench:runDataset --max-workers=2 -PreleasedArtifactsOnly=true -q \
    -Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.model=gemma-300m -Dmemory.bench.k=5 \
    -Dmemory.bench.offset="$offset" -Dmemory.bench.limit="$limit" -Dmemory.bench.embedWorkers=1 \
    -Dmemory.bench.embeddingCache="$cache" -Dmemory.bench.rerank="$arm" \
    -Dmemory.bench.rerankOverFetch=3 -Dmemory.bench.perQuery="$out/shard-$offset.tsv" \
    --args="$groups" 2>&1 \
    | grep --line-buffered -v "^WARNING" | tee -a "$log"
  status=${PIPESTATUS[0]}
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status: arm=$arm offset=$offset ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    exit $status
  fi
  echo "=== $(date -u +%FT%TZ) OK: arm=$arm offset=$offset limit=$limit ===" | tee -a "$log"
done
