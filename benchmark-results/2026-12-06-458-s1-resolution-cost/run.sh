#!/usr/bin/env bash
# #458 S1 resolution cost: runs bench.sh on a provisioned box and copies raw/ back.
# Usage: run.sh <box-ip>. Refuses a dirty tree; provisioning and teardown follow the box routine.
set -euo pipefail
HOST="${1:?usage: run.sh <box-ip>}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REL="benchmark-results/$(basename "$HERE")"
if [[ -n "$(git -C "$ROOT" status --porcelain)" ]]; then
  echo "refusing: the tree is dirty" >&2; git -C "$ROOT" status --short >&2; exit 2
fi
[[ -d "$HERE/raw" ]] && { echo "refusing: raw/ exists, already ran" >&2; exit 2; }
COMMIT="$(git -C "$ROOT" rev-parse HEAD)"
rsync -az --delete \
  --exclude .git --exclude build --exclude .gradle --exclude .env --exclude __pycache__ \
  --exclude 'results' --exclude '*.vec' --exclude 'benchmark-results/*/raw' \
  "$ROOT/" "root@$HOST:/root/memory/"
ssh "root@$HOST" "echo $COMMIT > /root/memory/$REL/run.commit && bash /root/memory/$REL/bench.sh"
mkdir -p "$HERE/raw"
rsync -az "root@$HOST:/root/memory/$REL/raw/" "$HERE/raw/"
echo "$COMMIT" > "$HERE/raw/run.commit"
echo "raw/ copied back"
