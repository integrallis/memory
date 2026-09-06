"""Compare benchmark result files arm by arm, refusing to compare things that differ in two ways.

Two numbers are only a measurement of one thing if exactly one thing changed between them. This
project has already produced a comparison where the arms differed in nothing at all (both ran
against a jar with no reranker) and one where they differed in their sample composition rather
than their setting. So this prints the configuration diff first and names every field that moved,
and it pairs questions by sample and index rather than comparing two averages over possibly
different question sets.

    python compare_runs.py results/Conflict_Resolution_promptarm_base.json \\
                           results/Conflict_Resolution_promptarm_counterfactual.json
"""

import argparse
import json
import sys
from collections import defaultdict

IGNORED = {"run_tag", "output_dir", "base_url"}


def load(path):
    with open(path) as fh:
        return json.load(fh)


def per_question(run):
    """(sample index, question index) -> row, so arms are paired rather than averaged apart."""
    out = {}
    for row in run.get("individual_results", []):
        key = (row.get("sample_idx"), row.get("question_idx"))
        out[key] = row
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("runs", nargs=2)
    ap.add_argument("--metrics", default="subem,f1")
    args = ap.parse_args()
    metrics = [m.strip() for m in args.metrics.split(",")]

    a, b = (load(p) for p in args.runs)

    print("=== configuration diff")
    keys = sorted(set(a["config"]) | set(b["config"]))
    moved = []
    for key in keys:
        if key in IGNORED:
            continue
        left, right = a["config"].get(key), b["config"].get(key)
        if left != right:
            moved.append(key)
            print(f"    {key}: {left!r} -> {right!r}")
    if not moved:
        print("    NOTHING CHANGED between these arms — they are the same measurement twice.")
        return 1
    if len(moved) > 1:
        print(f"    ^ {len(moved)} fields moved. Any difference below is their SUM, not any one"
              f" of them.")

    for side, run in (("A", a), ("B", b)):
        server = run.get("server_config", {})
        print(f"    server {side}: build={server.get('build')} facts={server.get('facts')} "
              f"rerank={server.get('rerank')} graphHops={server.get('graphHops')} "
              f"retrieval={server.get('retrieval')}")
    if a.get("server_config") != b.get("server_config"):
        print("    ^ the SERVERS also differ; this is not a clean comparison")

    left, right = per_question(a), per_question(b)
    shared = sorted(set(left) & set(right))
    print(f"\n=== {len(shared)} question(s) present in both arms "
          f"({len(left)} in A, {len(right)} in B)")
    if not shared:
        print("    nothing paired — the arms did not run the same questions")
        return 1

    by_sample = defaultdict(list)
    for key in shared:
        by_sample[key[0]].append(key)

    print(f"\n    {'sample':>8}{'n':>6}" + "".join(f"{m + ' A':>16}{m + ' B':>16}{'delta':>10}"
                                                  for m in metrics))
    for sample in sorted(by_sample):
        keys = by_sample[sample]
        cells = ""
        for metric in metrics:
            la = sum(left[k].get(metric, 0.0) for k in keys) / len(keys)
            rb = sum(right[k].get(metric, 0.0) for k in keys) / len(keys)
            cells += f"{la:>16.3f}{rb:>16.3f}{rb - la:>+10.3f}"
        print(f"    {sample:>8}{len(keys):>6}{cells}")

    cells = ""
    for metric in metrics:
        la = sum(left[k].get(metric, 0.0) for k in shared) / len(shared)
        rb = sum(right[k].get(metric, 0.0) for k in shared) / len(shared)
        cells += f"{la:>16.3f}{rb:>16.3f}{rb - la:>+10.3f}"
    print(f"    {'ALL':>8}{len(shared):>6}{cells}")

    # Paired counts, because a mean difference hides whether one arm strictly dominates or the two
    # trade wins. On a metric this noisy that distinction is most of the story.
    for metric in metrics:
        wins = sum(1 for k in shared if right[k].get(metric, 0.0) > left[k].get(metric, 0.0))
        losses = sum(1 for k in shared if right[k].get(metric, 0.0) < left[k].get(metric, 0.0))
        print(f"    paired on {metric}: B wins {wins}, A wins {losses}, "
              f"tied {len(shared) - wins - losses}")

    for side, run in (("A", a), ("B", b)):
        failures = run.get("question_failures", 0)
        retries = run.get("openai_retries", 0)
        if failures or retries:
            print(f"    arm {side}: {failures} question failure(s), {retries} OpenAI retry(ies)"
                  f" — a damaged run must not be read as a clean one")
    return 0


if __name__ == "__main__":
    sys.exit(main())
