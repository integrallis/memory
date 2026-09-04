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
#   ./bench-box.sh delete <name>                  # DELETE the box (guarded)
#   ./bench-box.sh list                           # what exists, with labels

set -euo pipefail

# hcloud auth: token read locally from projects/.env, exported for this process only.
if [[ -z "${HCLOUD_TOKEN:-}" ]]; then
  export HCLOUD_TOKEN=$(grep '^HETZNER_TOKEN=' /Users/briansam-bodden/Code/java-ai/projects/.env | cut -d= -f2-)
fi

PROTECTED_ID=147840357
LABEL="purpose=memory-bench"
TYPE=cpx51
LOCATION=ash
IMAGE=ubuntu-24.04
REPO=/Users/briansam-bodden/Code/java-ai/projects/memory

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
    jar=$(ls -t "$REPO"/memory-server/build/libs/memory-server-*.jar | head -1)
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
    for i in {1..60}; do
      ssh root@"$ip" 'curl -s -m 2 http://localhost:8080/api/v1/memories/types >/dev/null' && { echo "UP: $name ($ip)"; exit 0; }
      sleep 5
    done
    die "server did not come up; inspect: ssh root@$ip tail /root/server.log"
    ;;
  tunnel)
    name=${2:?usage: tunnel <name> [local-port]}
    local_port=${3:-8080}
    guard "$name" >/dev/null
    ip=$(hcloud server ip "$name")
    echo "tunnel: localhost:$local_port -> $name:8080 (Ctrl-C to close)"
    ssh -N -L "$local_port":localhost:8080 root@"$ip"
    ;;
  key)
    # Scoped exception, user-authorized 2026-09-03: the OpenAI key may live on ephemeral bench
    # boxes (0600, sourced by the start script, dies with the box). Never in args or logs.
    name=${2:?usage: key <name>}
    guard "$name" >/dev/null
    ip=$(hcloud server ip "$name")
    grep '^OPENAI_API_KEY=' /Users/briansam-bodden/Code/java-ai/projects/.env | cut -d= -f2- | \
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
    die "usage: $0 create|tunnel|delete|list ..."
    ;;
esac
