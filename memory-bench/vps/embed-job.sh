#!/bin/bash
# The LongMemEval-S embedding job (#289 confirmation, C5 #266) on one Hetzner bench box.
#
#   embed-job.sh manifest                  local: job manifest (digests + locators, no texts) in $OUT/manifest
#   embed-job.sh local <manifest> <dir> <count> [workers]   local: embed <count> rows (seed 0 order)
#   embed-job.sh compare <a.vec> <b.vec>   byte-identity of the vectors two caches share
#   embed-job.sh keys <a.vec> <out.tsv>    the digests a cache holds, as a manifest
#   embed-job.sh bundle                    installDist + payload tar (explicit members) + SHA256SUMS
#   embed-job.sh audit                     Hetzner inventory: servers, firewalls, volumes, IPs, snapshots
#   embed-job.sh create <name> <delete-by> firewall TCP/22 from this operator's /32, then the server
#   embed-job.sh push <name>               payload to /root/work (sha-checked, --no-same-owner), JDK
#   embed-job.sh run <name> <script>       starts a remote script from the payload under nohup
#   embed-job.sh fetch <name> <dest>       copies /root/work/out back
#   embed-job.sh delete <name>             deletes the server (identity-guarded) and its firewall
#
# Texts are never shipped as a list: the box rebuilds them from the dataset files with the same
# code the sweeps run (EmbedJob), and refuses a manifest digest it cannot rebuild.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
projects=${PROJECTS_DIR:-$(cd "$repo/.." && pwd)}
[[ -d $projects/memory-datasets ]] || { echo "set PROJECTS_DIR to java-ai/projects"; exit 2; }
OUT=${OUT:?set OUT to a scratch directory}
DATA=$projects/memory-datasets/cache
LME=$DATA/longmemeval-s.json
LME_SHA=d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442
DERIVED=$DATA/c3c5-2026-11-08/longmemeval-s.jsonl
DERIVED_SHA=df66d26280c39e61e9a471bc8c3ae48cd779805afa789c6979d830a570421f59
EMB=$projects/memory-datasets/embeddings
GEMMA_VEC=8abc2805873cd76c6771768874f08411.vec
HELD=("$EMB/q184-2026-11-05/gemma-300m/none/longmemeval/$GEMMA_VEC"
      "$EMB/c3c5-2026-11-08/longmemeval-s/$GEMMA_VEC" "$EMB/$GEMMA_VEC")
# Temurin 25.0.3+9, the laptop's JDK, so the box differs from it in hardware only.
JDK_URL='https://api.adoptium.net/v3/binary/version/jdk-25.0.3%2B9/linux/x64/jdk/hotspot/normal/eclipse'
TYPE=${BENCH_BOX_TYPE:-ccx33}
LOCATION=${BENCH_BOX_LOCATION:-fsn1}
PROTECTED_ID=147840357
SSH_OPTS=(-o StrictHostKeyChecking=accept-new -o ConnectTimeout=10 -o ServerAliveInterval=30)

hc() { # hcloud with the token from projects/.env, for this process only; never printed
  HCLOUD_TOKEN=$(grep '^HETZNER_TOKEN=' "$projects/.env" | cut -d= -f2-) hcloud "$@"
}
gradle_job() { "$repo/gradlew" -p "$repo" :memory-bench:embedJob -PreleasedArtifactsOnly=true -q --console=plain "$@"; }
guard() { # <name> -> id, refusing anything that is not ours
  local id; id=$(hc server describe "$1" -o format='{{.ID}}') || { echo "no such server $1"; exit 3; }
  [[ $id == "$PROTECTED_ID" ]] && { echo "refusing to touch $PROTECTED_ID"; exit 3; }
  hc server describe "$1" -o format='{{.Labels}}' | grep -q "memory-bench" || { echo "$1 is not ours"; exit 3; }
  echo "$id"
}
ip_of() { hc server ip "$1"; }

