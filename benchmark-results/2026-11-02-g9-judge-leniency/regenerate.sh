#!/usr/bin/env bash
# Re-derive every number this record reports from raw/: the per-replicate, per-type delta between
# the benchmark's judge (E112's committed labels) and the vendor prompt, for each judge model.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
python3 - "$here" <<'PY'
import collections, glob, json, os, statistics, sys
here = sys.argv[1]
summaries = sorted(glob.glob(os.path.join(here, "raw", "leniency_*.json")))
if not summaries:
    raise SystemExit("no raw/leniency_*.json yet")
for path in summaries:
    s = json.load(open(path))
    print(f"\n### judge model {s['model']} (prompt {s['prompt_commit']} sha {s['prompt_sha256'][:12]}; {s['deviation']}; responses {s['response_models']}; retries {s['retries']})")
    print("| replicate | n | official (E112 judge) | vendor prompt | Δ points | flipped to yes | flipped to no |")
    print("|---|---|---|---|---|---|---|")
    deltas = []
    per_type = collections.defaultdict(list)
    for name, f in sorted(s["files"].items()):
        print(f"| {name.replace('judged_lme-s-judged-', '').replace('.jsonl', '')} | {f['n']} | {f['official_accuracy']:.2f} | {f['vendor_accuracy']:.2f} | {f['delta_points']:+.2f} | {f['flipped_to_yes']} | {f['flipped_to_no']} |")
        deltas.append(f["delta_points"])
        for t, p in f["per_type"].items():
            per_type[t].append((p["official_acc"], p["vendor_acc"]))
    sd = statistics.stdev(deltas) if len(deltas) > 1 else 0.0
    print(f"\nmean Δ over {len(deltas)} replicates: {statistics.mean(deltas):+.2f} points (sd {sd:.2f}, min {min(deltas):+.2f}, max {max(deltas):+.2f})")
    print("\n| type | official (mean) | vendor (mean) | Δ |")
    print("|---|---|---|---|")
    for t, pairs in sorted(per_type.items()):
        o = statistics.mean(p[0] for p in pairs); v = statistics.mean(p[1] for p in pairs)
        print(f"| {t} | {o:.1f} | {v:.1f} | {v - o:+.1f} |")
PY
