#!/usr/bin/env bash
# Starts Qdrant, TEI (Qwen3-Embedding-0.6B) and mem0's server for the #81 calibration.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${MEM0_WORK:?}"
# mem0 extracts with the hosted model its config names, so starting it is a hosted call and is
# opted into by name (#255): MEM0_LLM=openai:<that model>, as a runner's --model would be.
config_llm=$(awk '/^llm:/{f=1} f && $1=="model:"{print $2; exit}' "$here/mem0-config.yaml")
[[ "${MEM0_LLM:-}" == "openai:$config_llm" ]] || {
  echo "mem0's extraction model is hosted ($config_llm, mem0-config.yaml): set MEM0_LLM=openai:$config_llm to opt in" >&2
  exit 2
}
# the key is read from an env file (default: the projects-level .env), only that variable, never
# printed; the environment is the fallback where there is no such file
ENV_FILE=${ENV_FILE:-$(cd "$here/../../../.." && pwd)/.env}
if [ -f "$ENV_FILE" ] && grep -q '^OPENAI_API_KEY=' "$ENV_FILE"; then
  OPENAI_API_KEY=$(grep -m1 '^OPENAI_API_KEY=' "$ENV_FILE" | cut -d= -f2- | tr -d '"'"'"' ')
  export OPENAI_API_KEY
fi
: "${OPENAI_API_KEY:?no OPENAI_API_KEY in ENV_FILE or the environment}"
export PATH=/Applications/Docker.app/Contents/Resources/bin:$PATH
QWEN_REV=c54f2e6e80b2d7b7de06f51cec4959f6b3e03418
docker rm -f mem0cal-qdrant mem0cal-tei >/dev/null 2>&1 || true
docker run -d --name mem0cal-qdrant -p 6333:6333 -v "$MEM0_WORK/qdrant:/qdrant/storage" qdrant/qdrant:v1.17.1 >/dev/null
docker run -d --name mem0cal-tei -p 8081:80 -v "$MEM0_WORK/hf:/data" \
  ghcr.io/huggingface/text-embeddings-inference:cpu-1.9.3 --model-id Qwen/Qwen3-Embedding-0.6B --revision "$QWEN_REV" --max-batch-tokens 4096 >/dev/null  # default 16384 OOMs an 8 GB Docker VM at warm-up; batching changes throughput, not vectors
for i in $(seq 1 120); do curl -sf localhost:8081/health >/dev/null && curl -sf localhost:6333/readyz >/dev/null && break; sleep 5; done
curl -sf localhost:8081/health >/dev/null || { echo "TEI not ready" >&2; docker logs --tail 20 mem0cal-tei >&2; exit 1; }
export MEM0_CONFIG_PATH="$here/mem0-config.yaml" MEM0_SERVER_DIR="$MEM0_WORK/memory-benchmarks/docker/mem0"
export QDRANT_HOST=localhost QDRANT_PORT=6333 COLLECTION_NAME="${COLLECTION_NAME:-memories}" TEI_URL=http://localhost:8081
export MEM0_TELEMETRY=False  # D5: per-event telemetry clients leak a thread each and phone home
export PYTHONPATH="$here/usage_hook" USAGE_TAG=mem0-server USAGE_LOG="${USAGE_LOG:-$MEM0_WORK/usage.jsonl}"
nohup "$MEM0_WORK/venv/bin/python" "$here/serve.py" > "$MEM0_WORK/server.log" 2>&1 &
echo $! > "$MEM0_WORK/server.pid"
for i in $(seq 1 60); do curl -sf localhost:${MEM0_PORT:-8888}/health >/dev/null && break; sleep 2; done
curl -sf localhost:${MEM0_PORT:-8888}/health && echo " mem0 server up (pid $(cat "$MEM0_WORK/server.pid"))"
