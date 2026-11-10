#!/bin/bash
# Runs ON the bench box from /root/work (embed-job.sh run <name> embed-pilot-remote.sh).
#
# The pilot: a seeded random sample of the job manifest, embedded under several worker x thread
# splits of the box's vCPUs, PILOT_MINUTES of timed embedding each, every split on a disjoint slice
# of the same shuffled order. After each split, the 64 already-cached texts in check-held.tsv are
# re-embedded under the same split, for the byte-identity check against the laptop caches.
#
# Every split writes out/<split>/ (cache file, timing.tsv, log); out/loadavg.tsv samples the load
# every 10 s, so a split whose threads did not take effect shows it.
set -uo pipefail
cd /root/work
SPLITS=${SPLITS:-"8x1 4x2 2x4"}
PILOT_MINUTES=${PILOT_MINUTES:-5}
CAPPED=${CAPPED:-4x2}
SEED=${SEED:-20261110}
SLICE=${SLICE:-20000}
JAVA=/opt/jdk/bin/java
mkdir -p out
{ cat BUILD; echo "host=$(hostname)"; nproc; lscpu; free -g; $JAVA -version 2>&1; } > out/machine.txt
(while true; do echo "$(date -u +%FT%TZ) $(cut -d' ' -f1-3 /proc/loadavg)"; sleep 10; done) > out/loadavg.tsv &
sampler=$!

job() { # <workers> <threads> <outdir> <manifest> <extra -D...> : one EmbedJob embed run
  local w=$1 t=$2 dir=$3 manifest=$4; shift 4
  mkdir -p "$dir"
  $JAVA --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx20g \
    -Dvectors.gguf.threads="$t" -Dmodels.native.kernels.threads="$t" -Dmodels.encoder.threads="$t" \
    -Dembedjob.workers="$w" "$@" -cp 'app/lib/*' com.integrallis.memory.bench.EmbedJob embed \
    data/longmemeval-s.json data/longmemeval-s.jsonl "$manifest" "$dir" "$dir/timing.tsv" \
    2>&1 | grep -v '^WARNING' > "$dir/log"
  local rc=${PIPESTATUS[0]}
  echo "$(date -u +%FT%TZ) $dir rc=$rc"
  return "$rc"
}

echo "$(date -u +%FT%TZ) warm-up: model download and first open"
job 1 4 out/warm data/check-held.tsv -Dembedjob.count=1 || { kill $sampler; exit 1; }
i=0
for split in $SPLITS; do
  w=${split%x*} t=${split#*x}
  echo "$(date -u +%FT%TZ) split $split start"
  job "$w" "$t" "out/pilot-$split" data/manifest.tsv -Dembedjob.seed="$SEED" \
    -Dembedjob.skip=$((i * SLICE)) -Dembedjob.count="$SLICE" -Dembedjob.minutes="$PILOT_MINUTES"
  job "$w" "$t" "out/held-$split" data/check-held.tsv
  i=$((i + 1))
done
# The embedder is vectors-core's Panama path, whose vector width follows the CPU (256 bits on the
# AVX2 laptop). If the box offers 512, summation order can differ; this run caps it at the laptop's
# width so the identity check can tell a width effect from anything else.
job "${CAPPED%x*}" "${CAPPED#*x}" "out/held-$CAPPED-maxbits256" data/check-held.tsv -Dvectors.maxBits=256
kill $sampler
echo "$(date -u +%FT%TZ) PILOT DONE"
