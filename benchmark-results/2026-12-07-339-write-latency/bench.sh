#!/usr/bin/env bash
# #339 write latency, runs ON THE BOX from /root/work/bench339 (README.md). Installs Temurin 25,
# records the machine, then runs the interleaved one-fork JMH runs, writing raw/.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RAW="$HERE/raw"; DIST="$HERE/dist"; TMPD=/root/work/tmp
DEADLINE=$(( $(date +%s) + 210 * 60 ))
mkdir -p "$RAW" "$TMPD"
if [[ ! -x /opt/jdk/bin/java ]]; then
  mkdir -p /opt/jdk
  curl -fsSL "https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jdk/hotspot/normal/eclipse" \
    | tar -xz --no-same-owner -C /opt/jdk --strip-components=1
fi
export JAVA_HOME=/opt/jdk PATH=/opt/jdk/bin:$PATH
{
  echo "== uname"; uname -a
  echo "== lscpu"; lscpu
  echo "== meminfo"; cat /proc/meminfo
  echo "== lsblk"; lsblk -o NAME,SIZE,TYPE,ROTA,MODEL,MOUNTPOINT
  echo "== findmnt $TMPD"; findmnt -T "$TMPD"
  echo "== java"; java -version 2>&1
} > "$RAW/machine.txt"
cp "$DIST/commit" "$RAW/build.commit"; cp "$DIST/jars.sha256" "$RAW/jars.sha256"
(cd "$DIST" && sha256sum -c --quiet jars.sha256) || { echo "void: jar digests differ from build" | tee "$RAW/void.txt"; exit 1; }

FLAGS="--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED"
run() { # run <records> <arm> <round> <wi> <i>
  local n="$1" arm="$2" r="$3" wi="$4" i="$5" name="n$1-$2-r$3"
  if (( $(date +%s) > DEADLINE )); then echo "stop rule: skipped $name" | tee -a "$RAW/sequence.txt"; return 0; fi
  echo "$name start=$(date -u +%FT%TZ)" >> "$RAW/sequence.txt"
  java $FLAGS -Xms1g -Xmx1g -cp "$DIST/harness.jar:$DIST/$arm/lib/*" org.openjdk.jmh.Main \
    bench339.WriteLatencyBench -p records="$n" -f 1 -wi "$wi" -i "$i" -bs 1 \
    -jvmArgsAppend "$FLAGS -Xms4g -Xmx4g -Djava.io.tmpdir=$TMPD -Dbench339.sidecar=$RAW/$name.sidecar.jsonl" \
    -rf json -rff "$RAW/$name.json" > "$RAW/$name.log" 2>&1 \
    || { echo "void: $name exited $?" | tee -a "$RAW/sequence.txt"; return 1; }
  echo "$name end=$(date -u +%FT%TZ)" >> "$RAW/sequence.txt"
}
for r in 1 2 3 4 5; do
  if (( r % 2 )); then run 1000 main $r 100 1000; run 1000 logoff $r 100 1000
  else run 1000 logoff $r 100 1000; run 1000 main $r 100 1000; fi
done
for r in 1 2 3; do
  if (( r % 2 )); then run 10000 main $r 100 3000; run 10000 logoff $r 100 3000
  else run 10000 logoff $r 100 3000; run 10000 main $r 100 3000; fi
done
echo "done $(date -u +%FT%TZ)" >> "$RAW/sequence.txt"
