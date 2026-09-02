# Retrieval sweep — similarity floor and function words

**Date:** 2026-09-01
**What this is:** a knob-tuning sweep on a hand-labelled corpus. **It is not MemoryAgentBench** and
says nothing about how this system compares to any other. Comparable numbers require the official
benchmark through its own harness.

## Question

Two knobs were shipped as guesses and flagged for measurement:

1. What similarity floor should exclude a memory from semantic candidacy? `0.0` was chosen because
   it is the geometric line for orthogonality.
2. Does the deliberately plain tokenizer (no stop-word list) cost anything in practice?

**Pass condition, fixed before running:** a setting that holds recall@3 at its maximum while
reducing false answers.

## Setup

- 10 memories, 10 queries, hand-labelled; one query has no correct answer, to test whether the
  system can decline to answer.
- Queries probe paraphrase with no shared vocabulary, exact identifiers, synonyms, and the
  no-answer case.
- Embeddings: All-MiniLM-L6-v2 q4_k_m via ModelJars, 384-d, in-process.
- Retrieval: BM25 + cosine fused by RRF, similarity floor, recency re-rank. k=3.
- Deterministic: fixed corpus, fixed timestamps, no sampling.
- Harness: `memory-bench`, `./gradlew :memory-bench:run`.

## Result

| floor | recall@3 | MRR | false answers |
|---|---|---|---|
| −1.00 | 1.000 | 0.944 | 1 of 1 |
| 0.00 | 1.000 | 0.944 | 1 of 1 |
| 0.10 | 1.000 | 0.944 | 1 of 1 |
| 0.20 | 1.000 | 1.000 | 1 of 1 |
| 0.30 | 1.000 | 0.944 | 1 of 1 |
| 0.40 | 1.000 | 1.000 | 1 of 1 |
| 0.50 | **0.722** | 0.667 | 1 of 1 |

With function words removed from lexical matching:

| floor | recall@3 | MRR | false answers |
|---|---|---|---|
| 0.00 | 1.000 | 0.870 | 1 of 1 |
| 0.20 | 1.000 | 0.926 | **0 of 1** |
| 0.40 | 1.000 | 0.944 | **0 of 1** |

## Findings

1. **The similarity floor never prevents a false answer on its own.** At every floor from −1.0 to
   0.5 the unanswerable query still returned memories. Raising it only destroys recall (0.722 at
   0.50). The floor gates the semantic retriever; the lexical retriever has no equivalent gate, so
   the query reached the results through BM25.
2. **Function words are how it got through.** "orbital mechanics **of** binary stars" matches
   "thirty days **of** purchase". BM25's IDF weights such a match low but does not exclude it, and
   nothing downstream requires a minimum of evidence.
3. **Neither fix works alone; together they do.** Removing function words at floor 0.0 still admits
   the false answer via the semantic side. Floor ≥ 0.20 *with* function words removed gives
   **0 false answers at full recall**.
4. **Recall is insensitive to the floor up to 0.40**, so the floor has considerable headroom before
   it costs anything — on this corpus.
5. MRR moves non-monotonically with the floor (0.944 / 1.000 / 0.944 / 1.000). Filtering changes
   which candidates reach fusion, and that can help or hurt ranking. With 9 scored queries one
   query changing rank moves MRR by ~0.056, so these differences are one query each and should not
   be read as a trend.

## What changed as a result

Nothing yet, deliberately. Ten hand-written queries, labelled by the person tuning against them, is
not enough to set a production default — that would be the decision-on-supposition the plan forbids,
dressed as evidence. Recorded instead:

- A stop-word-filtering tokenizer is worth building as a real option (the `Tokenizer` seam already
  supports it; the sweep used a throwaway list).
- The lexical retriever needs a minimum-evidence rule, or the system can never decline to answer.
- The floor should be revisited on the real benchmark, where "0.2–0.4 is free" can be tested against
  something larger than this.
