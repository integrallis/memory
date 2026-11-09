#!/usr/bin/env bash
# Re-derive this record's three summaries from the committed result files (#303). This is what the
# README's `memory-bench/vps/replicates.sh arms/cr-headline-deployable.json 3 --from <this directory>`
# runs, for the arm and for the two controls. The arm is read from this record
# (arm-cr-headline-deployable.json), pinned as it stood when these summaries were written (commit
# b556b146): the live definition later gained a factsRoute requirement (#201) that these runs predate.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
arm="$here/arm-cr-headline-deployable.json"
python3 "$s" --manifest "$here/replicates.json" --arm "$arm" --requested 3 --out "$here" --quiet
python3 "$s" --manifest "$here/replicates-ctrl-main-oldpins.json" --arm "$arm" --out "$here/summary-ctrl-main-oldpins" --quiet
python3 "$s" --manifest "$here/replicates-ctrl-frozen.json" --arm "$arm" --out "$here/summary-ctrl-frozen" --quiet
