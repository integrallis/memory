"""Does E51's record-size decay hold on prose haystacks, not just on labelled one-liners?

E51 measured, on five in-context-learning sources, that at a fixed token budget accuracy is flat
from 16- to 64-token records and then decays to 1,000. That data is unusually clean — every record
is one short utterance with one right answer — and cleanliness is exactly what makes a finding
suspect until it is reproduced somewhere messier. Accurate_Retrieval is messier in all the ways
that matter: continuous prose rather than a list, natural-language answers rather than class ids,
haystacks up to about 790,000 tokens, and questions drawn from four unrelated builders (EventQA,
LongMemEval, RULER qa1 and qa2).

What is measured here is **containment, not accuracy**: whether the retrieved budget contains the
gold answer string at all. That is a genuine ceiling — evidence never retrieved cannot be read —
and it is the honest limit of what can be measured with no model in the loop. A gain in containment
does not promise a gain in answer accuracy; a loss in containment does bound it.

Note the difference from `best-in-record` in `icl_granularity.py`, which was also called a ceiling
and was not one: that scored a *reader* by the index's own ranking function, and E56 measured a
real reader beating it. Containment makes no claim about a reader at all, which is why it survives
that correction.

Two guards, because containment is easy to fake:

  discriminating   a gold string occurring in a large share of the corpus is not evidence that
                   retrieval found anything — "France" appears everywhere. Questions whose gold
                   occurs in the raw context more often than `--max-support` allows are reported
                   and excluded, rather than left to inflate every row equally. The count is taken
                   from the raw context, never from windows of one size, so the exclusion cannot
                   move with the variable under test.
  budget-matched   k is derived from the record size so every row reads the same number of tokens.
                   At fixed k the largest records are handed sixty times the prompt, which is the
                   version of this sweep that produces the opposite answer.

BM25 only, mirroring Bm25TextIndex, so this is a lexical-channel result. The semantic channel may
dilute differently over long records and is not measured here.

    python record_size_prose.py --samples 1 --sizes 32,64,128,256,1000 --budget 4000
"""

import argparse
import re
from collections import Counter, defaultdict

from datasets import load_dataset

from icl_granularity import Bm25, tokenize


def windows(text, size, overlap_ratio=0.1):
    """Token windows over prose, the shape the harness stores and at the size asked for."""
    terms = re.findall(r"\S+", text)
    stride = max(1, int(size * (1.0 - overlap_ratio)))
    out = []
    for start in range(0, len(terms), stride):
        window = terms[start:start + size]
        if not window:
            break
        out.append(" ".join(window))
        if start + size >= len(terms):
            break
    return out


def norm(s):
    return re.sub(r"\s+", " ", s.strip().lower())


def run(sample, source, sizes, budget, max_support, max_questions):
    context = sample["context"]
    questions = list(sample["questions"])[:max_questions]
    golds = [norm(str(a[0] if isinstance(a, list) else a)) for a in sample["answers"]][:max_questions]

    print(f"\n=== {source}  ({len(context):,} chars, {len(questions)} questions scored)")

    # Presence and commonness are both judged against the RAW context, never against windows of
    # one particular size. Judging them per size would let the exclusion move with the variable
    # under test: a gold phrase straddling a 32-token boundary appears in no 32-token record and
    # would be scored as "not in the corpus", quietly deleting from the small-record arm exactly
    # the questions it is worst at.
    finest = windows(context, min(sizes))
    haystack = context.lower()
    occurrences = [haystack.count(gold) if gold else 0 for gold in golds]

    ceiling = max(1, int(max_support * len(finest)))
    keep = [i for i, n in enumerate(occurrences) if 0 < n <= ceiling]
    absent = sum(1 for n in occurrences if n == 0)
    everywhere = len(golds) - len(keep) - absent
    print(f"    {len(finest):,} records at the finest size; gold absent from the context for "
          f"{absent} question(s), too common (>{ceiling}x) in {everywhere}")
    if not keep:
        print("    nothing discriminating to score — skipped")
        return
    print(f"    median occurrences of the gold in the context: "
          f"{sorted(occurrences[i] for i in keep)[len(keep)//2]}")
    print(f"    {'tokens/record':>14}{'records':>10}{'k read':>8}{'tokens read':>13}"
          f"{'containment':>13}{'straddled':>11}")

    for size in sizes:
        records = windows(context, size)
        index = Bm25(records)
        k = max(1, budget // size)
        hits = read = straddled = 0
        for i in keep:
            found = index.search(questions[i], k)
            read += sum(len(tokenize(records[j])) for j in found)
            blob = " ".join(records[j] for j in found).lower()
            if golds[i] in blob:
                hits += 1
        # Golds the segmentation itself destroyed: present in the context, present in no single
        # record. This is a real cost of small records and is reported beside the score rather
        # than folded into it, because it is not a retrieval failure.
        for i in keep:
            if not any(golds[i] in r.lower() for r in records):
                straddled += 1
        print(f"    {size:>14}{len(records):>10,}{k:>8}{read/len(keep):>13,.0f}"
              f"{hits/len(keep):>13.3f}{straddled:>11}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--competency", default="Accurate_Retrieval")
    ap.add_argument("--sizes", default="32,64,128,256,1000")
    ap.add_argument("--budget", type=int, default=4000)
    ap.add_argument("--samples", type=int, default=1, help="samples per source")
    ap.add_argument("--max-questions", type=int, default=50)
    ap.add_argument("--max-support", type=float, default=0.02,
                    help="drop questions whose gold appears in more than this fraction of records")
    args = ap.parse_args()
    sizes = sorted(int(x) for x in args.sizes.split(","))

    seen = Counter()
    grouped = defaultdict(list)
    for sample in load_dataset("ai-hyz/MemoryAgentBench", split=args.competency):
        meta = sample["metadata"]
        source = meta.get("source") if isinstance(meta, dict) else str(meta)
        if seen[source] >= args.samples:
            continue
        seen[source] += 1
        grouped[source].append(sample)

    for source, samples in grouped.items():
        for sample in samples:
            run(sample, source, sizes, args.budget, args.max_support, args.max_questions)


if __name__ == "__main__":
    main()
