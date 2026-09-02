# Embedder ladder — gate #2, with a ceiling oracle

Status: baseline + both oracles measured. Middle JVM rungs pending a placement decision.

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

## Results — LongMemEval-S questions 0–124, k=5, identical set per model

Lexical (BM25) is embedder-invariant and identical in every run — the built-in sanity check.

| embedder | semantic-only | hybrid | rrfK=1 → 60 (hybrid MRR) |
|---|---|---|---|
| minilm-l6 22M Q4 (in-process) | 0.544 / 0.482 | **0.674 / 0.623** | 0.623 → 0.528 |
| text-embedding-3-small (API) | **0.772 / 0.756** | 0.750 / 0.733 | 0.733 → 0.623 |
| text-embedding-3-large (API) | **0.801 / 0.795** | 0.775 / 0.768 | 0.768 → 0.662 |
| lexical-only (any) | 0.623 / 0.642 | — | — |

## What this overturns and what it settles

1. **The semantic gap was embedder capacity, settled.** Semantic recall rises 0.544 → 0.801 with
   the ceiling model (+0.257) on identical questions. O1′ closed.
2. **"Hybrid earns its place" (E1/E5) is conditional, not universal.** At both oracle rungs the
   hybrid is *worse* than semantic-only on both metrics: fusing the now-weaker lexical channel
   subtracts. The hybrid default was compensating for a weak embedder. This is the crossover
   the adaptive-fusion design (D1/D2) predicted — "degenerate to a single channel" is now a
   measured requirement at the model level, not a design taste.
3. **Small-k fusion holds at every quality level** (k=1 ≥ k=10 > k=60 on MRR in all three runs),
   so E2 is not embedder-dependent.
4. **Most of the ceiling is cheap.** 3-small captures 0.772 of 3-large's 0.801; the last rung of
   API quality buys +0.03. The open question is where reachable in-process rungs land on the
   0.544–0.80 curve — which is precisely the deferred middle of the ladder.

## Middle rungs — status and stop-condition decisions

| rung | state |
|---|---|
| granite-107m | **Blocked upstream:** its modeljars marker ships a performance profile from an unrelated model (`yi_coder_1_5b`), so the backend refuses to open it even in isolation. Bug to report against modeljars packaging. |
| gemma-300m | Works; measured 1.65 s/text locally → ~27 h for the subset. Exceeds the 12 h stop condition on local hardware; **deferred pending placement** (fleet-style sharding would be ~4 h / ~EUR 4). |
| qwen3-0.6b | Works; measured ~9.7 s/text → ~160 h locally. **Deferred**; CPU-viable only sharded wide, or on real cores. |

## Spend

OpenAI: two subset embeddings (~40.5k texts after cache reuse, small + large) plus one aborted 26%
run — estimated USD 2.5–3.0 of the USD 15 authorization. Exact figure is on the provider dashboard;
the adapter does not see billing. No VPS spend authorized or made for this experiment.

