#!/usr/bin/env bash
# #339 write latency, local side.
#   run.sh start <box-ip>  copies dist/ and bench.sh to /root/work/bench339 and starts bench.sh
#                          detached (nohup), so a dropped ssh session cannot stop the run.
#   run.sh fetch <box-ip>  copies raw/ back once bench.sh has written "done" (or stopped).
# start refuses a dirty tree, a missing dist/, a dist/ built from a commit whose code differs from
# HEAD in anything but this record's README, summary and scripts, or an existing raw/.
# Provisioning and teardown are the box routine's, outside this script.
set -euo pipefail
CMD="${1:?usage: run.sh start|fetch <box-ip>}"; HOST="${2:?usage: run.sh start|fetch <box-ip>}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REL="benchmark-results/$(basename "$HERE")"
case "$CMD" in
start)
  if [[ -n "$(git -C "$ROOT" status --porcelain)" ]]; then
    echo "refusing: the tree is dirty" >&2; git -C "$ROOT" status --short >&2; exit 2
  fi
  [[ -f "$HERE/dist/commit" ]] || { echo "refusing: no dist/, run build.sh first" >&2; exit 2; }
  [[ -d "$HERE/raw" ]] && { echo "refusing: raw/ exists, already ran" >&2; exit 2; }
  COMMIT="$(git -C "$ROOT" rev-parse HEAD)"; BUILT="$(cat "$HERE/dist/commit")"
  if git -C "$ROOT" diff --name-only "$BUILT" "$COMMIT" \
      | grep -Ev "^$REL/(README\.md|results\.md|summarize\.py|run\.sh|bench\.sh)$"; then
    echo "refusing: dist/ was built from $BUILT; the files above differ from HEAD $COMMIT" >&2; exit 2
  fi
  ssh "root@$HOST" "mkdir -p /root/work/bench339"
  rsync -a --chown=root:root "$HERE/dist" "$HERE/bench.sh" "root@$HOST:/root/work/bench339/"
  ssh "root@$HOST" "echo $COMMIT > /root/work/bench339/run.commit; cd /root/work/bench339 && nohup bash bench.sh > bench.out 2>&1 < /dev/null &"
  echo "started on $HOST at commit $COMMIT"
  ;;
fetch)
  mkdir -p "$HERE/raw"
  rsync -a "root@$HOST:/root/work/bench339/raw/" "$HERE/raw/"
  rsync -a "root@$HOST:/root/work/bench339/bench.out" "root@$HOST:/root/work/bench339/run.commit" "$HERE/raw/"
  echo "raw/ copied back"
  ;;
*) echo "usage: run.sh start|fetch <box-ip>" >&2; exit 2 ;;
esac
