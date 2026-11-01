#!/usr/bin/env python3
"""Compare our judge labels with the benchmark's own `evaluate_qa.py` labels, question by question.

    python3 compare_judges.py <judged_<tag>.jsonl> <hypotheses.jsonl.eval-results-gpt-4o> [--sample N --seed S]

Our file is what run_longmemeval.py writes (one line per question with autoeval_label); the upstream
file is what longmemeval_upstream/evaluate_qa.py writes when run on our hypotheses jsonl. The kill
criterion in benchmark-results/2026-11-01-w1.2-longmemeval-judged/README.md is more than 1%
disagreement. `--sample` draws the question ids to send upstream (deterministic) and writes them as a
hypotheses subset jsonl beside our file, for when judging all 500 twice is not worth paying for.
"""
import argparse
import json
import random
import sys


def load(path):
    return {json.loads(l)["question_id"]: json.loads(l) for l in open(path, encoding="utf-8") if l.strip()}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("ours")
    ap.add_argument("upstream", nargs="?")
    ap.add_argument("--sample", type=int, default=0, help="write a deterministic subset of our hypotheses for upstream judging")
    ap.add_argument("--seed", type=int, default=20261101)
    args = ap.parse_args()
    ours = load(args.ours)
    if args.sample:
        ids = sorted(ours)
        random.Random(args.seed).shuffle(ids)
        chosen = sorted(ids[: args.sample])
        out = args.ours.replace("judged_", "hypotheses_sample_")
        with open(out, "w", encoding="utf-8") as f:
            for q in chosen:
                print(json.dumps({"question_id": q, "hypothesis": ours[q]["hypothesis"]}), file=f)
        print(f"wrote {len(chosen)} hypotheses to {out}")
        if not args.upstream:
            return 0
    up = load(args.upstream)
    common = [q for q in ours if q in up]
    agree = [q for q in common if up[q]["autoeval_label"]["label"] == ours[q]["autoeval_label"]["label"]]
    disagree = [q for q in common if q not in agree]
    models = {v["autoeval_label"]["model"] for v in up.values()}
    print(f"upstream judge model(s): {sorted(models)}; compared {len(common)} questions; "
          f"agree {len(agree)} ({100.0 * len(agree) / len(common):.1f}%); disagree {len(disagree)}")
    for q in disagree:
        print(f"  {q}: ours={ours[q]['autoeval_label']['label']} upstream={up[q]['autoeval_label']['label']}")
    return 0 if len(disagree) <= 0.01 * len(common) else 1


if __name__ == "__main__":
    sys.exit(main())
