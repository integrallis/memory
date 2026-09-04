# MemoryAgentBench — first apples-to-apples run of memory-server

Status: AR, CR, TTL and LRU-flat COMPLETE (JSONs in this directory); LRU tier arm (Stage B) running.

## Preflight record

```text
Experiment:                    First run of our memory-server under the reference system's own
                               MemoryAgentBench harness (run_redis_memory_bench.py, unmodified),
                               to compare against the base's recorded results on the same
                               protocol. Competencies: Accurate_Retrieval and Conflict_Resolution
                               at 5 samples x 15 questions; Test_Time_Learning at 5 x 5 —
                               mirroring the base's own largest recorded runs (its README table
                               is stale; the per-run JSONs are the record).
Arms:                          Ours only, this run. The base's numbers are its OWN Dec-2025
                               recordings (self-run, not re-run by us): AR SubEM 0.54–0.64
                               (n=50–75), TTL 0.32 (n=25), CR 1.00 at n=1 (a demo, not a
                               measurement), LRU SubEM 0 in all 58 runs. A same-harness re-run
                               of the base (Redis + its app) is owed before any strong
                               comparative claim.
Configuration (recorded):      memory-server f816bc3+, embedder=gemma (embeddinggemma-300m q8,
                               in-process), retrieval=hybrid floor=0.00 overFetch=4 rrfK=1
                               recency=w=0.80 diversity=off (boot log). Generator: gpt-4o-mini
                               (the harness default, same as base runs). Chunking: harness's
                               1000-token/100-overlap.
Known protocol divergences:    The harness sends textWeight/vectorWeight (0.7/0.3 for AR) and
                               auto-enables cross-encoder reranking; our server warn-logs and
                               ignores both (RRF fusion, no reranker yet). These are OUR
                               configuration's properties, visible in the server log, not
                               silent switches.
Smoke (plumbing only):         1 sample x 3 questions completed end-to-end: 326 chunks stored
                               (~32.5 min, ~6s/chunk), retrieval + generation + scoring worked.
                               SubEM 2/3 — n=3, not evidence.
Spend:                         gpt-4o-mini generation only, projected < USD 0.5 for ~175
                               questions. Embedding is local (gemma in-process, no egress).
Evidence destination:          this directory (results JSONs + summary tables).
Stop condition:                Server death or harness error aborts the chain; partial
                               competencies are reported as partial, never silently merged.
LRU:                           Deliberately not run — needs RAPTOR-equivalent hierarchy we do
                               not have; the base's own LRU SubEM never left 0. Recorded as
                               "not run", not "no effect".

```


## Results — our baselines (measured 2026-09-03)

| axis | protocol | SubEM | token-F1 | judged (official metric) |
|---|---|---|---|---|
| Accurate_Retrieval | 5x15, base harness, sequential | **0.720** | 0.503 | n/a (SubEM is the axis metric) |
| Conflict_Resolution | 5x15, base harness, sequential | 0.120 | 0.100 | n/a |
| Test_Time_Learning | 5x5, our harness, box | 0.080 | 0.000 | n/a — but see caveat |
| Long_Range_Understanding (flat arm) | 10 novels x 1, our harness --lru-mode flat, box (gemma x5 pool, gguf.threads=3) | 0.00 (structural) | 0.186 | **f1 0.159** (fluency 1.000, recall 0.106, precision 0.449; gpt-4o judge, published protocol) |

**TTL caveat (measured into the record):** sample 0 is RecSys/ReDial, whose gold answers are
movie IDs while the generator answers with titles — SubEM/F1 structurally cannot score it (the
benchmark's own metric mapping uses Recall@5 for ReDial and EM for the ICL sources). The 0.080
aggregate is therefore a floor under the wrong metric for a fifth of its questions; per-source
scoring is owed before TTL numbers are compared or optimized. Store side was clean: 2,113/2,113
chunks, zero failures.

**The LRU diagnosis, from the judge's two axes:** precision 0.449 — what the flat summaries say
is fairly often supported; recall 0.106 — they cover almost none of the gold key points, with
four of ten novels at recall 0.000. Top-k leaves produce fluent, locally-grounded, globally
blind summaries. That is precisely the failure the consolidation tier targets (coverage), and
the deliberated arm after it targets the other axis (precision under growing coverage).

Store reliability on the right-sized box: 2,205/2,205 chunks, zero failures, ~25-40 chunks/min.

Provenance note: AR and CR ran on the reference harness (sequential); LRU and the TTL re-run use
our ported harness (parallel stores; protocol-identical chunking/scoring/payloads, ledgered in
PORTING.md). The mixed provenance is recorded here rather than hidden.
