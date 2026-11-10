#!/bin/bash
# Runs ON the bench box under systemd (embed-job.service, Restart=on-failure): the full job.
#
# Every manifest text, in manifest order, into out/full/, which starts seeded with the pilot's
# vectors so they are skipped. The cache appends and forces each 64-text chunk to disk, so a crash
# or reboot loses at most one chunk and a restart resumes from what is on disk. out/full/status is
# rewritten after every chunk (state, done, left, rate, eta_hours); on DONE the cache's sha256 is
# written beside it for the fetch to check.
set -uo pipefail
cd /root/work
SPLIT=${SPLIT:-4x2}
w=${SPLIT%x*} t=${SPLIT#*x}
dir=out/full
mkdir -p "$dir"
echo "$(date -u +%FT%TZ) start split $SPLIT" >> "$dir/service.log"
/opt/jdk/bin/java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx20g \
  -Dvectors.gguf.threads="$t" -Dmodels.native.kernels.threads="$t" -Dmodels.encoder.threads="$t" \
  -Dembedjob.workers="$w" -Dembedjob.status="$dir/status" \
  -cp 'app/lib/*' com.integrallis.memory.bench.EmbedJob embed \
  data/longmemeval-s.json data/longmemeval-s.jsonl data/manifest.tsv "$dir" "$dir/timing.tsv" \
  2>&1 | grep --line-buffered -v '^WARNING' >> "$dir/log"
rc=${PIPESTATUS[0]}
echo "$(date -u +%FT%TZ) java rc=$rc" >> "$dir/service.log"
if [[ $rc -eq 0 ]] && grep -q '^state=DONE' "$dir/status"; then
  (cd "$dir" && sha256sum 8abc2805873cd76c6771768874f08411.vec > cache.sha256)
fi
exit "$rc"
