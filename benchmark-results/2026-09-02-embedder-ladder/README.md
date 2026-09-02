# Embedder ladder — gate #2, with a ceiling oracle

Status: complete (gemma rung landed 2026-09-02 ~19:23Z; fleet deleted). qwen3-0.6b deferred; granite blocked upstream.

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

## Preflight amendment — gemma-300m fleet (approved 2026-09-02)

```text
Amendment:                     gemma-300m rung on 4 × cpx51 (Ashburn, shared vCPU), sharding the
                               125-question subset. qwen3-0.6b remains deferred (~EUR 20+ on CPU).
Expected:                      ~7 h wall at EUR 0.1338/h each. Maximum authorized spend: EUR 6.
UTC deletion deadline:         2026-09-03T12:00:00Z or on verified evidence copy, whichever first.
                               DELETE, not stop; name+label guards as before.
```

## Results — LongMemEval-S questions 0–124, k=5, identical set per model

Lexical (BM25) is embedder-invariant and identical in every run — the built-in sanity check.

| embedder | semantic-only | hybrid | rrfK=1 → 60 (hybrid MRR) |
|---|---|---|---|
| minilm-l6 22M Q4 (in-process) | 0.544 / 0.482 | **0.674 / 0.623** | 0.623 → 0.528 |
| gemma-300m Q8 (in-process) | 0.744 / 0.715 | **0.774 / 0.770** | 0.770 → 0.642 |
| text-embedding-3-small (API) | **0.772 / 0.756** | 0.750 / 0.733 | 0.733 → 0.623 |
| text-embedding-3-large (API) | **0.801 / 0.795** | 0.775 / 0.768 | 0.768 → 0.662 |
| lexical-only (any) | 0.623 / 0.642 | — | — |

## The product headline

**gemma-300m in-process, hybrid, k=1 — 0.774 recall / 0.770 MRR — matches the frontier API's best
configuration (3-large hybrid: 0.775 / 0.768) on identical questions.** A 300M quantized model
running fully inside the JVM, fused with BM25, concedes nothing measurable to the ceiling on this
task, at zero marginal cost, zero data egress, and bit-deterministic vectors. This is the JVM-only
inference thesis measured rather than asserted. (Semantic-only, 3-large still leads 0.801 vs 0.744
— the fusion is doing real work at the gemma rung, see below.)

Gemma fleet: 4 × cpx51, relaunched 17:35Z after two launch failures (missing marker jars — the
correctness gate this preflight mandates was skipped and would have caught it; then a zsh
word-splitting slip in the rsync). Finished 18:57–19:23Z, ~EUR 1.1 actual. Deleted with guards;
only vectors-bench remains.

## What this overturns and what it settles

1. **The semantic gap was embedder capacity, settled.** Semantic recall rises 0.544 → 0.801 with
   the ceiling model (+0.257) on identical questions. O1′ closed.
2. **"Hybrid earns its place" (E1/E5) is conditional — and the gemma rung locates the boundary.**
   At the 22M and 300M in-process rungs the hybrid adds (+0.130 and +0.030 recall, +0.055 MRR at
   gemma); at both API rungs it subtracts. The crossover sits between gemma-300m quality and
   3-small quality. The hybrid default is right for the in-process regime we ship and wrong above
   it — adaptive fusion (D1/D2) has a measured boundary to learn, not a taste to encode.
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

