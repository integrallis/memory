#!/bin/bash
# C3 (#281) and C5 (#266): published derivatives against raw turns at fixed reader-token budgets.
#
#   run-c3c5.sh prepare              derive the three haystack files outside the repository, check shas
#   run-c3c5.sh gate                 LongMemEval-S raw arm at k=5 against #184's gemma-300m rows
#   run-c3c5.sh arm <dataset> <arm>  one arm (both channels) on locomo | longmemeval-s | mab-cr
#
# Stages refuse to run before their prerequisite: gate needs prepare's log OK; an arm needs
# `summarize.py --gate` to pass. Every run writes raw/<dataset>/<arm>.log beside its TSVs; a log
# carries an OK banner only if the command's own exit status (PIPESTATUS) is 0 AND the sweep wrote
# its TSVs and its "Done." line.
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=${PROJECTS_DIR:-$(cd "$repo/.." && pwd)}; export PROJECTS_DIR=$projects
[[ -d $projects/memory-datasets/embeddings/q184-2026-11-05 && -f $projects/memory-datasets/cache/locomo10.json ]] \
  || { echo "no shared data under $projects: set PROJECTS_DIR to the java-ai/projects directory"; exit 2; }
DATA=$projects/memory-datasets/cache
DERIVED=$DATA/c3c5-2026-11-08
CACHE_ROOT=$projects/memory-datasets/embeddings/c3c5-2026-11-08
PY_MAB=$projects/memory-datasets/venv-mab/bin/python
BUDGETS=1000,4000,13600
CHANNELS=hybrid,lexical-only

# Frozen in the README before any run.
expected() {
  case $1 in
    locomo) echo 6733e0e36b81b1c67a16a7d746b71e58b929fc2bffdd025d9328795f9803dc7b ;;
    longmemeval-s) echo 3b2bb22e5d170fe64f5d8c9b8aa6c29b5ff0de81dc32973d0d27a43ed88b3346 ;;
    mab-cr) echo 71f3137c9e0957bc7b362aa857c2854dfa691efc6fd4a6dcf740d8f940f9b547 ;;
  esac
}

banner_ok() { [[ -f $1 ]] && grep -q "^=== .* OK: " "$1" && ! grep -q "ARM FAILED" "$1"; }
redact() { sed -u "s#$CACHE_ROOT#<cache>#g; s#$projects#<projects>#g"; }
header() { # <log> <what>
  echo "=== $(date -u +%FT%TZ) START: $2 ===" | redact | tee -a "$1"
  echo "host=$(hostname) cpu=$(sysctl -n machdep.cpu.brand_string) commit=$(git -C "$repo" rev-parse --short HEAD) dirty=$(git -C "$repo" status --porcelain --untracked-files=no | wc -l | tr -d ' ')" | tee -a "$1"
}
finish() { # <log> <status> <what>
  if [[ $2 -ne 0 ]]; then
    echo "=== $(date -u +%FT%TZ) FAILED rc=$2 ===" | tee -a "$1"
    echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$1"
    exit "$2"
  fi
  echo "=== $(date -u +%FT%TZ) OK: $3 ===" | tee -a "$1"
}

prepare() {
  local log=$here/raw/prepare.log
  if banner_ok "$log"; then echo "skip prepare: already OK"; return 0; fi
  : > "$log"; header "$log" prepare
  mkdir -p "$DERIVED"
  local status=0
  python3 "$repo/memory-bench/harness/derivative_keys.py" locomo "$DATA/locomo10.json" "$DERIVED/locomo.jsonl" 2>&1 | redact | tee -a "$log"
  rc=${PIPESTATUS[0]}; [[ $rc -ne 0 ]] && status=$rc
  python3 "$repo/memory-bench/harness/derivative_keys.py" longmemeval-s "$DATA/longmemeval-s.json" \
    "$DATA/longmemeval-index-expansion/merged_cache_turn-userfact_llama-3.1-8b-instruct_ICL.json" \
    "$DERIVED/longmemeval-s.jsonl" 125 2>&1 | redact | tee -a "$log"
  rc=${PIPESTATUS[0]}; [[ $rc -ne 0 ]] && status=$rc
  (cd "$repo/memory-bench/harness" && HF_DATASETS_OFFLINE=1 PYTHONWARNINGS=ignore "$PY_MAB" derivative_keys.py mab-cr "$DERIVED/mab-cr.jsonl") 2>&1 | redact | tee -a "$log"
  rc=${PIPESTATUS[0]}; [[ $rc -ne 0 ]] && status=$rc
  for name in locomo longmemeval-s mab-cr; do
    local got; got=$(shasum -a 256 "$DERIVED/$name.jsonl" | cut -d' ' -f1)
    if [[ $got != "$(expected "$name")" ]]; then
      echo "sha mismatch $name.jsonl: $got, expected $(expected "$name")" | tee -a "$log"; status=96
    else
      echo "sha ok $name.jsonl $got" | tee -a "$log"
    fi
  done
  finish "$log" "$status" prepare
}

