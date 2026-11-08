#!/bin/zsh
# Benchmark-box lifecycle for memory-server runs on Hetzner Cloud.
#
# Discipline (established across the 2026-09 campaigns, non-negotiable):
#   - ephemeral boxes only: cpx51, Ashburn (public research data only on shared boxes)
#   - DELETE when done, never stop; a deletion deadline label rides on every box
#   - the persistent host vectors-bench (id 147840357) is NEVER touched by this script
#   - no secrets leave this machine: the OpenAI key stays local, the harness drives the
#     remote server through an SSH tunnel
#
# Usage:
#   ./bench-box.sh create <name> [deadline-utc]   # provision + deploy + start server
#   ./bench-box.sh tunnel <name>                  # local :8080 -> box :8080 (runs until Ctrl-C)
#   ./bench-box.sh key <name>                     # install the OpenAI key (scoped exception)
#   ./bench-box.sh deploy <name>                  # rebuild + push the jar to an existing box
#   ./bench-box.sh verify <name>                  # what jar is on it, and what the server says
#   ./bench-box.sh delete <name>                  # DELETE the box (guarded)
#   ./bench-box.sh list                           # what exists, with labels

set -euo pipefail

# The checkout this script lives in (memory-bench/vps/bench-box.sh), and the operator's secrets
# file beside it (projects/.env), overridable. No home-directory path is written here (#197).
REPO=${0:A:h:h:h}
ENV_FILE=${BENCH_ENV_FILE:-${REPO:h}/.env}

# hcloud auth: token read locally from $ENV_FILE, exported for this process only.
if [[ -z "${HCLOUD_TOKEN:-}" ]]; then
  export HCLOUD_TOKEN=$(grep '^HETZNER_TOKEN=' "$ENV_FILE" | cut -d= -f2-)
fi

PROTECTED_ID=147840357
LABEL="purpose=memory-bench"
# Overridable so a compute-bound arm can be given a dedicated box without editing this file.
# Measured 2026-09-13: two servers on one cpx51 (16 SHARED cores) saturated at 1584% CPU in the
# gemma embedder with 24 gguf threads oversubscribed across 16 cores -- the spin-wait pathology
# this project has already paid for once. Dedicated cores are the fix; more workers are not.
TYPE=${BENCH_BOX_TYPE:-cpx51}
LOCATION=${BENCH_BOX_LOCATION:-ash}
IMAGE=ubuntu-24.04

die() { echo "ERROR: $1" >&2; exit 1; }

guard() {
  local name=$1
  local id
  id=$(hcloud server describe "$name" -o format='{{.ID}}' 2>/dev/null) || die "no such box: $name"
  [[ "$id" == "$PROTECTED_ID" ]] && die "refusing to touch vectors-bench ($PROTECTED_ID)"
  hcloud server describe "$name" -o format='{{.Labels}}' | grep -q "memory-bench" \
    || die "$name lacks the $LABEL label — not one of ours, refusing"
  echo "$id"
}

