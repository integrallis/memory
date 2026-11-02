#!/usr/bin/env bash
# Re-derive the control's table from raw/: our oracle-split result beside E112's committed summary.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
python3 - "$here" "$root" <<'PY'
import glob, json, os, sys
here, root = sys.argv[1], sys.argv[2]
files = sorted(glob.glob(os.path.join(here, "raw", "**", "results_*.json"), recursive=True))
if not files:
    raise SystemExit("no raw results yet")
r = json.load(open(files[-1]))
assert r.get("split") == "oracle", "this record holds the oracle control only"
e112 = json.load(open(os.path.join(root, "benchmark-results/2026-11-01-w1.2-longmemeval-judged/summary.json")))["aggregate"]
j = r["judged"]
print(f"Oracle split control (n=1, jar {(r.get('server_config') or {}).get('build', '?')}, dataset {r['dataset']['file']} sha {r['dataset']['sha256'][:12]}, reader {r['reader_model']}, judge {r['judge_model']}):")
print("| arm | split | judged accuracy | task-avg | abstention |")
print("|---|---|---|---|---|")
print(f"| ours, E112 (headline) | S (244.8 user turns/question) | {e112['score_mean']:.2f} ± {e112['score_sd']:.2f} | {e112['secondary_mean']:.2f} | {e112['per_sample_mean'].get('abstention', float('nan')):.1f} |")
print(f"| ours, this control | oracle (11 user turns/question) | {100 * j['overall']:.2f} | {100 * j['task_averaged']:.2f} | {100 * j['abstention']:.1f} |")
print(f"\nΔ_oracle = {100 * j['overall'] - e112['score_mean']:+.2f} points overall. Per type (oracle / E112 / Δ):")
print("| type | oracle | E112 | Δ |"); print("|---|---|---|---|")
for t, v in j["per_type"].items():
    s = e112["per_sample_mean"].get(t)
    print(f"| {t} | {100 * v:.1f} | {s:.1f} | {100 * v - s:+.1f} |" if s is not None else f"| {t} | {100 * v:.1f} | — | — |")
rows = r["rows"]
print(f"\nstore rejections: {sum(x.get('store_failures') or 0 for x in rows)}; question failures: {r.get('question_failures')}; "
      f"turns stored (sum over questions): {sum(x.get('turns_stored') or 0 for x in rows)}; ingest seconds (sum): {sum(x.get('ingest_seconds') or 0 for x in rows):.0f}; "
      f"mean reader history tokens: {sum(x.get('history_tokens') or 0 for x in rows) / len(rows):.0f}; resumed from: {(r.get('resumed_from') or {}).get('rows', 'no')}")
PY
