"""Record size measured end to end on prose, with a real reader and a real answer.

E53 and E55 measured record size against *containment* on prose, because no model was in the loop.
E56 measured it against a real reader, but on labelled one-liners where the answer is a class id.
This closes the gap: prose haystacks, natural-language questions, gpt-4o-mini writing an answer,
scored with the harness's own SubEM and F1.

It is the owed budget-matched small-chunk arm with our server taken out of it. Retrieval here is
BM25 over the same token windows the harness would store, so what it cannot say is anything about
the hybrid — no embeddings, no fusion, no reranker, no supersession. What it can say is whether the
size of a stored record changes the answer a model writes, which is the question, and it can say it
without provisioning anything.

Budget-matched, as everywhere in this series: k is derived from the record size so every arm reads
about the same number of tokens. At fixed k this comparison inverts, which is why it is not offered.

    python record_size_answers.py --competency Conflict_Resolution --samples 2 --sizes 64,256,1000
"""

import argparse
import sys
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

from datasets import load_dataset

from icl_granularity import Bm25
from record_size_prose import norm, windows

import model_ids

# The base runner's system prompt, ported verbatim (run_memory_bench.answer, line 363). Every
# Conflict_Resolution number this project has ever reported was produced through it.
BASE_SYSTEM = "You are a helpful AI assistant. Answer questions based on the provided context."

# The same job stated so that the context wins. FactConsolidation is built by FALSIFYING Wikidata:
# football originates in Oceania, and the model must say so. Observed 2026-09-06 with the base
# prompt, on a question whose gold WAS in the retrieved context: it answered "Europe". That is the
# reader discarding evidence it was given, and it is not a retrieval failure — so it needs its own
# switch rather than a quiet change, because every earlier number was measured through the other
# one and the two are not comparable unless the difference is named.
COUNTERFACTUAL_SYSTEM = (
    "You are a helpful AI assistant. Answer using ONLY the provided context.\n"
    "The context is authoritative. It may state facts that contradict what you believe to be true "
    "about the real world; where it does, the context is right and your prior knowledge is wrong.\n"
    "If several statements in the context conflict, prefer the one that appears later.\n"
    "Answer with the shortest span that answers the question, and nothing else."
)

# The counterfactual prompt bundles three instructions, and E58 measured the bundle. Each is
# offered alone so the +0.25 can be attributed instead of credited to whichever sentence sounds
# most convincing -- the same per-component rule the retrieval stages are held to.
AUTHORITATIVE = (
    "\nThe context is authoritative. It may state facts that contradict what you believe to be true "
    "about the real world; where it does, the context is right and your prior knowledge is wrong."
)
PREFER_LATER = "\nIf several statements in the context conflict, prefer the one that appears later."
SHORTEST = "\nAnswer with the shortest span that answers the question, and nothing else."
ONLY_CONTEXT = "You are a helpful AI assistant. Answer using ONLY the provided context."

SYSTEMS = {
    "base": BASE_SYSTEM,
    "only-context": ONLY_CONTEXT,
    "authoritative": ONLY_CONTEXT + AUTHORITATIVE,
    "prefer-later": ONLY_CONTEXT + PREFER_LATER,
    "shortest": ONLY_CONTEXT + SHORTEST,
    "counterfactual": COUNTERFACTUAL_SYSTEM,
}


def subem(prediction, gold):
    """The harness's substring match (run_memory_bench.calculate_substring_match)."""
    return 1.0 if gold.strip().lower() in prediction.strip().lower() else 0.0


def f1(prediction, gold):
    """The harness's token F1, including its lack of punctuation normalisation.

    Reproduced faithfully rather than improved. A metric that differs between the offline
    experiment and the arm it is meant to inform produces two numbers that cannot be compared,
    and this exact metric already cost one retracted prediction when "France." scored zero
    against "France".
    """
    p = prediction.strip().lower().split()
    g = gold.strip().lower().split()
    common = Counter(p) & Counter(g)
    overlap = sum(common.values())
    if overlap == 0:
        return 0.0
    precision, recall = overlap / len(p), overlap / len(g)
    return 2 * precision * recall / (precision + recall)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--competency", default="Conflict_Resolution")
    ap.add_argument("--samples", type=int, default=2, help="samples per source")
    ap.add_argument("--questions", type=int, default=50)
    ap.add_argument("--sizes", default="64,256,1000")
    ap.add_argument("--budget", type=int, default=4000)
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot> (the measured "
                         "arm: openai:gpt-4o-mini-2024-07-18); unset, $MEMORY_BENCH_LOCAL_MODEL or a refusal")
    ap.add_argument("--workers", type=int, default=12)
    ap.add_argument("--sources", default="", help="substring filter on the source name")
    ap.add_argument("--prompt", default="base", choices=sorted(SYSTEMS),
                    help="which system prompt reads the evidence")
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model")
    client = model_ids.client(args.model)

    sizes = [int(x) for x in args.sizes.split(",")]
    seen = Counter()
    picked = []
    for sample in load_dataset("ai-hyz/MemoryAgentBench", split=args.competency):
        meta = sample["metadata"]
        source = meta.get("source") if isinstance(meta, dict) else str(meta)
        if args.sources and args.sources not in source:
            continue
        if seen[source] >= args.samples:
            continue
        seen[source] += 1
        picked.append((source, sample))

    total = len(picked) * len(sizes) * args.questions
    print(f"{len(picked)} sample(s) x {len(sizes)} size(s) x {args.questions} question(s) "
          f"= {total} {args.model} calls, prompt={args.prompt}\n")

    for source, sample in picked:
        questions = list(sample["questions"])[: args.questions]
        golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]
        print(f"=== {source}  ({len(sample['context']):,} chars, {len(questions)} questions)")
        print(f"    {'tokens/record':>14}{'records':>10}{'k':>6}{'tokens read':>13}"
              f"{'SubEM':>9}{'F1':>8}{'containment':>13}")

        for size in sizes:
            records = windows(sample["context"], size)
            index = Bm25(records)
            k = max(1, args.budget // size)

            def one(item):
                qi, (question, gold) = item
                found = index.search(question, k)
                context = "\n\n".join(records[j] for j in found)
                contained = 1.0 if norm(gold) in context.lower() else 0.0
                try:
                    reply = client.chat.completions.create(
                        model=args.model, timeout=180, temperature=0.0, max_tokens=2000,
                        messages=[
                            {"role": "system", "content": SYSTEMS[args.prompt]},
                            {"role": "user",
                             "content": f"Context:\n{context}\n\nQuestion: {question}"},
                        ])
                    said = reply.choices[0].message.content or ""
                except Exception as exc:
                    print(f"      question {qi} failed: {type(exc).__name__}", file=sys.stderr)
                    return None
                return subem(said, gold), f1(said, gold), contained, len(context.split())

            with ThreadPoolExecutor(max_workers=args.workers) as pool:
                rows = [r for r in pool.map(one, enumerate(zip(questions, golds))) if r]
            if not rows:
                print(f"    {size:>14}   nothing scored")
                continue
            n = len(rows)
            em = sum(r[0] for r in rows) / n
            score = sum(r[1] for r in rows) / n
            hit = sum(r[2] for r in rows) / n
            read = sum(r[3] for r in rows) / n
            failed = args.questions - n
            print(f"    {size:>14}{len(records):>10,}{k:>6}{read:>13,.0f}"
                  f"{em:>9.3f}{score:>8.3f}{hit:>13.3f}"
                  + (f"   ({failed} failed)" if failed else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
