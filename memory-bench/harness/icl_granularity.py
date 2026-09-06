"""Does the unit we STORE match the unit we RETRIEVE? Measured on in-context-learning splits.

Every retrieval measurement on this project so far has been taken on Conflict_Resolution, whose
records are prose chunks and whose questions need multi-hop reasoning over extracted facts. That
regime confounds two things it cannot separate: how good retrieval is, and how good extraction and
reading are. Test_Time_Learning's ICL sources separate them, which is why this experiment is here.

An ICL sample is ~6,000 labelled examples — a one-line utterance and an integer class — and the
questions are new utterances whose gold answer is the class. There is no reasoning to do and no
prose to read: answer with the class of the nearest labelled example and you are correct or you
are not. So accuracy here IS retrieval accuracy, with nothing else mixed in, on five label sets
that have nothing to do with Wikidata triples.

It also asks the question the CR work could not. Our ingest chunks at 1,000 tokens with a 900
stride, which packs dozens of labelled examples into a single record. A retrieved chunk is
then forty examples with forty different labels, and the reader must find the right one inside it.
The hypothesis this tests is that **retrieval granularity, not retrieval quality, is what fails**:
the same index that scores well over one-example records scores badly over chunks holding the same
text, because the unit stored is not the unit asked for.

Three readers are scored over the chunked index, because "a chunk was retrieved" does not say what
a model then does with it:

  majority   the reader takes the most common label in the retrieved chunks — a reader that cannot
             tell the examples apart
  best-in    the reader picks the single most similar example inside the retrieved chunks. This
             was written as an upper bound on any prompt and E56 measured it to be the opposite:
             a real reader beats it by 0.11 to 0.25, because it ranks within the retrieved set
             using the same BM25 the index does. Read it as a floor on the reader, not a ceiling.
  oracle     the correct label if it appears anywhere in the retrieved chunks — not achievable,
             but it separates "retrieval missed it" from "the reader could not find it"

BM25 only, and BM25 approximated: this mirrors Bm25TextIndex (k1=1.2, b=0.75, lowercased word
segmentation, no stemming or stop-words) in Python rather than calling it, so it runs offline in
seconds with no server, no embedder and no model. That makes it a lexical-channel measurement, not
a whole-system one; the semantic channel is a separate arm and is not measured here.

    python icl_granularity.py                    # all five ICL sources
    python icl_granularity.py banking77 --k 1,3,5,10
"""

import argparse
import math
import re
from collections import Counter, defaultdict

from datasets import load_dataset

K1, B = 1.2, 0.75
WORD = re.compile(r"[^\W\d_]+|\d+(?:[.,]\d+)*")


def tokenize(text):
    return WORD.findall(text.lower())


class Bm25:
    """Okapi BM25 with the IDF hoisted out of the candidate loop.

    The hoist is not an optimisation detail worth restating for its own sake — computing IDF per
    (query term, candidate) is exactly the defect that made one benchmark arm take 21,922ms per
    query at 8,000 records instead of 28ms, and it is written this way so the Python cannot drift
    back into the shape the Java was fixed out of.
    """

    def __init__(self, docs):
        self.docs = [tokenize(d) for d in docs]
        self.lengths = [len(d) for d in self.docs]
        self.avg = sum(self.lengths) / max(1, len(self.docs))
        self.postings = defaultdict(list)
        for i, doc in enumerate(self.docs):
            for term, freq in Counter(doc).items():
                self.postings[term].append((i, freq))

    def search(self, query, k):
        n = len(self.docs)
        scores = defaultdict(float)
        for term in set(tokenize(query)):
            posting = self.postings.get(term)
            if not posting:
                continue
            idf = math.log(1.0 + (n - len(posting) + 0.5) / (len(posting) + 0.5))
            for i, freq in posting:
                norm = self.lengths[i] / self.avg
                scores[i] += idf * (freq * (K1 + 1.0)) / (freq + K1 * (1.0 - B + B * norm))
        return sorted(scores, key=scores.get, reverse=True)[:k]


def parse_examples(context):
    """Every (text, label) in the context, in order.

    The format is an utterance, then a `label: N` line, then a blank line. Anything that does not
    match that is counted and reported rather than dropped quietly — a parser that silently keeps
    80% of a corpus produces a number that looks like a retrieval result and is a parsing result.
    """
    examples, skipped = [], 0
    for block in context.split("\n\n"):
        block = block.strip()
        if not block:
            continue
        m = re.search(r"(?m)^label:\s*(\S+)\s*$", block)
        if not m:
            skipped += 1
            continue
        text = block[: m.start()].strip()
        if text:
            examples.append((text, m.group(1)))
        else:
            skipped += 1
    return examples, skipped


