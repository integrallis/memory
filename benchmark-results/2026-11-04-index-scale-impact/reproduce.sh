#!/usr/bin/env bash
# #210: re-derives every number in this record. Local CPU, no network, no model is opened.
#
#   MEMORY_DATASETS=<memory-datasets dir> MEMORY_RESEARCH=<memory-research dir> ./reproduce.sh
#
# Defaults are the sibling checkouts of the memory repository. The replay reads vectors only from
# the gemma-300m embedding caches under $MEMORY_DATASETS/embeddings (listed in the Gradle task) and
# refuses to embed anything.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
export MEMORY_DATASETS="${MEMORY_DATASETS:-$(cd "$repo/.." && pwd)/memory-datasets}"
export MEMORY_RESEARCH="${MEMORY_RESEARCH:-$(cd "$repo/.." && pwd)/memory-research}"

python3 "$here/inventory.py" > "$here/inventory.md"
if [ "${SKIP_REPLAY:-0}" != "1" ]; then
  (cd "$repo" && ./gradlew :memory-bench:indexScaleReplay --max-workers=2 \
    -PmemoryDatasets="$MEMORY_DATASETS" -PmemoryResearch="$MEMORY_RESEARCH")
fi
python3 "$here/summarize.py" > /dev/null
echo "wrote inventory.md, summary.md and summary.json in $here"
