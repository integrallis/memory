#!/usr/bin/env bash
# Smoke test for the memory-server image (#86). Local and CI run this same script.
#
# Starts the image with no API key in its environment, waits for /api/v1/config to answer 200
# (readiness by HTTP status, never by body), then asserts from the running server and process:
#   - /config reports the local-only profile: embedder=gemma, and facts, rerank, summarizer and
#     consolidation all false;
#   - /config's buildCommit equals the commit recorded in the image's revision label, which
#     build-image.sh read out of the jar;
#   - a store followed by a search returns the stored text;
#   - PID 1 is java with --add-modules=jdk.incubator.vector and --enable-native-access=ALL-UNNAMED
#     and no -XX:TieredStopAtLevel, and the JVM itself logged that the incubator module is in use.
#
# The first run downloads the embedder's weights (about 334 MB) into a named cache volume; later
# runs reuse it. Nothing is pushed and no hosted model is called.
#
# Usage: memory-server/docker/smoke-test.sh [image]     (default: memory-server:local)
# Env:   SMOKE_CACHE_VOLUME (default memory-server-smoke-modeljars), SMOKE_READY_TIMEOUT seconds
#        (default 1200, which covers the first download on a slow link).
set -euo pipefail

image="${1:-memory-server:local}"
volume="${SMOKE_CACHE_VOLUME:-memory-server-smoke-modeljars}"
timeout="${SMOKE_READY_TIMEOUT:-1200}"
name="memory-server-smoke-$$"

fail() {
  echo "SMOKE FAILED: $*" >&2
  echo "---- container log (tail) ----" >&2
  docker logs --tail 80 "$name" >&2 || true
  exit 1
}
cleanup() { docker rm -f "$name" > /dev/null 2>&1 || true; }
trap cleanup EXIT

expected_commit="$(docker image inspect "$image" \
  --format '{{index .Config.Labels "org.opencontainers.image.revision"}}')"
[ -n "$expected_commit" ] || fail "image $image has no org.opencontainers.image.revision label"

# --env is never given: docker run passes no host variable unless asked, so OPENAI_API_KEY is
# absent inside the container. Asserted below rather than assumed.
started=$(date +%s)
docker run --detach --name "$name" --publish 127.0.0.1::8080 \
  --volume "$volume:/var/cache/modeljars" "$image" > /dev/null
port="$(docker port "$name" 8080/tcp | head -n1 | sed 's/.*://')"
base="http://127.0.0.1:$port/api/v1"
echo "container $name on port $port, cache volume $volume"

if docker exec "$name" printenv OPENAI_API_KEY > /dev/null 2>&1; then
  fail "OPENAI_API_KEY is set inside the container"
fi

status=000
while :; do
  status="$(curl --silent --output /dev/null --write-out '%{http_code}' "$base/config" || true)"
  [ "$status" = "200" ] && break
  [ "$(docker inspect --format '{{.State.Running}}' "$name")" = "true" ] \
    || fail "container exited before /config answered"
  [ $(( $(date +%s) - started )) -lt "$timeout" ] \
    || fail "/config did not answer 200 within ${timeout}s (last status $status)"
  sleep 2
done
ready=$(date +%s)
echo "ready: /config answered 200 after $(( ready - started ))s"

config="$(curl --silent --fail "$base/config")"
CONFIG="$config" EXPECTED_COMMIT="$expected_commit" python3 - <<'PY' || fail "config assertions"
import json, os, sys
data = json.loads(os.environ["CONFIG"])["data"]
expected = {
    "embedder": "gemma",
    "facts": "false",
    "rerank": "false",
    "summarizer": "false",
    "consolidation": "false",
    "buildCommit": os.environ["EXPECTED_COMMIT"],
}
bad = {k: (v, data.get(k)) for k, v in expected.items() if data.get(k) != v}
for key in ("build", "buildCommit", "embedder", "embeddingRecipe", "facts", "rerank",
            "summarizer", "consolidation", "persistence", "index", "retrieval"):
    print(f"  {key}={data.get(key)}")
if bad:
    print("mismatched (expected, actual): " + repr(bad), file=sys.stderr)
    sys.exit(1)
PY

text="The container smoke test stored this sentence about a lighthouse keeper named Ada."
store_status="$(curl --silent --output /dev/null --write-out '%{http_code}' \
  -H 'Content-Type: application/json' -X POST "$base/memories" \
  -d "{\"text\":\"$text\",\"memoryType\":\"semantic\",\"userId\":\"smoke\",\"authority\":\"HUMAN\"}")"
case "$store_status" in 2??) ;; *) fail "store answered $store_status" ;; esac

search="$(curl --silent --fail -H 'Content-Type: application/json' -X POST \
  "$base/memories/search" -d '{"query":"Who keeps the lighthouse?","userId":"smoke","limit":5}')" \
  || fail "search request failed"
recalled=$(date +%s)
SEARCH="$search" TEXT="$text" python3 - <<'PY' || fail "search did not return the stored text"
import json, os, sys
hits = json.loads(os.environ["SEARCH"])["data"]
texts = [h.get("text") or h.get("content") for h in hits]
print(f"  search returned {len(hits)} hit(s)")
sys.exit(0 if os.environ["TEXT"] in texts else 1)
PY
echo "first recall: $(( recalled - started ))s after start"

cmdline="$(docker exec "$name" cat /proc/1/cmdline | tr '\0' ' ')"
echo "  pid 1: $cmdline"
case "$cmdline" in java\ *) ;; *) fail "pid 1 is not java" ;; esac
case "$cmdline" in *--add-modules=jdk.incubator.vector*) ;; *) fail "vector module flag missing" ;; esac
case "$cmdline" in *--enable-native-access=ALL-UNNAMED*) ;; *) fail "native access flag missing" ;; esac
case "$cmdline" in *TieredStopAtLevel*) fail "JIT is pinned at a tier (optimized launch)" ;; esac
# Read whole, then matched: `docker logs | grep -q` under pipefail fails when grep exits early.
logs="$(docker logs "$name" 2>&1)"
case "$logs" in *"Using incubator modules: jdk.incubator.vector"*) ;; *)
  fail "the JVM did not report the incubator vector module in use" ;;
esac
user="$(docker exec "$name" id -u)"
[ "$user" != "0" ] || fail "server runs as root"

echo "SMOKE PASSED: $image (commit $expected_commit)"
