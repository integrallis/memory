#!/usr/bin/env bash
# Restart mem0's server on the calibration box with the gpt-oss config. Kills only the pid file's process.
set -e
W=/root/mem0work; H=/root/memory/memory-bench/external/mem0
# The extraction model is hosted (OpenRouter), so restarting on it is opted into by name (#255):
# MEM0_LLM=openai:<the config's model>, as start.sh requires for the default config.
config_llm=$(awk '/^llm:/{f=1} f && $1=="model:"{print $2; exit}' $H/mem0-config-gptoss.yaml)
[ "${MEM0_LLM:-}" = "openai:$config_llm" ] || { echo "set MEM0_LLM=openai:$config_llm to opt in to the hosted extractor" >&2; exit 2; }
old=$(cat $W/server.pid 2>/dev/null || true)
[ -n "$old" ] && kill -9 "$old" 2>/dev/null || true
sleep 2
export OPENROUTER_API_KEY=$(grep -m1 "^OPENROUTER_API_KEY=" /root/.env | cut -d= -f2- | tr -d "\"' ")
export MEM0_WORK=$W MEM0_CONFIG_PATH=$H/mem0-config-gptoss.yaml MEM0_SERVER_DIR=$W/memory-benchmarks/docker/mem0
export QDRANT_HOST=localhost QDRANT_PORT=6333 COLLECTION_NAME=memories_gptoss TEI_URL=https://br83gb75ifoshu-80.proxy.runpod.net
export PYTHONPATH=$H/usage_hook USAGE_TAG=mem0-server-gptoss USAGE_LOG=$W/usage-gptoss.jsonl
export MEM0_TELEMETRY=False
export THREAD_CENSUS=$W/thread-census.jsonl
export OR_PROVIDER=${OR_PROVIDER:-primeintellect,near-ai,coreweave,novita} OR_QUANT=${OR_QUANT:-fp4}
echo "--- restart $(date -u +%FT%TZ) (hosts $OR_PROVIDER, quant $OR_QUANT)" >> $W/server-gptoss.log
nohup $W/venv/bin/python $H/serve.py >> $W/server-gptoss.log 2>&1 &
echo $! > $W/server.pid
for i in $(seq 1 30); do curl -sf localhost:8888/health >/dev/null && break; sleep 1; done
curl -s localhost:8888/health; echo " pid $(cat $W/server.pid)"
