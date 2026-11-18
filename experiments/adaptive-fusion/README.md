# Adaptive fusion: query-dependent channel weighting (#12)

**Frozen:** 2026-11-17
**Issue:** #12

## Hypothesis

A channel whose top scores are flat (degenerate) is not discriminating and should be
trusted less than a channel whose rank-1 stands clearly apart from rank-2. Per-query
adaptive weighting improves over fixed RRF and additive fusion on datasets where one
retriever is noisy.

## Decision rule

- Ships if recall@k and MRR on LongMemEval-S rise outside the run-to-run interval (n=3)
  compared to fixed RRF k=1 baseline, and does not lose on LoCoMo outside the interval.
- Null if it loses outside the interval on either dataset.

## Kill criteria

- Recall@k or MMR down > 3% on LongMemEval-S vs fixed RRF baseline.
- Any dataset drops outside the interval.

## Arms

| Arm | Fusion | Notes |
|-----|--------|-------|
| 0 | RRF k=1 | Baseline (current default) |
| 1 | ADDITIVE | Score-normalised additive (#71) |
| 2 | ADAPTIVE | Query-dependent weighting (#12) |
| 3 | semantic-only | Upper bound for embedder quality |

## Metrics

- Recall@k (k=5, 10, 20) on LongMemEval-S
- MRR on LongMemEval-S
- Recall and MRR on LoCoMo-10
- Per-query channel weights (mean, stddev, distribution)

## Data sources

- LongMemEval-S (n=200)
- LoCoMo-10 (open-domain + multi-hop categories)
- HotpotQA and 2WikiMultihopQA (QA sets, budget-matched)

## Configuration

- `RetrievalSettings.fusionType`: RRF | ADDITIVE | ADAPTIVE
- `RetrievalSettings.fusionSmoothing`: 60 (RRF only)
- Budget-matched: tokens within 5% across arms

## Algorithm

Per-channel weight = `(top_score - second_score) / (top_score - min_score)`.
- Flat distribution (all equal) → weight 0
- Single-item list → weight 1
- Clear rank-1 separation → weight close to 1

Weights normalised to sum to 1. If all weights are 0, fallback to equal weights on
non-empty channels.

Fused score = Σᵢ (weightᵢ × normalised_scoreᵢ).

## Notes

- The weight is computed from the retriever's raw scores, not ranks.
- Normalisation per channel is min-max to [0, 1].
- The algorithm is stateless: a new query produces new weights from its own distributions.