case ${1:-} in
  manifest)
    gradle_job --args="manifest $LME $DERIVED $OUT/manifest ${HELD[*]}"
    ;;
  local)
    manifest=$2 dir=$3 count=$4 workers=${5:-2}
    mkdir -p "$dir"
    gradle_job -Dembedjob.workers="$workers" -Dembedjob.count="$count" \
      --args="embed $LME $DERIVED $manifest $dir $dir/timing.tsv"
    ;;
  compare) gradle_job --args="compare $2 $3" ;;
  keys) gradle_job --args="keys $2 $3" ;;
  bundle)
    [[ $(shasum -a 256 "$LME" | cut -d' ' -f1) == "$LME_SHA" ]] || { echo "longmemeval-s.json sha mismatch"; exit 4; }
    [[ $(shasum -a 256 "$DERIVED" | cut -d' ' -f1) == "$DERIVED_SHA" ]] || { echo "derived jsonl sha mismatch"; exit 4; }
    "$repo/gradlew" -p "$repo" :memory-bench:installDist -PreleasedArtifactsOnly=true -q --console=plain
    stage=$OUT/payload; rm -rf "$stage"; mkdir -p "$stage/data"
    cp -R "$repo/memory-bench/build/install/memory-bench" "$stage/app"
    cp "$here/embed-pilot-remote.sh" "$here/embed-full-remote.sh" "$stage/"
    cp "$OUT/manifest/manifest.tsv" "$OUT/manifest/check-held.tsv" "$stage/data/"
    gzip -c "$LME" > "$stage/data/longmemeval-s.json.gz"
    gzip -c "$DERIVED" > "$stage/data/longmemeval-s.jsonl.gz"
    printf '%s  %s\n' "$LME_SHA" longmemeval-s.json "$DERIVED_SHA" longmemeval-s.jsonl > "$stage/data/DATA-SHA256SUMS"
    printf 'commit=%s\ndirty=%s\nbuilt=%s\n' "$(git -C "$repo" rev-parse --short HEAD)" \
      "$(git -C "$repo" status --porcelain --untracked-files=no | wc -l | tr -d ' ')" "$(date -u +%FT%TZ)" > "$stage/BUILD"
    # Explicit members, so the archive carries no ./ entry (never-untar-into-root).
    tar -czf "$OUT/payload.tgz" -C "$stage" app data embed-pilot-remote.sh embed-full-remote.sh BUILD
    (cd "$OUT" && shasum -a 256 payload.tgz > payload.tgz.sha256 && cat payload.tgz.sha256)
    ls -la "$OUT/payload.tgz"
    ;;
  audit)
    for what in server firewall volume primary-ip floating-ip; do
      echo "--- $what"; hc "$what" list
    done
    echo "--- snapshots"; hc image list --type snapshot
    ;;
  wait-slot) # <server id> <max minutes>: returns once that (other) server is gone
    for _ in $(seq 1 "$3"); do
      if ! hc server list -o noheader -o columns=id | grep -qx "$2"; then echo "slot free $(date -u +%FT%TZ)"; exit 0; fi
      sleep 60
    done
    echo "still held after $3 min $(date -u +%FT%TZ)"; exit 1
    ;;
  create)
    name=$2 deadline=$3
    me=$(curl -s -m 10 https://api.ipify.org); [[ $me =~ ^[0-9.]+$ ]] || { echo "no operator ip"; exit 5; }
    hc firewall create --name "$name-fw" --label purpose=memory-bench --label "delete-by=$deadline" >/dev/null
    hc firewall add-rule "$name-fw" --direction in --protocol tcp --port 22 --source-ips "$me/32" >/dev/null
    hc server create --name "$name" --type "$TYPE" --location "$LOCATION" --image ubuntu-24.04 \
      --ssh-key vectors-bench-v2 --firewall "$name-fw" \
      --label purpose=memory-bench --label "delete-by=$deadline"
    echo "id=$(hc server describe "$name" -o format='{{.ID}}') ip=$(ip_of "$name") firewall=$(hc firewall describe "$name-fw" -o format='{{.ID}}')"
    ;;
  push)
    name=$2; guard "$name" >/dev/null; ip=$(ip_of "$name")
    ssh-keygen -R "$ip" >/dev/null 2>&1 || true
    for _ in $(seq 1 30); do ssh "${SSH_OPTS[@]}" root@"$ip" true 2>/dev/null && break; sleep 5; done
    scp "${SSH_OPTS[@]}" -q "$OUT/payload.tgz" "$OUT/payload.tgz.sha256" root@"$ip":/root/
    ssh "${SSH_OPTS[@]}" root@"$ip" "set -e; cd /root && sha256sum -c payload.tgz.sha256
      mkdir -p /root/work && tar --no-same-owner -xzf payload.tgz -C /root/work
      cd /root/work/data && gunzip -f longmemeval-s.json.gz longmemeval-s.jsonl.gz && sha256sum -c DATA-SHA256SUMS
      mkdir -p /opt/jdk && curl -sSL '$JDK_URL' | tar --no-same-owner -xz -C /opt/jdk --strip-components=1
      /opt/jdk/bin/java -version 2>&1 | head -2; nproc; free -g | head -2"
    ;;
  run)
    name=$2 script=$3; guard "$name" >/dev/null; ip=$(ip_of "$name")
    ssh "${SSH_OPTS[@]}" root@"$ip" "cd /root/work && nohup bash $script > /root/work/run.log 2>&1 < /dev/null & echo started"
    ;;
  start-full) # <name> <seed.vec>: seed out/full with already-embedded vectors, start the systemd job
    name=$2 seed=$3; guard "$name" >/dev/null; ip=$(ip_of "$name")
    ssh "${SSH_OPTS[@]}" root@"$ip" 'mkdir -p /root/work/out/full; test ! -e /root/work/out/full/8abc2805873cd76c6771768874f08411.vec' \
      || { echo "out/full already has a cache; refusing to overwrite"; exit 6; }
    scp "${SSH_OPTS[@]}" -q "$seed" root@"$ip":/root/work/out/full/8abc2805873cd76c6771768874f08411.vec
    ssh "${SSH_OPTS[@]}" root@"$ip" "set -e; printf '%s  %s\n' $(shasum -a 256 "$seed" | cut -d' ' -f1) \
        /root/work/out/full/8abc2805873cd76c6771768874f08411.vec | sha256sum -c
      cat > /etc/systemd/system/embed-job.service <<'UNIT'
