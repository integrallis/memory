#!/usr/bin/env bash
# Builds mem0's OSS benchmark stack at the commits behind its published OSS LongMemEval rows (#81).
# Everything external is fetched at a pinned commit into $MEM0_WORK (outside this repository) and run
# unchanged; the only additions are the local TEI embedder, the usage hook and serve.py (this dir).
#   MEM0_WORK=<dir> ./setup.sh        then  MEM0_LLM=openai:<mem0-config.yaml llm model> ./start.sh  /  ./stop.sh
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${MEM0_WORK:?set MEM0_WORK to a directory outside the repository}"
MEM0_SHA=a6130c5436246a64c14c856fb254d462f4203700        # feat/v3-pipeline as of the gpt-5 run (PR mem0ai/mem0#4805)
BENCH_SHA=edcd6f1d42400837b1fcb6997716f1769dc51a37       # memory-benchmarks commit that committed results/oss/
mkdir -p "$MEM0_WORK/history" "$MEM0_WORK/qdrant" "$MEM0_WORK/hf"
if [ ! -d "$MEM0_WORK/memory-benchmarks/.git" ]; then
  git clone -q https://github.com/mem0ai/memory-benchmarks "$MEM0_WORK/memory-benchmarks"
fi
git -C "$MEM0_WORK/memory-benchmarks" checkout -q "$BENCH_SHA"
[ "$(git -C "$MEM0_WORK/memory-benchmarks" rev-parse HEAD)" = "$BENCH_SHA" ] || { echo "benchmark pin mismatch" >&2; exit 1; }
# their docker/mem0/requirements.txt with the 404 branch replaced by the pinned commit of that branch
grep -v '^mem0ai' "$MEM0_WORK/memory-benchmarks/docker/mem0/requirements.txt" > "$MEM0_WORK/server-requirements.txt"
echo "mem0ai @ git+https://github.com/mem0ai/mem0.git@$MEM0_SHA" >> "$MEM0_WORK/server-requirements.txt"
# every dependency resolved as it stood on the day of the gpt-5 run, so library drift since then
# cannot be a cause of any difference (the git-pinned mem0 is unaffected by the cutoff)
EXCLUDE_NEWER=2026-04-04T17:00:00Z
rm -rf "$MEM0_WORK/venv"; uv venv -q --python 3.12 "$MEM0_WORK/venv"
VIRTUAL_ENV="$MEM0_WORK/venv" uv pip install -q --exclude-newer "$EXCLUDE_NEWER" -r "$MEM0_WORK/server-requirements.txt" \
  -r "$MEM0_WORK/memory-benchmarks/requirements.txt" qdrant-client
"$MEM0_WORK/venv/bin/python" -m spacy download en_core_web_sm >/dev/null 2>&1 || \
  VIRTUAL_ENV="$MEM0_WORK/venv" uv pip install -q "en_core_web_sm @ https://github.com/explosion/spacy-models/releases/download/en_core_web_sm-3.8.0/en_core_web_sm-3.8.0-py3-none-any.whl"
# their Dockerfile's allowlist patch, with the local provider name added the same way
cfg=$("$MEM0_WORK/venv/bin/python" -c 'import mem0.embeddings.configs as m; print(m.__file__)')
grep -q '"tei",' "$cfg" || sed -i.bak 's/"aws_bedrock",/"aws_bedrock", "sagemaker", "tei",/' "$cfg"
"$MEM0_WORK/venv/bin/python" - <<PY
import importlib.metadata as md, json
print(json.dumps({"exclude_newer": "$EXCLUDE_NEWER", "mem0ai": md.version("mem0ai"), "spacy": md.version("spacy"), "openai": md.version("openai"),
                  "qdrant-client": md.version("qdrant-client")}))
PY
echo "setup ok: mem0 $MEM0_SHA, memory-benchmarks $BENCH_SHA"
