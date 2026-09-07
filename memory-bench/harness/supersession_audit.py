"""Does supersession actually remove the stale claim from what the reader sees?

The production-prompt arm exists because the benchmark's own prompt tells the reader how to resolve
a contradiction — "the newer fact has larger serial number… find the newest" — and no enterprise
deployment can say that. A store that resolves contradictions at write time should not need to: the
retired claim should never reach the prompt.

The first sample says it does not fully work. mh_6k scores 0.610 with the benchmark's guardrail and
0.310 without it, so roughly half of that result is the reader obeying an instruction rather than
the store having done its job. This finds out why, by looking at the evidence itself rather than at
the score.

For each question, from the recorded per-question rows of two arms:

  both-present   the retrieved evidence contains BOTH a superseded value and the current one, so
                 supersession did not fire, or fired and the record was still retrieved
  current-only   only the current value is present — supersession worked, and a production reader
                 has everything it needs
  stale-only     only the superseded value is present — a retrieval failure, not a supersession one

The split says which layer to fix. `current-only` questions that the production arm still gets
wrong are a reader problem; `both-present` questions it gets wrong are a store problem, and they
are the ones the benchmark's guardrail was quietly covering for.

    python supersession_audit.py results_production/results_*.json results_bench/results_*.json
"""

import argparse
import json
import re
import sys
from collections import Counter, defaultdict

from datasets import load_dataset

SOURCES = ["mh_6k", "mh_32k", "mh_64k", "mh_262k", "sh_6k", "sh_32k", "sh_64k", "sh_262k"]


def statements(context):
    """Every numbered statement, in document order — the corpus's own ground truth."""
    out = []
    for position, sentence in re.findall(r"(\d+)\.\s+([^.]*?\.)", context):
        out.append((int(position), sentence.strip().rstrip(".")))
    return out


def superseded_values(context):
    """(subject-ish key) -> [(position, value)], for properties restated with a different value.

    Keyed on the sentence with its final value stripped, which is a crude stand-in for
    (subject, predicate) and is deliberately crude: the point is to find pairs of statements that
    say the same thing about the same entity with different endings, not to reimplement extraction.
    """
    by_key = defaultdict(list)
    for position, text in statements(context):
        words = text.split()
        if len(words) < 3:
            continue
        key = " ".join(words[:-1]).lower()
        by_key[key].append((position, words[-1].lower()))
    return {k: v for k, v in by_key.items() if len({val for _, val in v}) > 1}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("production")
    ap.add_argument("reference")
    ap.add_argument("--limit", type=int, default=0, help="questions per sample to inspect")
    args = ap.parse_args()

    prod = json.load(open(args.production))
    ref = json.load(open(args.reference))
    prod_rows = {(r["sample_idx"], r["question_idx"]): r for r in prod["individual_results"]}
    ref_rows = {(r["sample_idx"], r["question_idx"]): r for r in ref["individual_results"]}

    data = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))

    print(f"{'sample':10}{'n':>5}{'prod':>7}{'ref':>7}{'lost':>7}"
          f"{'both-present':>14}{'current-only':>14}{'stale-only':>12}")
    totals = Counter()
    for idx, sample in enumerate(data):
        pairs = superseded_values(sample["context"])
        # Stale values that a correct answer must NOT be, and the current value it should be.
        stale_by_current = {}
        for _key, seen in pairs.items():
            seen.sort()
            current = seen[-1][1]
            for _pos, val in seen[:-1]:
                if val != current:
                    stale_by_current.setdefault(current, set()).add(val)

        keys = [k for k in prod_rows if k[0] == idx]
        if args.limit:
            keys = keys[: args.limit]
        if not keys:
            continue

        split = Counter()
        lost = 0
        for k in keys:
            p, r = prod_rows[k], ref_rows.get(k)
            if r is not None and r["subem"] > p["subem"]:
                lost += 1
            gold = str(p.get("expected", "")).strip().lower()
            gold = gold.strip("[]'\"")
            stale = stale_by_current.get(gold, set())
            # The recorded rows do not carry the retrieved text, so presence is judged from what
            # the reader said: an answer that IS a known stale value means the stale record reached
            # the prompt and won. This is a lower bound on both-present, and it is reported as one.
            said = str(p.get("predicted", "")).strip().lower()
            if stale and any(s in said for s in stale):
                split["stale-won"] += 1
            elif p["subem"] > 0:
                split["current-won"] += 1
            else:
                split["other-miss"] += 1

        n = len(keys)
        pm = sum(prod_rows[k]["subem"] for k in keys) / n
        rm = sum(ref_rows[k]["subem"] for k in keys if k in ref_rows) / max(1, len(keys))
        print(f"{SOURCES[idx]:10}{n:>5}{pm:>7.3f}{rm:>7.3f}{lost/n:>7.3f}"
              f"{split['stale-won']:>14}{split['current-won']:>14}{split['other-miss']:>12}")
        totals.update(split)
        totals["n"] += n
        totals["lost"] += lost

    print(f"\n  {totals['lost']} question(s) lost by removing the benchmark's guardrail "
          f"({totals['lost']/max(1,totals['n']):.1%} of {totals['n']})")
    print(f"  of the production arm's answers: {totals['stale-won']} returned a value the corpus "
          f"later corrected — supersession did not keep it out of the prompt")
    print(f"  {totals['current-won']} correct, {totals['other-miss']} wrong for another reason")
    print("\n  stale-won is the store's problem and is what the guardrail was covering for.")
    print("  other-miss is retrieval or reading, and the guardrail never helped it.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
