#!/usr/bin/env bash
# #330/#339 vector store size and ranking parity. Protocol: README.md in this directory.
#
#   ./run.sh                 # every arm, every cell -> raw/<arm>/<cell>/
#   ./run.sh pre-516 main    # only the arms named
#
# Each arm runs in a detached worktree at its commit, with this branch's harness file copied in
# (the protocol's "one harness for every arm"). A cell already in raw/ is never re-run.
#
# Environment:
#   WORK      scratch for worktrees and collections, never in the repo
#             (default: $TMPDIR/vector-store-parity)
#   DATASETS  memory-datasets checkout          (default: beside the main checkout)
#   RESEARCH  memory-research checkout          (default: beside the main checkout)
#   LME_S     longmemeval_s_cleaned.json        (default: $RESEARCH/mem0-calibration-work/data/...)
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(git -C "$here" rev-parse --show-toplevel)"
main_repo="$(dirname "$(git -C "$here" rev-parse --path-format=absolute --git-common-dir)")"
WORK="${WORK:-${TMPDIR:-/tmp}/vector-store-parity}"
DATASETS="${DATASETS:-$(dirname "$main_repo")/memory-datasets}"
RESEARCH="${RESEARCH:-$(dirname "$main_repo")/memory-research}"
LME_S="${LME_S:-$RESEARCH/mem0-calibration-work/data/longmemeval_s_cleaned.json}"
raw="$here/raw"
harness_rel="memory-bench/src/main/java/com/integrallis/memory/bench/VectorCommitCadence.java"
filter="$repo/memory-bench/harness/home_paths.py"

# The protocol's stop rule.
CELL_LIMIT_SECONDS=1200
ARM_TIMEOUTS_TO_STOP=2
RUN_LIMIT_SECONDS=21600

ARMS_ALL="pre-379:1a02e4769da76f22de2f9b68d84528cd56e160a0 post-379:35f41b339514545f8ed65012d68c71a1acfde3ce pre-516:44ea3dddf833e2a84ed24905e9d52de2bbd1ef35 post-516:4b5cccc1eb7272eb6de2a97b4d8246f894e610be main:4249cc77b8cc5a67c33131e1cbe5127a4d740f01"
CELLS="longmemeval-s:1000:write longmemeval-s:1000:recall longmemeval-s:10000:write longmemeval-s:10000:recall hotpotqa:1000:write hotpotqa:1000:recall hotpotqa:9500:write hotpotqa:9500:recall"

cell_dir() { echo "$1" | tr ':' '-'; }
stamp() { date -u +%Y-%m-%dT%H:%M:%SZ; }

machine() {
  local tree="$1" out="$2"
  {
    echo "commit $(git -C "$tree" rev-parse HEAD)"
    echo "harness $(shasum -a 256 "$tree/$harness_rel" | cut -d' ' -f1)"
    echo "harness-from $(git -C "$repo" rev-parse HEAD)"
    echo "dirty-outside-harness $(git -C "$tree" status --porcelain -- ":!$harness_rel" | wc -l | tr -d ' ')"
    uname -srm
    sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo || true
    java -version 2>&1 | head -1
    grep -E '^(vectors|models|modeljars)Version' "$tree/gradle.properties"
  } > "$out"
}

wanted="${*:-}"
run_start=$(date +%s)
mkdir -p "$raw" "$WORK"
for spec in $ARMS_ALL; do
  arm="${spec%%:*}"; commit="${spec#*:}"
  if [ -n "$wanted" ] && [[ " $wanted " != *" $arm "* ]]; then continue; fi
  tree="$WORK/wt-$arm"
  if [ ! -d "$tree" ]; then
    git -C "$repo" worktree add --detach "$tree" "$commit" > /dev/null || { echo "FAILED: worktree $arm" >&2; exit 1; }
  fi
  [ "$(git -C "$tree" rev-parse HEAD)" = "$commit" ] || { echo "REFUSED: $tree is not at $commit" >&2; exit 2; }
  cp "$repo/$harness_rel" "$tree/$harness_rel"
  mkdir -p "$raw/$arm"
  machine "$tree" "$raw/$arm/machine.txt"
  timeouts=0
  for cell in $CELLS; do
    out="$raw/$arm/$(cell_dir "$cell")"
    if [ -f "$out/run.json" ]; then echo "skip $arm $cell (done)"; continue; fi
    if [ $(( $(date +%s) - run_start )) -ge $RUN_LIMIT_SECONDS ]; then
      echo "$(stamp) run stopped: ${RUN_LIMIT_SECONDS}s wall limit reached" | tee -a "$raw/timing.txt"
      exit 3
    fi
    if [ "$timeouts" -ge "$ARM_TIMEOUTS_TO_STOP" ]; then
      echo "$(stamp) $arm stopped: $timeouts cells timed out" | tee -a "$raw/$arm/timing.txt"
      break
    fi
    IFS=: read -r dataset records mix <<< "$cell"
    rm -rf "$out"; mkdir -p "$out"
    t0=$(date +%s)
    python3 "$here/cell_limit.py" "$CELL_LIMIT_SECONDS" "$out/stdout.raw" -- \
      "$tree/gradlew" -p "$tree" -q --no-daemon --max-workers=2 :memory-bench:vectorCommitCadence \
      -Dmemory.bench.dataset="$dataset" \
      -Dmemory.bench.dataset.longmemeval-s="$LME_S" \
      -Dmemory.bench.referenceRepos="$RESEARCH/reference_repos" \
      -Dmemory.bench.datasetCache="$DATASETS/cache" \
      -Dmemory.bench.embeddingCache="$DATASETS/embeddings" \
      -Dmemory.bench.embedWorkers=2 \
      -Dmemory.bench.cadence.records="$records" \
      -Dmemory.bench.cadence.mix="$mix" \
      -Dmemory.bench.cadence.ops=200 \
      -Dmemory.bench.cadence.seed=1 \
      -Dmemory.bench.cadence.k=10 \
      -Dmemory.bench.cadence.settleMillis=3000 \
      -Dmemory.bench.cadence.arm="$arm" \
      -Dmemory.bench.cadence.out="$out" \
      -Dmemory.bench.cadence.work="$WORK/collection-$arm-$(cell_dir "$cell")"
    rc=$?
    # Logs name caches under the home directory and the worktree; committed text may not.
    python3 "$filter" filter < "$out/stdout.raw" > "$out/stdout.log"; rm -f "$out/stdout.raw"
    echo "$(stamp) $arm $cell rc=$rc wall=$(( $(date +%s) - t0 ))s" | tee -a "$raw/$arm/timing.txt"
    if [ "$rc" -eq 124 ]; then timeouts=$((timeouts + 1)); fi
    if [ "$rc" -ne 0 ]; then rm -f "$out/run.json"; fi
  done
done
echo "$(stamp) done" | tee -a "$raw/timing.txt"
