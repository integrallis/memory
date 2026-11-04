#!/bin/bash
# #134 S3 addendum A1: HotpotQA second dataset and the reranker truncation count.
#
#   run-a1.sh h0     <scratch dir>   harness gate: MiniLM embedder, HotpotQA 1000, no rerank
#   run-a1.sh arms   <scratch dir>   gemma-300m, HotpotQA 200: off, identity, minilm, mxbai
#   run-a1.sh window <scratch dir>   identity arm recording pairs (LongMemEval-S S3 shards and
#                                    HotpotQA 200), then RerankWindowProbe over each
#
# Every run writes a log with an OK / FAILED banner from the command's own exit status
# (PIPESTATUS), as memory-bench/vps/runarm.sh does. Scratch holds caches and pair files only.
set -uo pipefail

stage=${1:?usage: run-a1.sh <h0|arms|window> <scratch dir>}
scratch=${2:?usage: run-a1.sh <h0|arms|window> <scratch dir>}
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
hot="$here/raw/a1-hotpotqa"
win="$here/raw/a1-window"

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }

# run <log> <gradle task> <args string> <-D properties...>
run() {
  local log=$1 task=$2 args=$3; shift 3
  mkdir -p "$(dirname "$log")"
  if banner_ok "$log"; then echo "skip $log: already OK"; return 0; fi
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: $task $args $* ===" | tee -a "$log"
  echo "host=$(hostname) cpu=$(sysctl -n machdep.cpu.brand_string) commit=$(git -C "$repo" rev-parse --short HEAD)" | tee -a "$log"
  "$repo/gradlew" -p "$repo" "$task" --max-workers=2 -PreleasedArtifactsOnly=true -q "$@" \
    --args="$args" 2>&1 | grep --line-buffered -v "^WARNING" | sed -u "s#$scratch#<scratch>#g" | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    exit $status
  fi
  echo "=== $(date -u +%FT%TZ) OK: $task $args ===" | tee -a "$log"
}

hotpot() { # <log> <tsv> <model> <limit> <rerank> <cache> <groups> [extra -D...]
  local log=$1 tsv=$2 model=$3 limit=$4 rerank=$5 cache=$6 groups=$7; shift 7
  run "$log" :memory-bench:runDataset "$groups" \
    -Dmemory.bench.dataset=hotpotqa -Dmemory.bench.model="$model" -Dmemory.bench.k=5 \
    -Dmemory.bench.limit="$limit" -Dmemory.bench.embedWorkers=2 \
    -Dmemory.bench.embeddingCache="$cache" -Dmemory.bench.rerank="$rerank" \
    -Dmemory.bench.rerankOverFetch=3 -Dmemory.bench.perQuery="$tsv" "$@"
}

case $stage in
  h0)
    hotpot "$hot/h0-minilm-embedder.log" "$hot/h0-minilm-embedder.tsv" minilm-l6 1000 off \
      "$scratch/cache-hotpot-minilm" "retrievers fusion"
    ;;
  arms)
    banner_ok "$hot/h0-minilm-embedder.log" || { echo "refusing: H0 has no OK log"; exit 3; }
    for arm in off identity minilm-l6-rerank mxbai-rerank-xsmall; do
      groups="retrievers"; [[ $arm == off ]] && groups="retrievers fusion"
      hotpot "$hot/$arm.log" "$hot/$arm.tsv" gemma-300m 200 "$arm" \
        "$scratch/cache-hotpot-gemma" "$groups"
    done
    ;;
  window)
    hotpot "$win/hotpotqa-identity.log" "$win/hotpotqa-identity.tsv" gemma-300m 200 identity \
      "$scratch/cache-hotpot-gemma" "retrievers" -Dmemory.bench.rerankPairs="$scratch/pairs-hotpotqa.jsonl"
    for shard in "0 75" "75 15" "90 35"; do
      set -- $shard
      run "$win/longmemeval-identity-$1.log" :memory-bench:runDataset "retrievers" \
        -Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.model=gemma-300m -Dmemory.bench.k=5 \
        -Dmemory.bench.offset="$1" -Dmemory.bench.limit="$2" -Dmemory.bench.embedWorkers=1 \
        -Dmemory.bench.embeddingCache="$scratch/s3-cache" -Dmemory.bench.rerank=identity \
        -Dmemory.bench.rerankOverFetch=3 -Dmemory.bench.perQuery="$win/longmemeval-identity-$1.tsv" \
        -Dmemory.bench.rerankPairs="$scratch/pairs-longmemeval-$1.jsonl"
    done
    cat "$scratch"/pairs-longmemeval-{0,75,90}.jsonl > "$scratch/pairs-longmemeval.jsonl"
    gguf=$HOME/.modeljars/cache/sha256/07/0752a92bc33289f3fe230d1a33cce471f1a7fe1c8d5a491ca7fff6b068b0fc83/model.gguf
    mxbai=$HOME/.modeljars/cache/sha256/a2/a29bc212faf59c136ad0fd5712ecd2346e7b32c44a25b690625bc9ecebb14b8f
    for set in longmemeval hotpotqa; do
      run "$win/probe-$set.log" :memory-bench:rerankWindowProbe \
        "$scratch/pairs-$set.jsonl $gguf $mxbai"
    done
    ;;
  *) echo "unknown stage $stage"; exit 2 ;;
esac