[Unit]
Description=LongMemEval-S embedding job
StartLimitIntervalSec=3600
StartLimitBurst=5
[Service]
Type=simple
WorkingDirectory=/root/work
Environment=SPLIT=${SPLIT:-4x2}
ExecStart=/bin/bash /root/work/embed-full-remote.sh
Restart=on-failure
RestartSec=60
[Install]
WantedBy=multi-user.target
UNIT
      systemctl daemon-reload && systemctl enable --now embed-job && sleep 5 && systemctl is-active embed-job"
    ;;
  monitor) # <name> <deadline-epoch>: stage a self-contained kit in $KIT and start the detached watcher
    name=$2 deadline=$3; id=$(guard "$name"); ip=$(ip_of "$name")
    KIT=${KIT:?set KIT to a directory outside any worktree}
    mkdir -p "$KIT"; rm -rf "$KIT/app"
    cp -R "$repo/memory-bench/build/install/memory-bench" "$KIT/app"
    cp "$here/embed-job-monitor.sh" "$KIT/"
    printf 'NAME=%s\nID=%s\nIP=%s\nDEADLINE_EPOCH=%s\nPROJECTS=%s\nJAVA=%s\nPOLL=%s\n' "$name" "$id" "$ip" \
      "$deadline" "$projects" "$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.home = //p')/bin/java" \
      "${POLL:-1800}" > "$KIT/monitor.env"
    grep -q '^JAVA=/.*/bin/java$' "$KIT/monitor.env" && "$(sed -n 's/^JAVA=//p' "$KIT/monitor.env")" -version 2>&1 | head -1 \
      || { echo "no java for the monitor"; exit 7; }
    nohup caffeinate -i /bin/bash "$KIT/embed-job-monitor.sh" > "$KIT/monitor.out" 2>&1 < /dev/null &
    pid=$!; disown "$pid" 2>/dev/null || true
    echo "$pid" > "$KIT/monitor.pid"; echo "monitor pid $pid, log $KIT/monitor.log"
    ;;
  fetch)
    name=$2 dest=$3; guard "$name" >/dev/null; ip=$(ip_of "$name")
    mkdir -p "$dest"; scp "${SSH_OPTS[@]}" -q -r root@"$ip":/root/work/out root@"$ip":/root/work/run.log "$dest/"
    ;;
  delete)
    name=$2; id=$(guard "$name")
    echo "deleting server $name id $id"; hc server delete "$id"
    for _ in $(seq 1 12); do hc firewall delete "$name-fw" 2>/dev/null && { echo "firewall deleted"; break; }; sleep 10; done
    ;;
  *) sed -n '2,15p' "$0"; exit 2 ;;
esac
