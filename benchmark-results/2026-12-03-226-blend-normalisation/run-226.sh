#!/bin/bash
# #226: which normalisation of relevance feeds the recency/importance blend (raw | max | rank).
#
#   run-226.sh arms    every dataset x k x arm, from cached vectors where they exist; per-query rows
#   run-226.sh score   refuses until every arm's log is OK; then summarize.py > results.md
#
# Retrieval only: no reader, no judge, no reranker, no hosted call. Needs PROJECTS_DIR (the
# directory holding memory-research/reference_repos, memory-datasets/cache and
# memory-datasets/embeddings/q184-2026-11-05) and SCRATCH (outside the repository). Caches are
# copied into SCRATCH, never written in place, and verified against the sha256 in README.md.
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=${PROJECTS_DIR:?set PROJECTS_DIR to the directory holding memory-research and memory-datasets}
SCRATCH=${SCRATCH:?set SCRATCH to a scratch directory outside the repository}
[[ -d $projects/memory-research/reference_repos && -d $projects/memory-datasets/cache ]] \
  || { echo "no shared data under $projects"; exit 2; }
SRC=$projects/memory-datasets/embeddings/q184-2026-11-05/gemma-300m/none
VEC=8abc2805873cd76c6771768874f08411.vec
pinned_sha() { # bash 3.2 has no associative arrays
  case $1 in
    hotpotqa) echo ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a ;;
    longmemeval) echo 6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72 ;;
  esac
}
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
cpu() { if [[ -r /proc/cpuinfo ]]; then grep -m1 "model name" /proc/cpuinfo | cut -d: -f2- | sed 's/^ //'; else sysctl -n machdep.cpu.brand_string; fi; }
DATA=(-Dmemory.bench.referenceRepos="$projects/memory-research/reference_repos"
      -Dmemory.bench.datasetCache="$projects/memory-datasets/cache")

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }

# cache_for <dataset key> -> prints the scratch cache directory, verified
cache_for() {
  local dir="$SCRATCH/$1"
  mkdir -p "$dir"
  case $1 in
    hotpotqa|longmemeval)
      [[ -f $dir/$VEC ]] || cp "$SRC/$1/$VEC" "$dir/$VEC"
      local got; got=$(sha256 "$dir/$VEC")
      [[ $got == "$(pinned_sha "$1")" ]] || { echo "cache $1 sha256 $got != $(pinned_sha "$1")" >&2; exit 3; }
      ;;
    2wikimultihop)
      # No cached vectors exist: the first arm embeds into an empty cache; every later arm must read
      # the identical file, so its sha256 is recorded after the first arm and checked before each.
      local rec="$here/raw/2wikimultihop-cache.sha256"
      if [[ -f $rec ]]; then
        local got; got=$(sha256 "$dir/$VEC")
        [[ $got == "$(cat "$rec")" ]] || { echo "2wiki cache sha256 $got != recorded $(cat "$rec")" >&2; exit 3; }
      fi
      ;;
  esac
  echo "$dir"
}

# run <name> <cache dir> <-D properties...>
run() {
  local name=$1 cache=$2; shift 2
  local log="$here/raw/$name.log" tsv="$here/raw/$name.tsv"
  mkdir -p "$here/raw"
  if banner_ok "$log"; then echo "skip $log: already OK"; return 0; fi
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: $name ===" | tee -a "$log"
  echo "host=$(hostname) cpu=$(cpu) nproc=$(getconf _NPROCESSORS_ONLN) commit=$(cat "$here/COMMIT" 2>/dev/null || git -C "$repo" rev-parse --short HEAD)" | tee -a "$log"
  echo "cache sha256 before: $(sha256 "$cache/$VEC" 2>/dev/null || echo none)" | tee -a "$log"
  "$repo/gradlew" -p "$repo" :memory-bench:runDataset --max-workers=2 -PreleasedArtifactsOnly=true -q \
    "${DATA[@]}" -Dmemory.bench.model=gemma-300m -Dmemory.bench.rerank=off \
    -Dmemory.bench.embeddingCache="$cache" -Dmemory.bench.perQuery="$tsv" "$@" \
    --args="retrievers" 2>&1 \
    | grep --line-buffered -v "^WARNING" \
    | sed -u "s#$SCRATCH#<scratch>#g; s#$projects#<projects>#g; s#$HOME/#~/#g" | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -eq 0 ]] && ! grep -q "^Per-query outcomes: " "$log"; then
    status=97
    echo "per-query outcomes not written: the sweep measured nothing" | tee -a "$log"
  fi
  echo "cache sha256 after: $(sha256 "$cache/$VEC" 2>/dev/null || echo none)" | tee -a "$log"
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status: $name ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    exit $status
  fi
  echo "=== $(date -u +%FT%TZ) OK: $name ===" | tee -a "$log"
}

ARMS=(max raw rank)
KS=(5 10)
DATASETS=(2wikimultihop hotpotqa longmemeval)

names() {
  for d in "${DATASETS[@]}"; do for k in "${KS[@]}"; do for a in "${ARMS[@]}"; do
    echo "$d-k$k-$a"
  done; done; done
}

case ${1:-} in
  arms)
    for d in "${DATASETS[@]}"; do
      for k in "${KS[@]}"; do
        for a in "${ARMS[@]}"; do
          c=$(cache_for "$d") || exit 3
          case $d in
            2wikimultihop) props=(-Dmemory.bench.dataset=2wikimultihop -Dmemory.bench.limit=200) ;;
            hotpotqa) props=(-Dmemory.bench.dataset=hotpotqa -Dmemory.bench.limit=200) ;;
            longmemeval) props=(-Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.offset=0 -Dmemory.bench.limit=125) ;;
          esac
          run "$d-k$k-$a" "$c" "${props[@]}" -Dmemory.bench.k="$k" -Dmemory.bench.blendNormalisation="$a"
          if [[ $d == 2wikimultihop && ! -f $here/raw/2wikimultihop-cache.sha256 ]]; then
            sha256 "$c/$VEC" > "$here/raw/2wikimultihop-cache.sha256"
          fi
        done
      done
    done
    ;;
  score)
    for name in $(names); do
      banner_ok "$here/raw/$name.log" || { echo "refusing: raw/$name.log has no OK banner"; exit 4; }
    done
    (cd "$here" && python3 summarize.py > results.md)
    ;;
  *) echo "usage: run-226.sh arms|score"; exit 2 ;;
esac