case "${1:-}" in
  create)
    name=${2:?usage: create <name> [deadline-utc]}
    deadline=${3:-$(date -u -v+12H "+%Y-%m-%dT%H-%M-%SZ" 2>/dev/null || date -u -d "+12 hours" "+%Y-%m-%dT%H-%M-%SZ")}
    echo "building bootJar..."
    (cd "$REPO" && ./gradlew :memory-server:bootJar -q --console=plain)
    jar=$(ls -t "$REPO"/memory-server/build/libs/memory-server-*.jar | grep -v -- '-plain\.jar$' | head -1)
    [[ -s "$jar" ]] || die "no bootJar found"
    # The thin -plain jar sorts beside the real one and is a few tens of KB of nothing; picking it
    # yields a server that will not start. Excluded above rather than left to timestamps.
    echo "creating $name ($TYPE, $LOCATION, delete-by $deadline)..."
    hcloud server create --name "$name" --type $TYPE --location $LOCATION --image $IMAGE \
      --label "$LABEL" --label "delete-by=$deadline" \
      --ssh-key vectors-bench-v2
    ip=$(hcloud server ip "$name")
    # Ephemeral fleets recycle IPs; a stale host key would abort the deploy.
    ssh-keygen -R "$ip" >/dev/null 2>&1 || true
    echo "waiting for ssh at $ip..."
    for i in {1..30}; do ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=5 root@"$ip" true 2>/dev/null && break; sleep 5; done
    echo "installing JDK 25 + deploying..."
    ssh root@"$ip" 'apt-get -qq update && apt-get -qq install -y openjdk-25-jre-headless >/dev/null 2>&1 || (wget -qO- https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jre/hotspot/normal/eclipse | tar xz -C /opt && ln -sf /opt/jdk*/bin/java /usr/local/bin/java); java --version'
    scp -q "$jar" root@"$ip":/root/memory-server.jar
    # Pool x gguf-threads must not exceed the PHYSICAL cores: 5 instances x 12 default threads
    # thrashed a 16-vCPU box into hour-long orphan queues, and sizing against a laptop's 12
    # hyperthreads (6 physical) drove load to 47 and stores to 79s (both measured 2026-09-03).
    # 5 x 3 = 15 fits this box's 16 vCPUs; on the 6-core workstation it's 2 x 5.
    ssh root@"$ip" 'nohup java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx12g \
        -Dvectors.gguf.threads=3 -DMEMORY_EMBEDDER=gemma -DMEMORY_EMBEDDER_WORKERS=5 \
        -jar /root/memory-server.jar > /root/server.log 2>&1 & sleep 2; tail -2 /root/server.log'
    echo "waiting for health..."
    # The readiness probe is the one path open without the API token (#187); -f fails until 200.
    for i in {1..60}; do
      ssh root@"$ip" 'curl -sf -m 2 http://localhost:8080/actuator/health/readiness >/dev/null' && {
        echo "UP: $name ($ip); API token at root@$ip:/root/.memory/token (MEMORY_TOKEN_FILE for the harness)"
        exit 0
      }
      sleep 5
    done
    die "server did not come up; inspect: ssh root@$ip tail /root/server.log"
    ;;
  deploy)
    # The gap that cost a five-hour run: a box created days earlier kept serving its original jar
    # while an arm was flipped on with a property that jar had never heard of. Reusing a box is
    # fine; reusing its artifact silently is not.
    name=${2:?usage: deploy <name>}
    id=$(guard "$name")
    echo "building bootJar..."
    (cd "$REPO" && ./gradlew :memory-server:bootJar -q --console=plain)
    jar=$(ls -t "$REPO"/memory-server/build/libs/memory-server-*.jar | grep -v -- '-plain\.jar$' | head -1)
    [[ -s "$jar" ]] || die "no bootJar found"
    ip=$(hcloud server ip "$name")
    sum=$(shasum -a 256 "$jar" | cut -d" " -f1)
    commit=$(cd "$REPO" && git rev-parse --short HEAD 2>/dev/null || echo unknown)
    echo "deploying $(basename "$jar") sha256=${sum:0:12} commit=$commit -> $name ($ip)"
    scp -q "$jar" root@"$ip":/root/memory-server.jar
    # A manifest beside the jar, so any result can be traced to the artifact that produced it
    # instead of to whatever was on the box at the time.
    ssh root@"$ip" "printf '%s\n' 'sha256=$sum' 'commit=$commit' 'deployed=$(date -u +%FT%TZ)' \
      > /root/deployed.txt; cat /root/deployed.txt"
    echo "NOTE: restart the server for this to take effect."
    ;;

  verify)
    # Cheap enough to run before every arm. The check that was never made.
    name=${2:?usage: verify <name>}
    guard "$name" >/dev/null
    ip=$(hcloud server ip "$name")
    echo "--- deployed artifact:"
    ssh root@"$ip" 'cat /root/deployed.txt 2>/dev/null || echo "NO MANIFEST — jar provenance unknown"'
    echo "--- server reports:"
    # With the API token the server generated (#187), sent from a header file, never an argument.
    ssh root@"$ip" 'umask 077; printf "Authorization: Bearer %s\n" "$(cat /root/.memory/token 2>/dev/null)" > /root/memory-auth.header
      curl -s -m 10 -H @/root/memory-auth.header http://localhost:8080/api/v1/config || echo "no /config endpoint — build predates configuration reporting"'
    ;;

  tunnel)
    name=${2:?usage: tunnel <name> [local-port]}
    local_port=${3:-8080}
    guard "$name" >/dev/null
    ip=$(hcloud server ip "$name")
    echo "tunnel: localhost:$local_port -> $name:8080 (Ctrl-C to close)"
    echo "the server requires its API token (#187): copy root@$ip:/root/.memory/token and point"
    echo "MEMORY_TOKEN_FILE at the copy for a local harness"
    ssh -N -L "$local_port":localhost:8080 root@"$ip"
    ;;
  key)
    # Scoped exception, user-authorized 2026-09-03: the OpenAI key may live on ephemeral bench
    # boxes (0600, sourced by the start script, dies with the box). Never in args or logs.
    name=${2:?usage: key <name>}
    guard "$name" >/dev/null
    ip=$(hcloud server ip "$name")
    grep '^OPENAI_API_KEY=' "$ENV_FILE" | cut -d= -f2- | \
      ssh root@"$ip" 'umask 077; cat > /root/.openai_key; chmod 600 /root/.openai_key; echo key installed'
    ;;
  delete)
    name=${2:?usage: delete <name>}
    id=$(guard "$name")
    echo "DELETING $name (id $id) — delete, not stop, per runbook"
    hcloud server delete "$name"
    ;;
  list)
    hcloud server list -o columns=id,name,type,status,labels
    ;;
  *)
    die "usage: $0 create|deploy|verify|tunnel|key|delete|list ..."
    ;;
esac
