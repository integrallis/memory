# Adaptive fusion: query-dependent channel weighting (#12)

**Frozen:** 2026-11-17
**Amended:** 2026-12-06, before any data was taken (see "Amendments")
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
- Single-item list → weight 0 (amended 2026-12-06; was "weight 1")
- Clear rank-1 separation → weight close to 1

Weights normalised to sum to 1. If all weights are 0, fallback to equal weights on
non-empty channels.

Fused score = Σᵢ (weightᵢ × normalised_scoreᵢ).

## Notes

- The weight is computed from the retriever's raw scores, not ranks.
- Normalisation per channel is min-max to [0, 1].
- The algorithm is stateless: a new query produces new weights from its own distributions.

## Amendments

### 2026-12-06: a single-item channel weighs 0

- **What changed.** The Algorithm section said a single-item list gets weight 1. It now says 0.
- **Why.** A lone hit has no score range to judge separation by. `top - min` is 0, so
  `(top - second) / (top - min)` is undefined, and nothing in one score says whether that hit
  stands clear of anything.
- **What the code does.** `AdaptiveFusion` has always weighed such a channel 0. Its comment said
  "fully discriminating", but the `range == 0.0` test runs first and assigns 0. The protocol is
  amended to match the code; the code is not changed to match the protocol.
- **Owner decision.** This follows the owner decision of 2026-12-06 on PR #600.
- **No data affected.** This is amended before any arm ran, so no data was taken under either
  reading.
