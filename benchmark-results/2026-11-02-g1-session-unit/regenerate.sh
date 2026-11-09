#!/usr/bin/env bash
# Re-derive every number this record reports from committed artifacts: the two session-unit arms'
# replicate summaries, each checked for budget match against W1.4's row at the same k, then the
# one-protocol table beside W1.4 and E112 with the decision rule applied as the README states it.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
s="$root/memory-bench/vps/summarize_replicates.py"
w14="$root/benchmark-results/2026-11-02-w1.4-leader-calibration"
if [ ! -f "$here/replicates-k5.json" ] && [ ! -f "$here/replicates-k10.json" ]; then
  # Not measured (#303). The only run is the failed attempt of 2026-11-03 (README, Log): the hosted
  # account ran out of credits, no replicate is valid, and the arm was never re-run, so there is no
  # replicates-k{5,10}.json and no number to derive. What this re-derives is the record of that
  # failure: the attempt's summaries from its own manifests. The summarizer exits 1 on an incomplete
  # arm; here that is the recorded outcome, so the exit status is checked against its message.
  for k in 5 10; do
    a="$here/raw/attempt-2026-11-03/k$k"
    if ! err=$(python3 "$s" --manifest "$a/replicates.json" --arm "$root/memory-bench/vps/arms/lme-s-session-k$k.json" --out "$a" --quiet 2>&1); then
      case "$err" in *INCOMPLETE:*) ;; *) echo "$err" >&2; exit 1 ;; esac
    fi
    echo "attempt k=$k: $err"
  done
  echo "G1 not measured: no valid replicate exists, so this record reports no number (README, Log)."
  exit 0
fi
for k in 5 10; do
  python3 "$s" --manifest "$here/replicates-k$k.json" --arm "$root/memory-bench/vps/arms/lme-s-session-k$k.json" --out "$here/summary-k$k" --quiet \
    --budget-matched "$w14/summary-k$k/summary.json"
done
python3 - "$here" "$root" <<'PY'
import json, os, sys
here, root = sys.argv[1], sys.argv[2]
def agg(p): return json.load(open(p))["aggregate"]
w14 = os.path.join(root, "benchmark-results/2026-11-02-w1.4-leader-calibration")
e112 = agg(os.path.join(root, "benchmark-results/2026-11-01-w1.2-longmemeval-judged/summary.json"))
rows = [("ours, E112 (turn unit, k=50)", e112, None)]
for k in (5, 10):
    ours = agg(os.path.join(here, f"summary-k{k}/summary.json")); leader = agg(os.path.join(w14, f"summary-k{k}/summary.json"))
    rows += [(f"MemPalace raw (W1.4), k={k} sessions", leader, None), (f"ours, session unit, k={k} sessions", ours, leader)]
def f(a): return f"{a['score_mean']:.2f} ± {a['score_sd']:.2f} [{a['score_ci95'][0]:.2f}, {a['score_ci95'][1]:.2f}]"
print("Judged accuracy (E112 protocol), one jar per arm; budgets from the cost columns:")
print("| arm | n | judged accuracy, 95% t | task-avg | reader tokens (mean) | verdict |"); print("|---|---|---|---|---|---|")
for name, a, leader in rows:
    tokens = (a.get("cost") or {}).get("reader_tokens_in_mean", "n/a")
    verdict = ""
    if leader is not None:
        lo, hi = a["score_ci95"]; llo, lhi = leader["score_ci95"]
        verdict = "SURPASS (lower bound above the leader's upper)" if lo > lhi else ("catch-up (intervals overlap)" if hi >= llo else "behind (interval below the leader's)")
    print(f"| {name} | {a['completed']} | {f(a)} | {a['secondary_mean']:.2f} | {tokens} | {verdict} |")
print("\nPer type (means over replicates): ours session k=5 / leader k=5 / ours k=10 / leader k=10 / E112")
print("| type | ours k=5 | leader k=5 | ours k=10 | leader k=10 | E112 |"); print("|---|---|---|---|---|---|")
o5, l5 = agg(os.path.join(here, "summary-k5/summary.json")), agg(os.path.join(w14, "summary-k5/summary.json"))
o10, l10 = agg(os.path.join(here, "summary-k10/summary.json")), agg(os.path.join(w14, "summary-k10/summary.json"))
for t in e112["per_sample_mean"]:
    g = lambda a: a["per_sample_mean"].get(t, float("nan"))
    print(f"| {t} | {g(o5):.1f} | {g(l5):.1f} | {g(o10):.1f} | {g(l10):.1f} | {g(e112):.1f} |")
need = {"single-session-assistant": 94.6, "single-session-preference": 53.3, "multi-session": 60.2, "single-session-user": 94.8}
met = {t: o5["per_sample_mean"].get(t, 0) >= v for t, v in need.items()}
print(f"\nSurpass slices at k=5 (README criterion): {met}")
PY
