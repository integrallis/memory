# State of evidence

What retrieval measurement has established, what it has only suggested, and what it has ruled out.
Updated as runs land. Every row says how much data stands behind it, because that is the difference
between a finding and an anecdote.

Nothing here comes from the hand-written corpus in `memory-bench`, whose labels were written by the
same hand as the system and can therefore only detect change, never establish quality.

## Established

Measured on published datasets, 1000 queries each, across three datasets that agree.

| # | Finding | Evidence |
|---|---|---|
| E1 | **Hybrid retrieval earns its place.** Fusing embeddings with keywords beats embeddings alone on HotpotQA (+0.042 recall) and on 2WikiMultihopQA (+0.005 MRR at equal recall); it loses only on MuSiQue (−0.008). | 3000 queries. Independently corroborated by Agent Zero Memory (arXiv 2608.29606) Table 7, on a different benchmark and metric: no single channel recovers the hybrid. |
| E2 | **Rank-fusion smoothing k=1 beats the inherited k=60**, on both metrics, on all three datasets, worse on none, monotonic in k. Default changed. | 3000 queries. Note the SOTA system uses k=60 over three channels at corpus scale — a different regime, see O3. |
| E3 | **The similarity floor is flat from −1.0 to about 0.4** and degrades beyond it. The three datasets disagree about the best value by margins (0.003–0.007) smaller than sampling would move. Unchanged at 0.0. | 3000 queries. |
| E4 | **Over-fetch is a genuine trade, not an error.** Fetching ×1 rather than ×4 gains ~0.01 recall and costs ~0.003 MRR, consistently on all three. Left at 4 — the evidence does not say which side to prefer. | 3000 queries. |

## Observed, not yet established

Directional. Do not design on these alone.

| # | Observation | Why it is not yet evidence |
|---|---|---|
| O1 | **Embeddings collapse on conversational memory.** LongMemEval semantic recall 0.583 against 0.633–0.838 on the retrieval sets, while its lexical recall (0.792) is unremarkable next to HotpotQA (0.826). So it is embeddings failing, not keywords excelling. | 12 questions, **13 gold turns**. A run at 150 questions is in flight. |
| O2 | **Fusion can destroy information.** On LongMemEval the hybrid scored MRR 0.625 against lexical-only 0.688 — fusing a weak channel into a strong one made the result worse. | Same 12 questions. |
| O3 | **k=1 may be a function of candidate-set size rather than a constant.** Our sets hold 10–20 candidates; LongMemEval holds ~500 turns, and the SOTA system fuses at k=60 over corpus-scale channels. | The fusion sweep on LongMemEval is in the run now in flight. If k=1 stops winning there, E2 must be re-derived rather than carried. |
| O4 | **Recency helps at a much lower weight than our default.** Best MRR at weight 0.5 (0.663) against recency-off (0.618); our default is 0.8. Non-monotonic across the sweep, which is what noise looks like. | 12 questions. First data of any kind on this: the retrieval sets carry no timestamps, so every prior recency number was "no data" and not "no effect". |

## Ruled out

Hypotheses tested here and found false. Recorded because the cost of re-proposing them is higher
than the cost of the line.

| # | Hypothesis | How it failed |
|---|---|---|
| R1 | *The lexical channel's value tracks how many query terms literally appear in the answer.* | Ordered perfectly across the first three datasets (0.589 / 0.724 / 0.776 against −0.008 / 0.000 / +0.042), then failed at the fourth: LongMemEval has the second-lowest overlap (0.626) and by far the largest lexical advantage (+0.209). |
| R2 | *…tracks IDF-weighted overlap against the query's own candidate set.* | Recomputed with term rarity weighted per candidate set. Same failure: LongMemEval 0.543, second lowest, largest advantage. |
| R3 | *The LongMemEval semantic collapse is our own truncation artifact.* | The answering turns are **shorter** than the rest (median 277 against 427 characters) and were shortened **less often** (7.7% against 21.9%). Truncation degraded the distractors, which if anything flatters recall. The collapse is real. |

## What this says about the design

**D1. Adaptive fusion, weighted by the channels themselves — not by a corpus statistic.** R1 and R2
are the argument. Two reasonable a-priori proxies for "when do keywords help" both ordered three
datasets correctly and both broke on the fourth. That is evidence against hand-designing the gate
from corpus features, and for deriving it from each channel's own score distribution for this
query — how peaked it is, how far rank 1 stands above rank 2. The channels know something our
statistics do not.

**D2. Any fusion scheme must be able to degenerate to a single channel.** O2 is the requirement:
RRF has no way to express "this channel is far more trustworthy here", so it averages a good
ranking towards a bad one. E2 and O2 are plausibly the same phenomenon — k=1 wins precisely
because it is the crudest available way of trusting rank-1 agreement, which is what a confident
channel produces. Adaptive weighting is the principled version of the same correction.

**D3. Defaults are currently being set on the wrong genre.** Three of the four datasets are
encyclopedic passage retrieval; the product is conversational memory. LongMemEval is the only one
resembling the target workload and it is where the current defaults look worst. **Weight the
conversational sets above the QA retrieval sets when setting a default**; the retrieval sets are
controls, not the target.

**D4. The embedder default is a live risk, not a deferred choice.** If O1 survives at scale, then
all-MiniLM handling dialogue poorly costs more than any retrieval knob we have tuned. That is gate
#2 in the plan register and it should move up.

**D5. Diversity is untested, not inert.** E-series data shows MMR changing recall by nothing, but
curated candidate sets contain no near-duplicates. Conversational memory accumulates them by
nature — the same preference stated five times across months. Judge it on LongMemEval, or on a
corpus built to contain redundancy, before concluding anything.
