#!/usr/bin/env bash
set -uo pipefail
: "${MEM0_WORK:?}"
export PATH=/Applications/Docker.app/Contents/Resources/bin:$PATH
[ -f "$MEM0_WORK/server.pid" ] && kill "$(cat "$MEM0_WORK/server.pid")" 2>/dev/null
docker rm -f mem0cal-qdrant mem0cal-tei >/dev/null 2>&1
echo stopped
