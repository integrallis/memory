# Fusion inputs: additive normalised fusion and entity-index boost (#71)

**Frozen:** 2026-11-15
**Issue:** #71

## Hypothesis

Additive normalised fusion (using retrievers' raw scores) and entity-index boost produce
retrieval rankings measurably different from RRF k=1 on multi-hop QA. Adopt a fusion input
only if it is outside the error interval on two of three protocols with none down.

## Decision rule

- Equal or better accuracy at matched token budget: evaluate for adoption.
- Within error interval on all three: null, RRF stays.
- Down on any protocol without compensating gain: reject.

## Kill criteria

- Cannot reproduce rank monotonicity or score normalisation bounds in unit tests.
- Recall@5 difference < 0.01 on every protocol (no measurable effect).
- Additive fusion introduces score-instability ordering flips on single-retriever mode.

## Arms

| Arm | Fusion | Entity boost | Notes |
|-----|--------|--------------|-------|
| 0 | RRF k=1 | off | Baseline (current default) |
| 1 | Additive normalised | off | Normalises per-list scores to [0,1] and sums |
| 2 | RRF k=1 | on | Entity-index boost as third list fused with RRF |
| 3 | Additive normalised | on | Both new inputs together |

## Metrics

- Recall@5 on LongMemEval-S, LoCoMo, 2WikiMultihopQA
- MRR (mean reciprocal rank) on same
- `stored_records` and `hosted_calls` per 1,000 turns (for efficiency)
- Fusion score distribution: max-min spread per query

## Data sources

- LongMemEval-S (short-context subset, n=200)
- LoCoMo (cross-session subset, n=300)
- 2WikiMultihopQA (multi-hop subset, n=500)

## Configuration

- `RetrievalSettings.fusionType`: RRF | ADDITIVE
- `RetrievalSettings.fusionSmoothing`: 1 (for RRF arm; additive ignores this)
- Entity boost: `sim * 0.5 * 1/(1 + 0.001*(n-1)^2)` where n is entity occurrence count
- Budget-matched: tokens within 5% across arms

## Reproduce

```
./gradlew :memory-bench:run -PbenchArgs="--suite fusion-inputs --arms 0,1,2,3"
```

(Runner does not yet exist; harness code is in `memory-core` module.)

## Notes

- RRF deliberately ignores raw scores because they live on incomparable scales.
- Additive normalisation assumes per-list min/max can be compared; this is a stronger
  assumption than RRF and may fail when one retriever's scores have much tighter spread.
- Entity-index boost (arm 2/3) is blocked pending #66 entity extraction.
