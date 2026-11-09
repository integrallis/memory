"""Can a real reader recover what large records lose? The adversarial test of E51.

E51 and E53 claim the record-size penalty is a *selection* loss that no reader recovers. That claim
rests on one modelling choice worth attacking: the reader was scored as `best-in-record`, meaning
the best example inside what was retrieved **as ranked by the same BM25 the index uses**. If a real
model is better than BM25 at picking the useful line out of eighty neighbours — which is exactly
what a language model is supposed to be good at — then the penalty is a prompt problem rather than
a retrieval problem, and the practical significance of both rows collapses.

So this runs the head-to-head with a real reader at equal token budget:

  small   16-token records (one labelled example each), k=62 — the model reads ~62 examples
  large   1000-token records (~65 examples packed), k=1 — the model reads ~65 examples

Both prompts are about a thousand tokens and contain a similar number of labelled examples. The
only difference is **which** examples: sixty-two chosen individually for similarity to the query,
against sixty-five chosen because they sat next to each other in the source. If E51 is right, the
first wins and the model cannot close the gap. If E51 is wrong, they tie.

This doubles as the first real test of the reranking idea. A reranker's whole premise is that a
model reading over-fetched candidates beats the retrieval ranking; the `large` arm is that premise
in its hardest form, since the model is handed a whole neighbourhood and asked to find one line.

    python reader_recovery.py --source icl_banking77_5900shot_balance --questions 100
"""

import argparse
import re
import sys
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

from datasets import load_dataset

from icl_granularity import Bm25, chunk_examples, parse_examples

import model_ids

INSTRUCTION = (
    "Below are labelled examples, each an utterance followed by its class label.\n"
    "Classify the final utterance by choosing the label of the example it matches best.\n"
    "Reply with the label only — a bare number, nothing else.\n\n"
)


def build(examples, size, budget):
    """The index and the packing for one record size, with k derived from the budget."""
    chunks = chunk_examples(examples, tokens_per_chunk=size, stride=max(1, int(size * 0.9)))
    rendered = ["\n\n".join(f"{examples[i][0]}\nlabel: {examples[i][1]}" for i in c) for c in chunks]
    return Bm25(rendered), chunks, rendered, max(1, budget // size)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", default="icl_banking77_5900shot_balance")
    ap.add_argument("--questions", type=int, default=100)
    ap.add_argument("--budget", type=int, default=1000)
    ap.add_argument("--sizes", default="16,1000")
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot> (the measured "
                         "arm: openai:gpt-4o-mini-2024-07-18); unset, $MEMORY_BENCH_LOCAL_MODEL or a refusal")
    ap.add_argument("--workers", type=int, default=12)
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model")
    client = model_ids.client(args.model)

    sample = next(s for s in load_dataset("ai-hyz/MemoryAgentBench", split="Test_Time_Learning")
                  if s["metadata"]["source"] == args.source)
    examples, skipped = parse_examples(sample["context"])
    questions = list(sample["questions"])[: args.questions]
    golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]
    per_example = Bm25([t for t, _ in examples])

    sizes = [int(x) for x in args.sizes.split(",")]
    print(f"{args.source}: {len(examples):,} examples ({skipped} unparsed), "
          f"{len(questions)} questions, budget {args.budget} tokens")
    print(f"{len(sizes) * len(questions)} {args.model} calls\n")
    print(f"  {'tokens/record':>14}{'k':>5}{'examples read':>15}{'BM25 best-in':>14}"
          f"{'reader':>9}{'oracle':>8}")

    for size in sizes:
        index, chunks, rendered, k = build(examples, size, args.budget)

        def one(item):
            qi, (question, gold) = item
            found = index.search(question, k)
            inside = [j for c in found for j in chunks[c]]
            if not inside:
                return None
            labels = [examples[j][1] for j in inside]
            within = set(inside)
            ranked = [i for i in per_example.search(question, len(examples)) if i in within]
            bm25 = 1.0 if ranked and examples[ranked[0]][1] == gold else 0.0
            oracle = 1.0 if gold in labels else 0.0

            prompt = (INSTRUCTION + "\n\n".join(rendered[c] for c in found)
                      + f"\n\nUtterance to classify: {question}\nLabel:")
            try:
                reply = client.chat.completions.create(
                    model=args.model, timeout=120, temperature=0.0, max_tokens=16,
                    messages=[{"role": "user", "content": prompt}])
                said = (reply.choices[0].message.content or "").strip()
            except Exception as exc:
                print(f"      question {qi} failed: {type(exc).__name__}", file=sys.stderr)
                return None
            # The label is an integer; the model sometimes wraps it in a sentence despite being
            # asked not to. The first integer is taken, and a reply with no integer scores zero
            # rather than being dropped -- an unusable answer is a wrong answer here.
            digits = re.findall(r"\d+", said)
            read = 1.0 if digits and digits[0] == gold else 0.0
            return bm25, read, oracle, len(inside)

        with ThreadPoolExecutor(max_workers=args.workers) as pool:
            rows = [r for r in pool.map(one, enumerate(zip(questions, golds))) if r]
        if not rows:
            print(f"  {size:>14}{k:>5}   no rows scored")
            continue
        n = len(rows)
        totals = [sum(r[i] for r in rows) / n for i in range(3)]
        seen = sum(r[3] for r in rows) / n
        print(f"  {size:>14}{k:>5}{seen:>15.0f}{totals[0]:>14.3f}{totals[1]:>9.3f}"
              f"{totals[2]:>8.3f}" + (f"   ({len(questions) - n} failed)" if n < len(questions) else ""))

    print("\n  BM25 best-in is E51's modelled reader; `reader` is a real one on the same evidence.")
    print("  If the large-record reader closes the gap, E51 is a prompt finding, not a retrieval one.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
