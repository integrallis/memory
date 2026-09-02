# LongMemEval-S, complete set — retrieval ablations on conversational memory

Status: preflight written, nothing provisioned yet.

## Preflight record

Written before any resource is created, per the operations runbook.

```text
Experiment:                    Retrieval ablations (retrievers, rank-fusion smoothing, recency,
                               similarity floor, over-fetch) over the complete LongMemEval-S set,
                               500 questions, ~250,000 conversational turns. Resolves the three
                               open observations O1 (do embeddings collapse on dialogue), O3 (does
                               k=1 survive at ~500-candidate sets, or is it an artifact of small
                               candidate sets), and O4 (recency weight — first data of any kind,
                               since the retrieval sets carry no timestamps).
Provider / region / plan:      Hetzner Cloud, ccx63 (48 dedicated cores, 192 GB), fsn1/nbg1/hel1,
                               whichever the live API reports available. NEW temporary server.
Expected hourly and minimum:   EUR 1.6138/hour gross, resolved live 2026-09-02. No minimum term;
                               Hetzner bills hourly with no floor.
Maximum authorized spend:      EUR 9.68 (6 hours). Approved by Brian 2026-09-02. If live pricing
                               exceeds EUR 1.6138/hour, stop before creation and re-ask.
UTC creation deadline:         2026-09-02T12:00:00Z. Do not create after this without re-asking.
UTC deletion deadline:         2026-09-02T18:00:00Z, or immediately after evidence is copied and
                               its SHA-256 verified, whichever is sooner. DELETE, not stop.
Correctness gate:              Dataset SHA-256 must verify on the host and the full test suite must
                               pass there before any number is recorded.
Performance gate:              None. This measures retrieval quality, not speed. No timing claim
                               may be drawn from this host.
Stop condition:                Abort and delete if (a) embedding throughput after 20 minutes
                               projects past the 6-hour ceiling, (b) the correctness gate fails, or
                               (c) any single ablation cannot complete.
Local evidence destination:    projects/memory/benchmark-results/2026-09-02-longmemeval-full/
```

## Why a new host rather than vectors-bench

Throughput measured on `vectors-bench` (ccx33, 4 physical cores) is ~3.45 texts/second. The full
set is ~250,000 turns, which is roughly 20 hours there against ~3.5 on 48 cores. Embedding is
embarrassingly parallel — independent texts, one model instance per worker — so cores translate
near-linearly, and this is the one part of the pipeline that does.

`vectors-bench` is persistent infrastructure and is **not** touched by this experiment beyond
holding the partial 150-question run, which is superseded by this one.

The embedding cache is portable and keyed by text digest, so it is copied back afterwards: every
later run over the same corpus, including the embedder comparison for gate #2, reuses it for free.

## What this decides

| Open item | Current state | What this run settles |
|---|---|---|
| O1 | Semantic recall 0.583 on conversational data against 0.633–0.838 on encyclopedic retrieval, while lexical held normal. n=12 questions, 13 gold turns. | Whether embeddings genuinely fail on dialogue. If so, gate #2 (embedder default) outranks every retrieval knob tuned so far. |
| O3 | k=1 beat k=60 unanimously across three retrieval sets with 10–20 candidates each. The SOTA system fuses at k=60 over corpus-scale channels. | Whether k=1 survives at ~500-candidate sets. If not, E2 is a function of candidate-set size rather than a constant and must be re-derived rather than carried. |
| O4 | Best MRR at recency weight 0.5 (0.663) against off (0.618); default is 0.8. Non-monotonic, which is what noise looks like. | The first properly powered recency measurement. Every prior recency number was "no data", not "no effect". |

## Results

Pending.
