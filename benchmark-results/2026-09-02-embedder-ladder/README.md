# Embedder ladder — gate #2, with a ceiling oracle

Status: preflight written; throughput probe running; no spend yet beyond a sub-cent adapter probe.

## Preflight record

```text
Experiment:                    Does embedder capacity close the semantic-vs-lexical gap on
                               conversational memory (E-series: semantic 0.584 vs lexical 0.668 at
                               n=479 with all-MiniLM 22M Q4)? Ladder: minilm-l6 (measured) →
                               granite-107m → gemma-300m → qwen3-0.6b, all in-process via
                               modeljars; ceiling oracle: OpenAI text-embedding-3-small and
                               -3-large over the documented REST API.
Provider / spend authority:    OpenAI API. Maximum authorized spend: USD 15 (Brian, 2026-09-02).
                               Projected: ~USD 2.30 for both oracle models on a 125-question
                               subset; full-479 only if the subset is decisive and budget allows.
                               No new VPS capacity is authorized for this experiment; JVM rungs run
                               on this workstation and/or vectors-bench (persistent, no
                               incremental cost).
Fixed subset:                  LongMemEval-S questions 0–124 (offset 0, limit 125), identical for
                               every model. A comparison across models is only a comparison if the
                               question set is identical.
Correctness gate:              The minilm-l6 rung re-run on the subset must reproduce the recorded
                               full-set behaviour directionally (lexical > semantic, hybrid best
                               recall) before any other rung is interpreted.
Stop condition:                A JVM rung projecting past 12 hours of wall-clock on available
                               hardware is deferred and recorded as such, not silently dropped.
Evidence destination:          projects/memory/benchmark-results/2026-09-02-embedder-ladder/
```

## What each outcome would mean

- **Top JVM rung ≈ oracle:** in-process inference concedes nothing on memory retrieval; the
  semantic gap was capacity, and modest capacity suffices. Strongest possible support for the
  JVM-only product thesis — measured, not asserted.
- **Ladder climbs but a gap to the oracle remains:** the gap is the measured price of staying
  local, to be weighed against latency/cost/sovereignty. Honest number for positioning.
- **Even the oracle does not close the gap:** capacity was the wrong explanation; dialogue needs
  indexing structure (fact-augmented keys, expansion) rather than better vectors. Redirect effort.

## Determinism note

The local stack is measured bit-deterministic across machines (57,347 identical vectors,
2026-09-02). The API oracle carries no such guarantee; its cached vectors are the record of what
was measured.

## Results

Pending.
