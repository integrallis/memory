# LongMemEval-S, complete set — retrieval ablations on conversational memory

Status: complete. Evidence verified, fleet deleted.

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

## Deviation from the approved plan

ccx63 was refused: the account's dedicated-core limit is 8, exactly what `vectors-bench` holds, and
ccx53/ccx43 were refused for the same reason (probe instances deleted within seconds). With Brian's
approval the run moved to **4 × cpx51** (16 shared vCPU each, Ashburn — public research data only),
each embedding a disjoint 125-question slice. Probes and fleet all carried the name/label guards.

## Actual spend

Fleet lifetime ~10:41Z–15:05Z, 4 × cpx51 at EUR 0.1338/h ≈ **EUR 2.35**, against the EUR 9.68
ceiling. All four servers deleted after evidence was copied and SHA-256-verified; deletion guarded
by name+label match per server; post-deletion listing shows only `vectors-bench` remaining, zero
orphaned volumes or floating IPs.

## Cross-machine determinism — a result in its own right

Shard 0 (shared AMD vCPU, Ashburn) and `vectors-bench` (dedicated EPYC Milan, Falkenstein)
independently embedded 57,347 overlapping texts. **Every vector is bit-identical** (worst max-diff
0.00e+00). Merging shard caches by concatenation is therefore sound, and the modeljars inference
stack is machine-independent at the bit level for this model — worth knowing before anyone blames a
cross-host discrepancy on hardware.

## A scoring flaw found and corrected

Shards filled themselves to 125 *kept* questions, so a shard that skipped an unlabelled question
read past its boundary into the next shard's records: ~3% of the aggregate was double-counted.
Orderings were unaffected (every configuration saw the same set), but the mean was not a mean over
the dataset. The loader now bounds records scanned, and the final numbers below come from a single
local pass over the merged, determinism-verified cache — 236,520 texts "embedded" in 6 seconds, all
from cache. Shard files are retained under `shards/` as evidence; the corrected run is
`results-full500-local.txt`.

## Results — 479 scored questions (500 minus 21 with no labelled answering turn)

Turn-granularity retrieval, k=5, all-MiniLM-L6-v2 Q4. **Not comparable to published LongMemEval
numbers** (different metric: per-turn `has_answer` recall, no LLM judge).

| config | recall@5 | MRR |
|---|---|---|
| semantic-only | 0.584 | 0.519 |
| lexical-only | 0.668 | **0.643** |
| **hybrid (default)** | **0.715** | 0.629 |
| rrfK=1 (default) | **0.715** | **0.629** |
| rrfK=10 | 0.711 | 0.614 |
| rrfK=60 | 0.697 | 0.567 |
| rrfK=200 | 0.696 | 0.553 |
| recency off / w=1.0 | 0.715 | 0.636 |
| recency w=0.5–0.9 | 0.715 | 0.627–0.631 |
| floor −1.0…0.2 | 0.715 | 0.629 |
| floor 0.4 / 0.5 | 0.695 / 0.680 | ~0.628 |
| overFetch ×1 | 0.701 | 0.622 |
| overFetch ×4 / ×8 | **0.715** | 0.629 / 0.631 |

## What this settles

1. **O3 resolved — k=1 stands, and strengthens.** k=1 beats k=60 by +0.018 recall and **+0.062
   MRR** at ~500-candidate scale; monotonic in k. The per-slice hint that k=10 edged recall did not
   survive aggregation. E2 is confirmed across both regimes; a fine k∈{1..10} sweep is no longer
   worth the time.
2. **O1 resolved, reframed.** Semantic (0.584) trails lexical (0.668) on dialogue — but the
   LongMemEval paper's own ablation found large dense embedders beating BM25 here. So this is
   **our 22M quantized embedder failing on dialogue, not embeddings failing on dialogue.** Gate #2
   (embedder ladder + OpenAI ceiling oracle) is the next run.
3. **O4 resolved — recency decay does nothing.** Recall identical at every weight; best MRR is
   recency **off** (0.636 vs 0.629 at the default 0.8). Consistent with the field: temporal
   questions want query-time range restriction, not a global recency bias. Default unchanged for
   now — one dataset argues for off; LoCoMo gets a vote first.
4. **E4 amended — over-fetch is regime-dependent, not a universal trade.** ×1 won recall on the
   QA passage sets and *loses* it here (0.701 vs 0.715). Defaults set on one genre flip sign on
   another; ×4 stands.
5. **Hybrid confirmed at scale** (+0.047 recall over the better single channel), with the standing
   nuance that lexical-only wins MRR (0.643 vs 0.629) — fusion buys recall at a small ranking
   cost. That is the adaptive-fusion opportunity, quantified.

