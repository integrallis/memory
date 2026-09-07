# Benchmark results

Chronological index. Every retained result records the question and pass condition *before* tuning,
the exact setup, and what changed as a consequence — including "nothing", which is a legitimate and
common outcome.

| date | what | outcome |
|---|---|---|
| 2026-09-07 | [Qwen hybrid composition and background prefill](2026-09-07-qwen-hybrid-prefill/README.md) | Qwen 0.6B chat + Qwen 1.7B tools passed 5/5 with isolated KV lineages. Eager prefill reduced first-switch latency but did not beat the best no-background total, so it remains opt-in and no composite recipe ships yet. |
| 2026-09-06 | [Small-model runtime composition](2026-09-06-runtime-composition/README.md) | Qwen alone passed 5/5 with and without constrained tool decoding. Qwen + Needle fell to 2/5; independent session metrics showed that no KV state crossed model identities. Stop before composite packaging. |
| 2026-09-02 | [LongMemEval-S full set, sharded](2026-09-02-longmemeval-full/README.md) | Hybrid confirmed on conversation (+0.047 recall); k=1 confirmed at ~500 candidates (+0.062 MRR over k=60); recency decay does nothing; over-fetch flips sign vs QA sets; embeddings bit-deterministic across machines. 4-box fleet EUR 2.35, deleted after verification. |
| 2026-09-02 | [Retrieval ablations on published datasets](2026-09-01-retrieval-ablation-vps/README.md) | **Rank-fusion k changed 60 → 1** — better or equal on both metrics on all three datasets, worse on none. Hybrid retrieval kept: MuSiQue alone said to delete it, the other two datasets said the opposite. Floor, over-fetch and diversity not decidable; unchanged. |
| 2026-09-01 | [Retrieval floor and function-word sweep](2026-09-01-retrieval-floor-sweep.md) | Similarity floor alone never prevents a false answer; combined with stop-word removal at floor ≥0.20 it reaches zero false answers at full recall. No defaults changed — corpus too small. **Superseded 2026-09-02:** that corpus was written by the same hand as the system, so its numbers are circular; it is now a smoke test only, and defaults come from published datasets. |

## What is here and what is not

These are **knob-tuning sweeps on small hand-labelled corpora**, run in-process and deterministically
so a retrieval change can be checked in seconds. They are not comparable to published numbers from
other systems and must never be presented as if they were.

Comparable results come from running MemoryAgentBench through its own harness against a server
adapter, which is a separate exercise with its own evidence.


## Lab logs

`EVIDENCE.md` is the register: one row, one claim, one provenance. `lab-logs/` is the narrative —
what was run in what order, what was predicted before the number arrived, what had to be retracted,
and which method failures were hit. A register says what we believe; a log says how we got there
and where the reasoning was weak. Start with `lab-logs/2026-09-06.md`.
