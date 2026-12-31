#!/bin/bash
# #844: the named fused-score re-rank reproduces #723's measured lists (README.md).
#
#   run.sh arms    every run of README.md "Data", from cached vectors only; per-query rows to raw/
#   run.sh score   refuses until every run's log carries an OK banner; then summarize.py > results.md
#
# Retrieval only: no reader, no judge, no reranker, no hosted call, no box. Needs:
#   PROJECTS_DIR  the directory holding memory-research/reference_repos and memory-datasets
#   SCRATCH       a scratch directory outside the repository (caches are copied there, verified)
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=${PROJECTS_DIR:?set PROJECTS_DIR to the directory holding memory-research and memory-datasets}
SCRATCH=${SCRATCH:?set SCRATCH to a scratch directory outside the repository}
EMB=$projects/memory-datasets/embeddings
VEC=8abc2805873cd76c6771768874f08411.vec
LOCOMO_TURNS=$projects/memory-datasets/cache/c3c5-2026-11-08/locomo.jsonl

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
cpu() { if [[ -r /proc/cpuinfo ]]; then grep -m1 "model name" /proc/cpuinfo | cut -d: -f2- | sed 's/^ //'; else sysctl -n machdep.cpu.brand_string; fi; }

# bash 3.2 has no associative arrays
cache_source() {
  case $1 in
    lme-a) echo "$EMB/q184-2026-11-05/gemma-300m/none/longmemeval/$VEC" ;;
    lme-b) echo "$EMB/longmemeval-full-2026-11-10/$VEC" ;;
    locomo) echo "$EMB/c3c5-2026-11-08/locomo/$VEC" ;;
    hotpotqa) echo "$EMB/q184-2026-11-05/gemma-300m/none/hotpotqa/$VEC" ;;
    2wiki) echo "$EMB/q226-2026-12-03/gemma-300m/none/2wikimultihop/$VEC" ;;
  esac
}
cache_sha() {
  case $1 in
    lme-a) echo 6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72 ;;
    lme-b) echo fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617 ;;
    locomo) echo c09c672f3ceda4eaf26fdd709bbe18af48d1e0224b5d639a9e662a40918f3432 ;;
    hotpotqa) echo ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a ;;
    2wiki) echo 6b90161dc2842344c17a067ad3e49951d06375f36b8998c895158f84d0097d98 ;;
  esac
}
dataset_props() {
  case $1 in
    lme-a) echo "-Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.offset=0 -Dmemory.bench.limit=125" ;;
    lme-b) echo "-Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.offset=125 -Dmemory.bench.limit=375" ;;
    locomo) echo "-Dmemory.bench.dataset=locomo-turns -Dmemory.bench.dataset.locomo-turns=$LOCOMO_TURNS -Dmemory.bench.limit=5000" ;;
    hotpotqa) echo "-Dmemory.bench.dataset=hotpotqa -Dmemory.bench.limit=200" ;;
    2wiki) echo "-Dmemory.bench.dataset=2wikimultihop -Dmemory.bench.limit=200" ;;
  esac
}

# cache_for <dataset> -> the scratch copy's directory, verified
cache_for() {
  local dir="$SCRATCH/cache-$1"
  mkdir -p "$dir"
  [[ -f $dir/$VEC ]] || cp "$(cache_source "$1")" "$dir/$VEC"
  local got; got=$(sha256 "$dir/$VEC")
  [[ $got == "$(cache_sha "$1")" ]] || { echo "cache $1 sha256 $got != $(cache_sha "$1")" >&2; exit 3; }
  echo "$dir"
}

lookahead_props() {
  case $1 in
    L9) echo "" ;;
    L*) echo "-Dmemory.bench.recencyLookahead=${1#L}" ;;
  esac
}

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }

# run <name> <dataset> <k> <arm>
run() {
  local name=$1 d=$2 k=$3 arm=$4
  local log="$here/raw/$name.log" tsv="$here/raw/$name.tsv"
  mkdir -p "$here/raw"
  if banner_ok "$log"; then echo "skip $name: already OK"; return 0; fi
  # A FAILED run is final (README "Kill criteria"): never re-run, reported as failed.
  if [[ -f $log ]] && grep -q "ARM FAILED" "$log"; then echo "skip $name: FAILED, final"; return 1; fi
  local cache; cache=$(cache_for "$d") || exit 3
  local build=$repo
  local commit; commit=$(git -C "$build" rev-parse --short=10 HEAD)
  : > "$log"
  echo "=== $(date -u +%FT%TZ) START: $name ===" | tee -a "$log"
  echo "host=${BENCH_HOST:-laptop} cpu=$(cpu) nproc=$(getconf _NPROCESSORS_ONLN) build=$arm commit=$commit java=$(java -version 2>&1 | head -1)" | tee -a "$log"
  echo "cache sha256 before: $(sha256 "$cache/$VEC")" | tee -a "$log"
  # shellcheck disable=SC2046
  "$build/gradlew" -p "$build" :memory-bench:runDataset --max-workers=2 -PreleasedArtifactsOnly=true -q \
    -Dmemory.bench.referenceRepos="$projects/memory-research/reference_repos" \
    -Dmemory.bench.datasetCache="$projects/memory-datasets/cache" \
    -Dmemory.bench.model=gemma-300m -Dmemory.bench.rerank=off -Dmemory.bench.embedWorkers=1 \
    -Dmemory.bench.embeddingCache="$cache" -Dmemory.bench.perQuery="$tsv" -Dmemory.bench.k="$k" \
    $(dataset_props "$d") $(lookahead_props "$arm") \
    --args="lookahead" 2>&1 \
    | grep --line-buffered -v "^WARNING" \
    | sed -u "s#$SCRATCH#<scratch>#g; s#$projects#<projects>#g; s#$HOME/#~/#g" | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -eq 0 ]] && ! grep -q "^Per-query outcomes: " "$log"; then
    status=97
    echo "per-query outcomes not written: the sweep measured nothing" | tee -a "$log"
  fi
  echo "cache sha256 after: $(sha256 "$cache/$VEC")" | tee -a "$log"
  if [[ $status -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$status: $name ===" | tee -a "$log"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
    return 1
  fi
  echo "=== $(date -u +%FT%TZ) OK: $name ===" | tee -a "$log"
}

TIMED=(lme-a lme-b locomo)

names() {
  for d in "${TIMED[@]}"; do for k in 2 5 10; do echo "$d-k$k-L9 $d $k L9"; done; done
  for d in "${TIMED[@]}"; do echo "$d-k10-L0 $d 10 L0"; done
}

case ${1:-} in
  arms)
    # Every run is attempted once; a failed one does not stop the rest (amendment, README log).
    failed=0
    while read -r name d k a; do run "$name" "$d" "$k" "$a" || failed=$((failed + 1)); done < <(names)
    echo "runs failed: $failed"
    [[ $failed -eq 0 ]]
    ;;
  score)
    names | while read -r name _; do
      banner_ok "$here/raw/$name.log" || { echo "refusing: raw/$name.log has no OK banner"; exit 4; }
    done || exit 4
    (cd "$here" && python3 summarize.py > results.md)
    ;;
  *) echo "usage: run.sh arms|score"; exit 2 ;;
esac
