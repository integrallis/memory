#!/usr/bin/env bash
# #339 vector commit cadence: staged runner. Protocol: README.md in this directory.
#
#   ./run.sh before      # every cell on the checked-out commit -> raw/before/<cell>/
#   ./run.sh after       # refuses until raw/before is complete -> raw/after/<cell>/
#   ./run.sh summarize   # refuses until both arms are complete -> results.md, summary.json
#
# Environment:
#   WORK      scratch for the collections, never in the repo (default: $TMPDIR/vector-commit-cadence)
#   DATASETS  memory-datasets checkout          (default: beside the main checkout)
#   RESEARCH  memory-research checkout          (default: beside the main checkout)
#   LME_S     longmemeval_s_cleaned.json        (default: $RESEARCH/mem0-calibration-work/data/...)
#   RAW_NAME  raw directory under this one        (default: raw; the 2026-11-09 re-measurement on
#             the linearized branch used raw-r2, so the first run's raw data is never overwritten)
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(git -C "$here" rev-parse --show-toplevel)"
# The main checkout, so a git worktree finds the sibling dataset checkouts too.
main_repo="$(dirname "$(git -C "$here" rev-parse --path-format=absolute --git-common-dir)")"
WORK="${WORK:-${TMPDIR:-/tmp}/vector-commit-cadence}"
DATASETS="${DATASETS:-$(dirname "$main_repo")/memory-datasets}"
RESEARCH="${RESEARCH:-$(dirname "$main_repo")/memory-research}"
LME_S="${LME_S:-$RESEARCH/mem0-calibration-work/data/longmemeval_s_cleaned.json}"
RAW_NAME="${RAW_NAME:-raw}"
raw="$here/$RAW_NAME"

CELLS="longmemeval-s:1000:write longmemeval-s:1000:recall longmemeval-s:10000:write longmemeval-s:10000:recall hotpotqa:1000:write hotpotqa:1000:recall hotpotqa:9500:write hotpotqa:9500:recall"

die() { echo "REFUSED: $*" >&2; exit 2; }

cell_dir() { echo "$1" | tr ':' '-'; }

complete() {
  local arm="$1"
  for cell in $CELLS; do
    [ -f "$raw/$arm/$(cell_dir "$cell")/run.json" ] || return 1
  done
}

machine() {
  local out="$1"
  {
    echo "commit $(git -C "$repo" rev-parse HEAD)"
    echo "dirty $(git -C "$repo" status --porcelain -- ':!benchmark-results' | wc -l | tr -d ' ')"
    uname -a
    sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo || true
    java -version 2>&1 | head -1
    grep -E '^(vectors|models|modeljars)Version' "$repo/gradle.properties"
  } > "$out"
}

run_arm() {
  local arm="$1"
  mkdir -p "$raw/$arm"
  machine "$raw/$arm/machine.txt"
  for cell in $CELLS; do
    IFS=: read -r dataset records mix <<< "$cell"
    local out="$raw/$arm/$(cell_dir "$cell")"
    if [ -f "$out/run.json" ]; then
      echo "skip $cell (done)"
      continue
    fi
    mkdir -p "$out"
    (cd "$repo" && ./gradlew -q :memory-bench:vectorCommitCadence \
      -Dmemory.bench.dataset="$dataset" \
      -Dmemory.bench.dataset.longmemeval-s="$LME_S" \
      -Dmemory.bench.referenceRepos="$RESEARCH/reference_repos" \
      -Dmemory.bench.datasetCache="$DATASETS/cache" \
      -Dmemory.bench.embeddingCache="$DATASETS/embeddings" \
      -Dmemory.bench.cadence.records="$records" \
      -Dmemory.bench.cadence.mix="$mix" \
      -Dmemory.bench.cadence.ops=200 \
      -Dmemory.bench.cadence.seed=1 \
      -Dmemory.bench.cadence.k=10 \
      -Dmemory.bench.cadence.settleMillis=3000 \
      -Dmemory.bench.cadence.arm="$arm" \
      -Dmemory.bench.cadence.out="$out" \
      -Dmemory.bench.cadence.work="$WORK/$RAW_NAME-$arm-$(cell_dir "$cell")") > "$out/stdout.log" 2>&1 \
      || { echo "FAILED: $arm $cell (see $out/stdout.log)" >&2; exit 1; }
    # The log names model and Gradle caches under the home directory; committed text may not.
    python3 "$repo/memory-bench/harness/home_paths.py" scrub "$out/stdout.log" > /dev/null
    tail -1 "$out/stdout.log"
  done
}

case "${1:-}" in
  before) run_arm before ;;
  after)
    complete before || die "$RAW_NAME/before is incomplete; run ./run.sh before first"
    run_arm after ;;
  summarize)
    complete before || die "$RAW_NAME/before is incomplete"
    complete after || die "$RAW_NAME/after is incomplete"
    python3 "$here/summarize.py" --raw "$RAW_NAME" ;;
  *) echo "usage: $0 before|after|summarize" >&2; exit 2 ;;
esac