def chunk_examples(examples, tokens_per_chunk=1000, stride=900):
    """The same examples as the server would store them: 1,000-token windows, 900-token stride.

    Token counts are word counts here rather than BPE. The difference changes how many examples
    land in a chunk by a few, and changes nothing about the effect being measured.
    """
    rendered = [f"{text}\nlabel: {label}" for text, label in examples]
    sizes = [len(tokenize(r)) for r in rendered]
    chunks, start = [], 0
    while start < len(rendered):
        end, total = start, 0
        while end < len(rendered) and total + sizes[end] <= tokens_per_chunk:
            total += sizes[end]
            end += 1
        end = max(end, start + 1)
        chunks.append(list(range(start, end)))
        if end >= len(rendered):
            break
        # Advance by the stride, in examples rather than tokens, so chunks overlap the way the
        # server's do.
        advance, moved = start, 0
        while advance < end and moved + sizes[advance] <= stride:
            moved += sizes[advance]
            advance += 1
        start = max(advance, start + 1)
    return chunks


def run(sample, source, ks):
    examples, skipped = parse_examples(sample["context"])
    questions = list(sample["questions"])
    golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]]

    per_example = Bm25([t for t, _ in examples])
    chunks = chunk_examples(examples)
    per_chunk = Bm25(["\n\n".join(f"{examples[i][0]}\nlabel: {examples[i][1]}" for i in c)
                      for c in chunks])

    print(f"\n=== {source}")
    print(f"    {len(examples):,} labelled examples ({skipped} blocks unparsed), "
          f"{len(set(l for _, l in examples))} classes, {len(questions)} questions")
    print(f"    chunked into {len(chunks):,} records of ~{len(examples)/len(chunks):.0f} examples each")
    print(f"    {'k':>4}  {'one-example records':>20}  {'chunks: majority':>17}"
          f"  {'chunks: best-in':>16}  {'chunks: oracle':>15}")

    rows = []
    for k in ks:
        hit = Counter()
        for question, gold in zip(questions, golds):
            # One example per record: the label of the nearest, or a vote among the nearest k.
            near = [examples[i][1] for i in per_example.search(question, k)]
            if near and Counter(near).most_common(1)[0][0] == gold:
                hit["example"] += 1

            inside = [j for c in per_chunk.search(question, k) for j in chunks[c]]
            if inside:
                labels = [examples[j][1] for j in inside]
                if Counter(labels).most_common(1)[0][0] == gold:
                    hit["majority"] += 1
                # "Best inside the retrieved chunks" scored with the same similarity the index
                # uses, restricted to what the chunks contained — a reader that reads perfectly
                # cannot beat the ranking function it is standing in for.
                within = set(inside)
                ranked = [i for i in per_example.search(question, len(examples)) if i in within]
                if ranked and examples[ranked[0]][1] == gold:
                    hit["bestin"] += 1
                if gold in labels:
                    hit["oracle"] += 1
        n = len(questions)
        rows.append((k, hit["example"] / n, hit["majority"] / n, hit["bestin"] / n, hit["oracle"] / n))
        print(f"    {k:>4}  {hit['example']/n:>20.3f}  {hit['majority']/n:>17.3f}"
              f"  {hit['bestin']/n:>16.3f}  {hit['oracle']/n:>15.3f}")
    return rows


