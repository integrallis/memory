#!/usr/bin/env bash
# #303: fetches the two public dataset files summarize.py reads, to the paths it reads them from, and
# verifies each against the SHA-256 pinned in memory-bench/harness/lme_protocol.json. A file already
# present with the right digest is kept; a wrong digest is refused, never used.
#
#   MEMORY_DATASETS=<dir> MEMORY_RESEARCH=<dir> ./fetch-data.sh
#
# Defaults are the sibling checkouts of the memory repository, as in reproduce.sh. The datasets never
# enter the repository (WORKING-AGREEMENT.md). This covers summarize.py only: the replay
# (`./gradlew :memory-bench:indexScaleReplay`) also reads gemma-300m embedding caches under
# $MEMORY_DATASETS/embeddings, which are local files with no public copy (README, Vectors).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
datasets="${MEMORY_DATASETS:-$(cd "$repo/.." && pwd)/memory-datasets}"
research="${MEMORY_RESEARCH:-$(cd "$repo/.." && pwd)/memory-research}"

sha256() { if command -v sha256sum > /dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

fetch() { # protocol key, destination
  local key=$1 dest=$2 url want got
  url=$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]]['url'])" "$repo/memory-bench/harness/lme_protocol.json" "$key")
  want=$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]]['sha256'])" "$repo/memory-bench/harness/lme_protocol.json" "$key")
  if [ -f "$dest" ] && [ "$(sha256 "$dest")" = "$want" ]; then
    echo "present: $dest"
    return 0
  fi
  mkdir -p "$(dirname "$dest")"
  curl -fsSL --retry 3 -o "$dest.part" "$url"
  got=$(sha256 "$dest.part")
  if [ "$got" != "$want" ]; then
    rm -f "$dest.part"
    echo "refused: $url has sha256 $got, lme_protocol.json pins $want" >&2
    return 1
  fi
  mv "$dest.part" "$dest"
  echo "fetched: $dest (sha256 $want)"
}

fetch dataset "$datasets/cache/longmemeval-s.json"
fetch dataset_oracle "$research/reference_repos/graphiti/tests/evals/data/longmemeval_data/longmemeval_oracle.json"
