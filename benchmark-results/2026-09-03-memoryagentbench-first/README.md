# MemoryAgentBench — first apples-to-apples run of memory-server

Status: RUNNING (chain launched 2026-09-03 ~03:40 PT; results land here when complete).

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
