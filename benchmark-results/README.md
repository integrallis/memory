# Benchmark results

Chronological index. Every retained result records the question and pass condition *before* tuning,
the exact setup, and what changed as a consequence — including "nothing", which is a legitimate and
common outcome.

| date | what | outcome |
|---|---|---|
| 2026-09-01 | [Retrieval floor and function-word sweep](2026-09-01-retrieval-floor-sweep.md) | Similarity floor alone never prevents a false answer; combined with stop-word removal at floor ≥0.20 it reaches zero false answers at full recall. No defaults changed — corpus too small. |

## What is here and what is not

These are **knob-tuning sweeps on small hand-labelled corpora**, run in-process and deterministically
so a retrieval change can be checked in seconds. They are not comparable to published numbers from
other systems and must never be presented as if they were.

Comparable results come from running MemoryAgentBench through its own harness against a server
adapter, which is a separate exercise with its own evidence.
