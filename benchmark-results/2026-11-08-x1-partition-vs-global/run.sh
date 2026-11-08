#!/usr/bin/env bash
# #288 X1 step 1. Accuracy only; BM25; no model. Fails loudly: no pipe hides the exit status.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
export PYTHONHASHSEED=0
export HF_DATASETS_OFFLINE="${HF_DATASETS_OFFLINE:-1}"
if ! uv run --quiet --no-project --with datasets==5.1.0 python "$here/run_x1.py" --out "${1:-$here/raw}"; then
  echo "=== RUN FAILED: raw/result.json is absent or stale; do not read it as a result ===" >&2
  exit 1
fi
python3 "$here/summarize.py"
