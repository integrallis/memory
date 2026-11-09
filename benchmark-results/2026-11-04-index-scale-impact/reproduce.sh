#!/usr/bin/env bash
# #210: re-derives every number in this record. Local CPU, no network, no model is opened.
#
#   MEMORY_DATASETS=<memory-datasets dir> MEMORY_RESEARCH=<memory-research dir> ./reproduce.sh
#
# Defaults are the sibling checkouts of the memory repository. The replay reads vectors only from
# the gemma-300m embedding caches under $MEMORY_DATASETS/embeddings (listed in the Gradle task) and
# refuses to embed anything.
#
# External data (#303). Three steps, three requirements:
#   inventory.py   the repository and the pre-rewrite commits of the recorded jars (it asks git
#                  whether each contains #88); those exist only in clones made before 2026-11-02
#   summarize.py   two public dataset files; ./fetch-data.sh downloads them to the paths read here
#                  and verifies their SHA-256 against memory-bench/harness/lme_protocol.json
#   the replay     the embedding caches above, which are local files with no public copy;
#                  SKIP_REPLAY=1 re-derives every reported number from the committed raw/replay.jsonl
# benchmark-results/regenerate_records.py --check runs summarize.py in CI, and inventory.py wherever
# those commits are present; the replay is listed as requiring external data.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
export MEMORY_DATASETS="${MEMORY_DATASETS:-$(cd "$repo/.." && pwd)/memory-datasets}"
export MEMORY_RESEARCH="${MEMORY_RESEARCH:-$(cd "$repo/.." && pwd)/memory-research}"

python3 "$here/inventory.py" > "$here/inventory.md"
for f in "$MEMORY_DATASETS/cache/longmemeval-s.json" \
         "$MEMORY_RESEARCH/reference_repos/graphiti/tests/evals/data/longmemeval_data/longmemeval_oracle.json"; do
  if [ ! -f "$f" ]; then
    echo "missing $f: run ./fetch-data.sh with the same MEMORY_DATASETS and MEMORY_RESEARCH" >&2
    exit 1
  fi
done
if [ "${SKIP_REPLAY:-0}" != "1" ]; then
  (cd "$repo" && ./gradlew :memory-bench:indexScaleReplay --max-workers=2 \
    -PmemoryDatasets="$MEMORY_DATASETS" -PmemoryResearch="$MEMORY_RESEARCH")
fi
python3 "$here/summarize.py" > /dev/null
echo "wrote inventory.md, summary.md and summary.json in $here"