def sweep(sample, source, sizes, k):
    """Accuracy against record size, so the finding is a curve and not a verdict on chunking.

    A single comparison of "one example" against "1,000 tokens" cannot distinguish two very
    different claims: that packing records is harmful, or that 1,000 is simply too large. Those
    imply different fixes — one says segment on natural boundaries, the other says tune a number —
    so the sweep is run rather than the binary.
    """
    examples, _ = parse_examples(sample["context"])
    questions = list(sample["questions"])
    golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]]
    per_example = Bm25([t for t, _ in examples])
    ranked_all = {q: per_example.search(q, len(examples)) for q in questions}

    print(f"\n--- {source}: accuracy against record size, k={k}")
    print(f"    {'tokens/record':>14}{'examples/record':>17}{'records':>9}"
          f"{'best-in-chunk':>15}{'majority':>10}")
    for size in sizes:
        chunks = chunk_examples(examples, tokens_per_chunk=size, stride=max(1, int(size * 0.9)))
        index = Bm25(["\n\n".join(f"{examples[i][0]}\nlabel: {examples[i][1]}" for i in c)
                      for c in chunks])
        best = major = 0
        for question, gold in zip(questions, golds):
            inside = {j for c in index.search(question, k) for j in chunks[c]}
            if not inside:
                continue
            ranked = [i for i in ranked_all[question] if i in inside]
            if ranked and examples[ranked[0]][1] == gold:
                best += 1
            labels = [examples[j][1] for j in inside]
            if Counter(labels).most_common(1)[0][0] == gold:
                major += 1
        n = len(questions)
        print(f"    {size:>14}{len(examples)/len(chunks):>17.1f}{len(chunks):>9}"
              f"{best/n:>15.3f}{major/n:>10.3f}")


def budgeted(sample, source, sizes, budget):
    """The same sweep at a fixed token budget instead of a fixed k — the comparison that decides.

    At fixed k, small records are handed a smaller prompt than large ones, so the sweep flatters
    them and measures two things at once. What a deployment actually holds fixed is the context it
    can afford, so k is derived from the budget: sixty-six one-example records or a single
    1,000-token chunk, both about 1,000 tokens of prompt.

    Under that constraint the question sharpens into: given a fixed amount of text, does the
    RETRIEVAL UNIT determine how much of that text is worth having? A chunk is retrieved for its
    aggregate overlap with the query and then spends the budget on everything that happened to sit
    beside the useful line.
    """
    examples, _ = parse_examples(sample["context"])
    questions = list(sample["questions"])
    golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]]
    per_example = Bm25([t for t, _ in examples])
    ranked_all = {q: per_example.search(q, len(examples)) for q in questions}

    print(f"\n--- {source}: accuracy at a fixed {budget}-token budget")
    print(f"    {'tokens/record':>14}{'records read':>14}{'examples seen':>15}"
          f"{'best-in':>9}{'oracle':>8}{'majority':>10}")
    for size in sizes:
        chunks = chunk_examples(examples, tokens_per_chunk=size, stride=max(1, int(size * 0.9)))
        index = Bm25(["\n\n".join(f"{examples[i][0]}\nlabel: {examples[i][1]}" for i in c)
                      for c in chunks])
        k = max(1, budget // size)
        best = major = oracle = seen = 0
        for question, gold in zip(questions, golds):
            inside = {j for c in index.search(question, k) for j in chunks[c]}
            if not inside:
                continue
            seen += len(inside)
            ranked = [i for i in ranked_all[question] if i in inside]
            if ranked and examples[ranked[0]][1] == gold:
                best += 1
            labels = [examples[j][1] for j in inside]
            if Counter(labels).most_common(1)[0][0] == gold:
                major += 1
            if gold in labels:
                oracle += 1
        n = len(questions)
        print(f"    {size:>14}{k:>14}{seen/n:>15.0f}"
              f"{best/n:>9.3f}{oracle/n:>8.3f}{major/n:>10.3f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("sources", nargs="*", help="substring match on the source name")
    ap.add_argument("--k", default="1,3,5,10")
    ap.add_argument("--sweep", default="", metavar="SIZES",
                    help="comma-separated tokens-per-record, e.g. 16,32,64,128,256,1000")
    ap.add_argument("--budget", type=int, default=0,
                    help="run the sweep at this fixed token budget, deriving k from record size")
    args = ap.parse_args()
    ks = [int(x) for x in args.k.split(",")]

    data = list(load_dataset("ai-hyz/MemoryAgentBench", split="Test_Time_Learning"))
    for sample in data:
        meta = sample["metadata"]
        source = meta.get("source") if isinstance(meta, dict) else str(meta)
        if not source or not source.startswith("icl_"):
            continue
        if args.sources and not any(s in source for s in args.sources):
            continue
        if args.sweep and args.budget:
            budgeted(sample, source, [int(x) for x in args.sweep.split(",")], args.budget)
        elif args.sweep:
            sweep(sample, source, [int(x) for x in args.sweep.split(",")], ks[0])
        else:
            run(sample, source, ks)


if __name__ == "__main__":
    main()
