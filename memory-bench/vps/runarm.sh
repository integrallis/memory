#!/bin/bash
# Run one benchmark arm so that it is observable while it runs and honest about how it ended.
#
# Two failures this wraps, both of which have already cost this project real time:
#
#   1. INVISIBLE PROGRESS. `cmd | grep pattern` block-buffers when stdout is not a tty, so a
#      long run emits nothing for tens of minutes and cannot be told from a hang. It happened
#      three times in one campaign: a 67-minute embedding run, a 31-minute recall gate, and an
#      8-hour benchmark queue, each of which had to be killed and relaunched to see progress.
#
#   2. LIED-ABOUT EXIT. In a pipeline the shell reports the LAST command's status, so
#      `python run.py | grep ...` exits 0 when the Python raised. A competitor arm died after
#      one of eight samples and reported success; the partial number it left behind was its
#      best sample, which would have flattered us.
#
# Usage:
#   runarm.sh <logfile> <command...>
#
# Every line is line-buffered and tee'd to the log. The exit status is the COMMAND's, never the
# filter's. A non-zero status prints a banner, so a failure cannot be mistaken for a quiet run.
#
# Paths are written relative to a named root (<repo>, <datasets>, <modeljars-cache>, ~), never the
# operator's home directory (#197): `home_paths.py filter` rewrites each line before it reaches the
# log. It sits beside this script on a bench box (/root/harness) and in ../harness in the repository.

set -uo pipefail

log=${1:?usage: runarm.sh <logfile> <command...>}
shift
[[ $# -gt 0 ]] || { echo "runarm.sh: no command given" >&2; exit 2; }

mkdir -p "$(dirname "$log")"

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
paths=""
for candidate in "$here/home_paths.py" "$here/../harness/home_paths.py"; do
  if [[ -f "$candidate" ]]; then paths=$candidate; break; fi
done
[[ -n "$paths" ]] || { echo "runarm.sh: no home_paths.py beside $here or in ../harness" >&2; exit 2; }
relative() { python3 -u "$paths" filter; }

echo "=== $(date -u +%FT%TZ) START: $* ===" | relative | tee -a "$log"

# stdbuf forces line buffering on the producer; grep --line-buffered on the filter. Both are
# needed: fixing only one still buffers at the other end.
#
# The path filter runs first, and grep matches bytes as text (LC_ALL=C, -a): GNU grep otherwise
# treats a line that is not valid UTF-8 as binary and drops it from the log (#197).
set -o pipefail
stdbuf -oL -eL "$@" 2>&1 \
  | relative \
  | LC_ALL=C grep -a --line-buffered -viE "it/s\]|it/s," \
  | tee -a "$log"
status=${PIPESTATUS[0]}

if [[ $status -ne 0 ]]; then
  echo "=== $(date -u +%FT%TZ) FAILED rc=$status: $* ===" | relative | tee -a "$log"
  echo "!!! ARM FAILED — any partial result in this log is NOT a result !!!" | tee -a "$log"
else
  echo "=== $(date -u +%FT%TZ) OK: $* ===" | relative | tee -a "$log"
fi
exit $status
