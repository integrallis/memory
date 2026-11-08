#!/bin/bash
# #184 section 4.1: embedder quality on LongMemEval-S 0-124 and HotpotQA 200, no rerank.
#
#   run-184.sh gate                          gemma-300m from cached vectors, both datasets
#   run-184.sh hotpotqa    <model> <prefixes> one candidate arm on HotpotQA 200
#   run-184.sh longmemeval <model> <prefixes> one candidate arm on LongMemEval-S, S3's three shards
#
# <model> is a DatasetSweep MODELS key; <prefixes> a DatasetSweep PREFIXES key (none for raw text).
# Candidate stages refuse to start until `summarize.py --gate` passes on the gate logs.
#
# Embedding caches live outside the repository under $CACHE_ROOT, one directory per
# model / prefix set / dataset, so a stopped run resumes from what it already persisted.
#
# Every run writes raw/<model>/<prefixes>/<dataset>[-<offset>].log and .tsv. A log carries an OK
# banner only if the command's own exit status (PIPESTATUS) is 0 AND the sweep wrote its per-query
# file: DatasetSweep returns normally when the dataset or the model is unavailable, so exit status
# alone would let a run that measured nothing pass as OK.
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=$(cd "$repo/.." && pwd)
# The checkout may be a worktree, whose parent is not the projects directory. An explicit
# PROJECTS_DIR wins; otherwise the conventional layout is used. A worktree's parent can hold a stray
# memory-datasets/ (a dataset download only, no embedding caches), so the check is for the shared
# reference repositories and the q184 cache root, not for memory-datasets alone: falling back
# silently there re-embeds every text into an empty cache.
projects=${PROJECTS_DIR:-$projects}
[[ -d $projects/memory-research/reference_repos && -d $projects/memory-datasets/embeddings/q184-2026-11-05 ]] \
  || { echo "no shared data under $projects: set PROJECTS_DIR to the java-ai/projects directory"; exit 2; }
CACHE_ROOT=${CACHE_ROOT:-$projects/memory-datasets/embeddings/q184-2026-11-05}
DATA=(-Dmemory.bench.referenceRepos="$projects/memory-research/reference_repos"
      -Dmemory.bench.datasetCache="$projects/memory-datasets/cache")

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }

# run <log> <tsv> <args string> <-D properties...>
run() {
  local log=$1 tsv=$2 args=$3; shift 3
  mkdir -p "$(dirname "$log")"
  if banner_ok "$log"; then echo "skip $log: already OK"; return 0; fi
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: $args $* ===" | sed "s#$CACHE_ROOT#<cache>#g; s#$projects#<projects>#g" | tee -a "$log"
  echo "host=$(hostname) cpu=$(sysctl -n machdep.cpu.brand_string) commit=$(git -C "$repo" rev-parse --short HEAD)" | tee -a "$log"
  "$repo/gradlew" -p "$repo" :memory-bench:runDataset --max-workers=2 -PreleasedArtifactsOnly=true -q \
    "${DATA[@]}" -Dmemory.bench.k=5 -Dmemory.bench.rerank=off -Dmemory.bench.perQuery="$tsv" "$@" \
    --args="$args" 2>&1 | grep --line-buffered -v "^WARNING" \
    | sed -u "s#$CACHE_ROOT#<cache>#g; s#$projects#<projects>#g" | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -eq 0 ]] && ! grep -q "^Per-query outcomes: " "$log"; then
    status=97
    echo "no per-query outcomes written: the sweep measured nothing" | tee -a "$log"
  fi
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    exit $status
  fi
  echo "=== $(date -u +%FT%TZ) OK: $args ===" | tee -a "$log"
}

hotpotqa() { # <model> <prefixes>
  local out="$here/raw/$1/$2"
  run "$out/hotpotqa.log" "$out/hotpotqa.tsv" "retrievers fusion" \
    -Dmemory.bench.dataset=hotpotqa -Dmemory.bench.limit=200 -Dmemory.bench.embedWorkers=2 \
    -Dmemory.bench.model="$1" -Dmemory.bench.prefixes="$2" \
    -Dmemory.bench.embeddingCache="$CACHE_ROOT/$1/$2/hotpotqa"
}

longmemeval() { # <model> <prefixes>
  local out="$here/raw/$1/$2"
  for shard in "0 75" "75 15" "90 35"; do
    set -- "$1" "$2" $shard
    run "$out/longmemeval-$3.log" "$out/longmemeval-$3.tsv" "retrievers fusion" \
      -Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.offset="$3" -Dmemory.bench.limit="$4" \
      -Dmemory.bench.embedWorkers=2 -Dmemory.bench.model="$1" -Dmemory.bench.prefixes="$2" \
      -Dmemory.bench.embeddingCache="$CACHE_ROOT/$1/$2/longmemeval"
  done
}

gate_passed() { python3 "$here/summarize.py" --gate > /dev/null; }

stage=${1:?usage: run-184.sh <gate|hotpotqa|longmemeval> [model prefixes]}
case $stage in
  gate)
    hotpotqa gemma-300m none
    longmemeval gemma-300m none
    python3 "$here/summarize.py" --gate
    ;;
  hotpotqa|longmemeval)
    model=${2:?model key}; prefixes=${3:?prefixes key}
    gate_passed || { echo "refusing: the gate has not passed (python3 summarize.py --gate)"; exit 3; }
    "$stage" "$model" "$prefixes"
    ;;
  *) echo "unknown stage $stage"; exit 2 ;;
esac
