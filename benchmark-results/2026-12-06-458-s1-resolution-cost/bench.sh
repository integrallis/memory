#!/usr/bin/env bash
# Runs on the box: installs JDK 25 and wrk, builds the bootJar, runs the A/A pair then the
# interleaved arms (README.md), writing every wrk output and server log to raw/.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
RAW="$HERE/raw"
WARM="${WARM:-30s}"; MEASURE="${MEASURE:-60s}"
SEQUENCE="${SEQUENCE:-aa1:token aa2:token f1:token f2:principals f3:token f4:principals f5:token f6:principals f7:token f8:principals}"
DEADLINE=$(( $(date +%s) + 3600 ))
mkdir -p "$RAW"

if [[ ! -x /opt/jdk/bin/java ]]; then
  apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq wrk python3 curl >/dev/null
  mkdir -p /opt/jdk
  curl -fsSL "https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jdk/hotspot/normal/eclipse" \
    | tar -xz -C /opt/jdk --strip-components=1
fi
export JAVA_HOME=/opt/jdk PATH=/opt/jdk/bin:$PATH
# wrk --version exits 1 after printing its version, so its status is not checked.
{ uname -srm; lscpu | grep -E 'Model name|^CPU\(s\)|Thread|Core'; java -version 2>&1; { wrk --version 2>&1 || true; } | head -1; } > "$RAW/machine.txt"

(cd "$ROOT" && ./gradlew :memory-server:bootJar -PreleasedArtifactsOnly=true --no-daemon -q) > "$RAW/build.log" 2>&1
JAR="$(ls "$ROOT"/memory-server/build/libs/*.jar | grep -v plain | head -1)"
sha256sum "$JAR" | awk '{print $1}' > "$RAW/bootjar.sha256"

# Credentials, drawn for this run and never written to raw/.
WORK="$(mktemp -d)"
TOKEN="$(python3 -c 'import secrets;print(secrets.token_urlsafe(48)[:64])')"
ALICE="$(python3 - "$WORK/principals.json" <<'PY'
import hashlib, json, os, secrets, sys
entries = []
alice = None
for i in range(100):
    key = f"key{i:09d}"[:12]
    secret = secrets.token_urlsafe(32)
    ident = "alice" if i == 0 else f"user{i:03d}"
    entries.append({"keyId": key, "secretSha256": hashlib.sha256(secret.encode()).hexdigest(),
                    "id": ident, "type": "user", "tenants": ["acme"], "authorities": ["HUMAN"]})
    if i == 0:
        alice = f"mem_{key}_{secret}"
path = sys.argv[1]
fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, "w") as f:
    json.dump({"principals": entries}, f)
print(alice)
PY
)"
cp /dev/null "$RAW/sequence.txt"

PORT=18080
start_server() {
  local arm="$1" log="$2"
  local env=(MEMORY_BIND=127.0.0.1)
  if [[ "$arm" == token ]]; then env+=(MEMORY_AUTH=token "MEMORY_TOKEN=$TOKEN")
  else env+=(MEMORY_AUTH=principals "MEMORY_PRINCIPALS_FILE=$WORK/principals.json"); fi
  env -u MEMORY_DATA_DIR "${env[@]}" taskset -c 0-3 java --add-modules=jdk.incubator.vector \
    --enable-native-access=ALL-UNNAMED -jar "$JAR" --server.port=$PORT > "$log" 2>&1 &
  SERVER=$!
  for _ in $(seq 1 240); do
    if curl -fs -o /dev/null "http://127.0.0.1:$PORT/actuator/health/readiness"; then return 0; fi
    kill -0 "$SERVER" 2>/dev/null || { echo "server exited" >&2; return 1; }
    sleep 0.5
  done
  echo "server not ready" >&2; return 1
}

for step in $SEQUENCE; do
  fork="${step%%:*}"; arm="${step##*:}"
  if (( $(date +%s) > DEADLINE )); then echo "stop rule: 60 min reached before $fork" | tee -a "$RAW/sequence.txt"; break; fi
  if [[ "$arm" == token ]]; then AUTH="Bearer $TOKEN"; else AUTH="Bearer $ALICE"; fi
  start_server "$arm" "$RAW/$fork-$arm-server.log"
  # The bearer value must be accepted before anything is measured.
  code=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: $AUTH" "http://127.0.0.1:$PORT/api/v1/whoami")
  echo "$fork $arm start=$(date -u +%FT%TZ) whoami=$code" >> "$RAW/sequence.txt"
  if [[ "$code" != 200 ]]; then
    echo "void: $fork $arm whoami answered $code" >> "$RAW/sequence.txt"
    kill "$SERVER"; exit 1
  fi
  for workload in whoami records; do
    if [[ "$workload" == whoami ]]; then URL="http://127.0.0.1:$PORT/api/v1/whoami"
    else URL="http://127.0.0.1:$PORT/api/v1/records?userId=alice&namespace=acme"; fi
    taskset -c 4-7 wrk -t4 -c32 -d"$WARM" --latency -H "Authorization: $AUTH" "$URL" > "$RAW/$fork-$arm-$workload-warmup.txt" 2>&1
    taskset -c 4-7 wrk -t4 -c32 -d"$MEASURE" --latency -H "Authorization: $AUTH" "$URL" > "$RAW/$fork-$arm-$workload.txt" 2>&1
  done
  kill "$SERVER"; wait "$SERVER" 2>/dev/null || true
  # The server log is kept without anything that could carry the token.
  grep -v -i "bearer\|mem_" "$RAW/$fork-$arm-server.log" > "$RAW/$fork-$arm-server.log.tmp" || true
  mv "$RAW/$fork-$arm-server.log.tmp" "$RAW/$fork-$arm-server.log"
done
rm -rf "$WORK"
echo "done $(date -u +%FT%TZ)" >> "$RAW/sequence.txt"