sweep() { # <log> <outdir> <input> <cache> <arms> <extra -D...>
  local log=$1 outdir=$2 input=$3 cache=$4 arms=$5; shift 5
  mkdir -p "$outdir" "$cache"
  "$repo/gradlew" -p "$repo" :memory-bench:runDerivativeKeys --max-workers=2 -PreleasedArtifactsOnly=true -q \
    -Dmemory.bench.c3c5.input="$input" -Dmemory.bench.c3c5.arms="$arms" \
    -Dmemory.bench.c3c5.channels="$CHANNELS" -Dmemory.bench.c3c5.budgets="$BUDGETS" \
    -Dmemory.bench.c3c5.out="$outdir" -Dmemory.bench.model=gemma-300m -Dmemory.bench.embedWorkers=2 \
    -Dmemory.bench.embeddingCache="$cache" "$@" 2>&1 | grep --line-buffered -v "^WARNING" | redact | tee -a "$log"
  local status=${PIPESTATUS[0]}
  if [[ $status -eq 0 ]] && ! grep -q "^Done\.$" "$log"; then
    status=97; echo "no Done. line: the sweep measured nothing" | tee -a "$log"
  fi
  return "$status"
}

gate() {
  banner_ok "$here/raw/prepare.log" || { echo "refusing: raw/prepare.log has no OK banner"; exit 3; }
  local log=$here/raw/gate/longmemeval-s-raw-k5.log
  if banner_ok "$log"; then echo "skip gate run: already OK"; else
    mkdir -p "$here/raw/gate"; : > "$log"; header "$log" "gate longmemeval-s raw k=5"
    local cache=$CACHE_ROOT/longmemeval-s
    local q184=$projects/memory-datasets/embeddings/q184-2026-11-05/gemma-300m/none/longmemeval/8abc2805873cd76c6771768874f08411.vec
    if [[ ! -f $cache/8abc2805873cd76c6771768874f08411.vec ]]; then
      # An unmodified copy of #184's cache: that file is evidence beside #184 and is never written.
      mkdir -p "$cache"; cp "$q184" "$cache/"
    fi
    echo "seed cache sha256 $(shasum -a 256 "$q184" | cut -d' ' -f1) (q184 source)" | tee -a "$log"
    sweep "$log" "$here/raw/gate" "$DERIVED/longmemeval-s.jsonl" "$cache" raw -Dmemory.bench.c3c5.reproduceK=5
    finish "$log" $? "gate longmemeval-s raw k=5"
  fi
  "$PY_MAB" "$here/summarize.py" --gate
}

arm() { # <dataset> <arm>
  local dataset=$1 name=$2
  [[ -n $(expected "$dataset") ]] || { echo "unknown dataset $dataset"; exit 2; }
  "$PY_MAB" "$here/summarize.py" --gate > /dev/null || { echo "refusing: summarize.py --gate does not pass"; exit 3; }
  local file=${name/:/-}
  local log=$here/raw/$dataset/$file.log
  if banner_ok "$log"; then echo "skip $dataset $name: already OK"; return 0; fi
  mkdir -p "$here/raw/$dataset"; : > "$log"; header "$log" "$dataset $name"
  sweep "$log" "$here/raw/$dataset" "$DERIVED/$dataset.jsonl" "$CACHE_ROOT/$dataset" "$name"
  finish "$log" $? "$dataset $name"
}

case ${1:-} in
  prepare) prepare ;;
  gate) gate ;;
  arm) arm "$2" "$3" ;;
  *) sed -n '2,10p' "$0"; exit 2 ;;
esac
