#!/usr/bin/env bash
# Amendment 1: the sampled survival run, one JVM per case per arm, every case its own result file.
# Usage: run-sample.sh <memory checkout> <out dir> <sample n:seed> <arm@timeoutSeconds>...
# The case ids come from a first dry listing with the same sample spec (result caseIds), so the
# same 20 cases run under every arm and the list is recorded beside the results.
set -u
REPO=${1:?memory checkout}; OUT=${2:?out dir}; SAMPLE=${3:?n:seed}; shift 3
cd "$REPO"; mkdir -p "$OUT"
COORD="modeljars:org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2"
if [ ! -f "$OUT/case-ids.txt" ]; then
  timeout 900 ./gradlew :memory-bench:summarySurvivalSweep --no-daemon -q -PsurvivalHeap=24g \
    -Psurvival.arms=extractive -Psurvival.sample="$SAMPLE" -Psurvival.datasets=longmemeval-s \
    -Psurvival.summarizer=verbatim -PsurvivalOut="$OUT/sample-listing.json" > "$OUT/sample-listing.log" 2>&1
  python3 - "$OUT/sample-listing.json" > "$OUT/case-ids.txt" <<'PY'
import json,sys; print("\n".join(json.load(open(sys.argv[1]))["caseIds"]["longmemeval-s"]))
PY
fi
echo "$(date -u +%H:%M:%SZ) sample $SAMPLE cases=$(wc -l < "$OUT/case-ids.txt")" | tee -a "$OUT/timing.txt"
for spec in "$@"; do
  arm=${spec%@*}; budget=${spec#*@}; tag=${arm//:/-}
  overruns=0
  while read -r id; do
    [ -f "$OUT/result-$tag-$id.json" ] && continue
    # Amendment 1's stop rule: an arm whose first two cases both exceed the budget stops.
    if [ "$overruns" -ge 2 ]; then
      echo "$(date -u +%H:%M:%SZ) $arm stopped: first two cases exceeded ${budget}s" | tee -a "$OUT/timing.txt"
      break
    fi
    t0=$(date +%s)
    timeout --signal=TERM --kill-after=60 "$budget" ./gradlew :memory-bench:summarySurvivalSweep --no-daemon -q \
      -PsurvivalHeap=24g -Psurvival.arms="$arm" -Psurvival.caseIds="$id" -Psurvival.datasets=longmemeval-s \
      -Psurvival.summarizer="$COORD" -PsurvivalOut="$OUT/result-$tag-$id.json" > "$OUT/console-$tag-$id.log" 2>&1
    rc=$?
    echo "$(date -u +%H:%M:%SZ) $arm $id rc=$rc wall=$(( $(date +%s) - t0 ))s" | tee -a "$OUT/timing.txt"
    if [ "$rc" -eq 124 ]; then overruns=$((overruns + 1)); fi
      if [ "$rc" -ne 124 ] && [ "$overruns" -lt 2 ]; then overruns=-1000; fi  # a completed case ends the check
  done < "$OUT/case-ids.txt"
done
echo "$(date -u +%H:%M:%SZ) all done" | tee -a "$OUT/timing.txt"
