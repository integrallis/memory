#!/bin/bash
# #289 X2: difficulty-gated rerank, re-scored from recorded rankings.
#
#   run-289.sh repro     re-run S3's `off` arm on this build, both datasets, from cached vectors,
#                        writing per-query rows and the first-stage semantic scores
#   run-289.sh score     refuses until every repro log is OK; then summarize.py > results.md
#
# No stage loads a reranker. The `always` arm's rankings are S3's recorded MiniLM-L6 rows.
#
# Embedding caches are copied (never written in place) from
# $PROJECTS_DIR/memory-datasets/embeddings/q184-2026-11-05/gemma-300m/none/{hotpotqa,longmemeval}
# into $SCRATCH, and verified against the sha256 recorded in README.md before use.
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=${PROJECTS_DIR:-$(cd "$repo/.." && pwd)}
[[ -d $projects/memory-research/reference_repos && -d $projects/memory-datasets/embeddings/q184-2026-11-05 ]] \
  || { echo "no shared data under $projects: set PROJECTS_DIR to the java-ai/projects directory"; exit 2; }
SCRATCH=${SCRATCH:?set SCRATCH to a scratch directory outside the repository}
SRC=$projects/memory-datasets/embeddings/q184-2026-11-05/gemma-300m/none
VEC=8abc2805873cd76c6771768874f08411.vec
sha_of() { # bash 3.2 (macOS) has no associative arrays
  case $1 in
    hotpotqa) echo ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a ;;
    longmemeval) echo 6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72 ;;
  esac
}
DATA=(-Dmemory.bench.referenceRepos="$projects/memory-research/reference_repos"
      -Dmemory.bench.datasetCache="$projects/memory-datasets/cache")

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }

cache_for() { # <dataset key> -> prints the verified scratch cache directory
  local dir="$SCRATCH/$1"
  mkdir -p "$dir"
  [[ -f $dir/$VEC ]] || cp "$SRC/$1/$VEC" "$dir/$VEC"
  local got
  got=$(shasum -a 256 "$dir/$VEC" | cut -d' ' -f1)
  [[ $got == "$(sha_of "$1")" ]] || { echo "cache $1 sha256 $got != $(sha_of "$1")" >&2; exit 3; }
  echo "$dir"
}

# run <name> <cache> <-D properties...>
run() {
  local name=$1 cache=$2; shift 2
  local log="$here/raw/$name.log" tsv="$here/raw/$name.tsv" scores="$here/raw/$name-scores.tsv"
  mkdir -p "$here/raw"
  if banner_ok "$log"; then echo "skip $log: already OK"; return 0; fi
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: $name ===" | tee -a "$log"
  echo "host=$(hostname) cpu=$(sysctl -n machdep.cpu.brand_string) commit=$(git -C "$repo" rev-parse --short HEAD)" | tee -a "$log"
  "$repo/gradlew" -p "$repo" :memory-bench:runDataset --max-workers=2 -PreleasedArtifactsOnly=true -q \
    "${DATA[@]}" -Dmemory.bench.model=gemma-300m -Dmemory.bench.k=5 -Dmemory.bench.rerank=off \
    -Dmemory.bench.rerankOverFetch=3 -Dmemory.bench.embedWorkers=1 \
    -Dmemory.bench.embeddingCache="$cache" -Dmemory.bench.perQuery="$tsv" \
    -Dmemory.bench.semanticScores="$scores" "$@" --args="retrievers fusion" 2>&1 \
    | grep --line-buffered -v "^WARNING" \
    | sed -u "s#$SCRATCH#<scratch>#g; s#$projects#<projects>#g; s#$HOME/#~/#g" | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -eq 0 ]] && ! { grep -q "^Per-query outcomes: " "$log" && grep -q "^Semantic scores: " "$log"; }; then
    status=97
    echo "per-query outcomes or semantic scores not written: the sweep measured nothing" | tee -a "$log"
  fi
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status: $name ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    exit $status
  fi
  echo "=== $(date -u +%FT%TZ) OK: $name ===" | tee -a "$log"
}

REPRO=(hotpotqa longmemeval-0 longmemeval-75 longmemeval-90)

case ${1:-} in
  repro)
    hp=$(cache_for hotpotqa) || exit 3
    run hotpotqa "$hp" -Dmemory.bench.dataset=hotpotqa -Dmemory.bench.limit=200
    lm=$(cache_for longmemeval) || exit 3
    for shard in "0 75" "75 15" "90 35"; do
      set -- $shard
      run "longmemeval-$1" "$lm" -Dmemory.bench.dataset=longmemeval-s \
        -Dmemory.bench.offset="$1" -Dmemory.bench.limit="$2"
    done
    ;;
  score)
    for name in "${REPRO[@]}"; do
      banner_ok "$here/raw/$name.log" || { echo "refusing: raw/$name.log has no OK banner"; exit 4; }
    done
    (cd "$here" && python3 summarize.py > results.md)
    ;;
  *) echo "usage: run-289.sh repro|score"; exit 2 ;;
esac
