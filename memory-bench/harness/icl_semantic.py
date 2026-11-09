"""The record-size sweep on a DENSE channel, so E51 stops being a lexical-only result.

E51, E53 and E55 are all BM25. The standing caveat on all three is that a dense retriever might
behave differently over long records — averaging a record's meaning could blur the useful line, or
could summarise the neighbourhood usefully, and nothing decides between those without measuring.

This runs the identical budget-matched protocol with OpenAI embeddings. That is deliberately *not*
our in-process embedder: `RecordSizeSweep` covers gemma-300m and is the arm that speaks for our
default. This one is the strong-embedder end of the ladder, which matters because E1 and E9 already
established that the strong end behaves differently from the weak end — fusion helps at 22M and
300M and turns harmful at 3-small and 3-large. A record-size result that held only for a weak
embedder would be a much smaller finding, so the strong end is the one worth testing first.

Same scoring as `icl_granularity.py`: best-in-record, which E56 measured to be a floor on a real
reader rather than a ceiling, and a majority vote over everything inside the retrieved records.

    python icl_semantic.py --model openai:text-embedding-3-small --source icl_banking77_5900shot_balance

The embedder is local:<id> on $MEMORY_BENCH_LOCAL_BASE_URL or hosted by opt-in (openai:<id>); unset,
the local $MEMORY_BENCH_LOCAL_EMBED_MODEL or a refusal (#255).
"""

import argparse
import model_ids
import sys
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

import numpy as np
from datasets import load_dataset

from icl_granularity import chunk_examples, parse_examples


def embed_all(client, model, texts, workers=8, batch=256):
    """Every text embedded once, in order, with the batches issued concurrently."""
    batches = [texts[i:i + batch] for i in range(0, len(texts), batch)]

    def run(index):
        reply = client.embeddings.create(model=model, input=batches[index])
        return index, [d.embedding for d in reply.data]

    out = [None] * len(batches)
    with ThreadPoolExecutor(max_workers=workers) as pool:
        for index, vectors in pool.map(run, range(len(batches))):
            out[index] = vectors
    return [v for chunk in out for v in chunk]


def normalise(vectors):
    """A unit-normalised matrix, so cosine is one matrix product.

    numpy rather than list comprehensions, and not as a style preference: ranking 100 queries
    against 5,897 candidates at 1,536 dimensions is about 900 million multiply-adds, which pure
    Python does not finish inside a ten-minute timeout. The first version of this file timed out
    on arithmetic while the API calls it was blamed on had already returned.
    """
    matrix = np.asarray(vectors, dtype=np.float32)
    norms = np.linalg.norm(matrix, axis=1, keepdims=True)
    norms[norms == 0.0] = 1.0
    return matrix / norms


def rank(query, candidates):
    """Candidate indices, most similar first."""
    return np.argsort(-(candidates @ query))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", default="icl_banking77_5900shot_balance")
    ap.add_argument("--questions", type=int, default=100)
    ap.add_argument("--examples", type=int, default=0, help="cap the corpus; 0 uses all of it")
    ap.add_argument("--sizes", default="16,64,256,1000")
    ap.add_argument("--budget", type=int, default=1000)
    ap.add_argument("--model", default=None, type=model_ids.option("--model", dated=False),
                    help="the embedder: local:<id>, or hosted by opt-in (the measured arm: "
                         "openai:text-embedding-3-small); unset, $MEMORY_BENCH_LOCAL_EMBED_MODEL or a refusal")
    args = ap.parse_args()
    model_ids.resolve_args(args, model=("--model", "embedding"))
    client = model_ids.client(args.model)

    sample = next(s for s in load_dataset("ai-hyz/MemoryAgentBench", split="Test_Time_Learning")
                  if s["metadata"]["source"] == args.source)
    examples, skipped = parse_examples(sample["context"])
    if args.examples:
        examples = examples[: args.examples]
    questions = list(sample["questions"])[: args.questions]
    golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]
    sizes = [int(x) for x in args.sizes.split(",")]

    print(f"{args.source}: {len(examples):,} examples ({skipped} unparsed), "
          f"{len(questions)} questions, {args.model}, budget {args.budget} tokens")

    example_vectors = normalise(embed_all(client, args.model, [t for t, _ in examples]))
    query_vectors = normalise(embed_all(client, args.model, questions))
    global_ranking = [rank(q, example_vectors) for q in query_vectors]

    print(f"\n  {'tokens/record':>14}{'records':>10}{'k':>6}{'examples seen':>16}"
          f"{'best-in':>10}{'majority':>10}")
    for size in sizes:
        chunks = chunk_examples(examples, tokens_per_chunk=size, stride=max(1, int(size * 0.9)))
        rendered = ["\n\n".join(f"{examples[i][0]}\nlabel: {examples[i][1]}" for i in c)
                    for c in chunks]
        record_vectors = normalise(embed_all(client, args.model, rendered))
        k = max(1, args.budget // size)

        best = major = seen = 0
        for qi, gold in enumerate(golds):
            top = rank(query_vectors[qi], record_vectors)[:k]
            inside = {j for c in top for j in chunks[c]}
            seen += len(inside)
            for candidate in global_ranking[qi]:
                if candidate in inside:
                    best += 1 if examples[candidate][1] == gold else 0
                    break
            labels = [examples[j][1] for j in inside]
            if labels and Counter(labels).most_common(1)[0][0] == gold:
                major += 1
        n = len(golds)
        print(f"  {size:>14}{len(chunks):>10,}{k:>6}{seen/n:>16.0f}"
              f"{best/n:>10.3f}{major/n:>10.3f}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
