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
| E1 | **Hybrid retrieval earns its place *when the embedder is weak* — CONDITION ADDED 2026-09-02.** With the 22M in-process embedder the hybrid wins everywhere measured; with either API oracle on the same questions, **semantic-only beats the hybrid on both metrics** (0.801/0.795 vs 0.775/0.768 at the ceiling). Fusion was compensating for embedder capacity. A fixed hybrid default is wrong at the strong end; adaptive fusion (D1/D2) is now a measured requirement, not a preference. Original finding:  Fusing embeddings with keywords beats embeddings alone on HotpotQA (+0.042 recall) and on 2WikiMultihopQA (+0.005 MRR at equal recall); it loses only on MuSiQue (−0.008). | 3000 queries. Independently corroborated by Agent Zero Memory (arXiv 2608.29606) Table 7, on a different benchmark and metric: no single channel recovers the hybrid. |
| E2 | **Rank-fusion smoothing k=1 beats the inherited k=60** on both metrics, in *both* regimes: three QA sets (10–20 candidates) and LongMemEval (~500 candidates, +0.062 MRR). Monotonic in k throughout. Default changed and confirmed. | 3479 queries across four datasets. |
| E3 | **The similarity floor is flat from −1.0 to about 0.4** and degrades beyond it. The three datasets disagree about the best value by margins (0.003–0.007) smaller than sampling would move. Unchanged at 0.0. | 3000 queries. |
| E4 | **Over-fetch is regime-dependent.** ×1 gains recall on the QA passage sets and *loses* it on LongMemEval (0.701 vs 0.715). A default tuned on one genre flips sign on another. ×4 stands. | 3479 queries. |
| E5 | *(conditional on embedder weakness — see E1)* **Hybrid gains ~2× more on conversation than on QA passages** (+0.047 recall over the better channel at 479 questions), and lexical-only wins MRR (0.643 vs 0.629) — fusion buys recall at a small ranking cost. | LongMemEval-S full set. |
| E6 | **Recency decay does nothing on LongMemEval.** Recall identical at every weight; best MRR with recency off. First timestamped data; matches the field's turn toward query-time range restriction. Default unchanged pending LoCoMo. | 479 questions. |
| E7 | **modeljars embedding is bit-deterministic across machines**: 57,347 texts embedded independently on a shared AMD vCPU (Ashburn) and a dedicated EPYC (Falkenstein) — every vector identical. | Cross-check of overlapping shard caches. |

| E8 | **In-process gemma-300m + hybrid matches the API ceiling's best configuration** — 0.774/0.770 vs 3-large hybrid 0.775/0.768 on identical questions (125-q subset, 119 scored). The JVM-only thesis, measured. Semantic-only ceiling (0.801) remains ~0.03 above; fusion closes it at the gemma rung. | Embedder ladder, 2026-09-02. |
| E9 | **The hybrid-vs-semantic crossover is located**: hybrid adds at 22M (+0.130) and 300M (+0.030 recall), subtracts at 3-small/3-large. Fusion compensates for embedder capacity up through mid-strength models and turns harmful above that. | Same ladder. |

| E10 | **The reference's episodic lifecycle destroys 40% of conversational gold evidence.** LongMemEval timestamp arithmetic (854 gold sessions): 7d TTL kills 40.0%, 30d max kills 11.7%, and the 24h-half-life/0.1-floor pair retires any untouched memory older than ~2.3 days (median gold age is 5d ⇒ score 0.016 vs floor 0.1). TTL damage is a hard bound; ported constants demoted to reference-compat, never defaults for this workload. | Dataset arithmetic, 2026-09-03; live maintenance-vs-recall sweep still owed for the decay side. |

| E11 | **Constructed understanding beats top-k leaves on long-range understanding, by doubling recall.** Same 10 InfBench novels, same entity-grounded prompt, same gpt-4o-mini generator, same published gpt-4o judge; the only variable is whether the answer is written from top-k chunks or from the consolidation tier. Flat: recall 0.106 / precision 0.449 / f1 0.159. Tier: recall 0.231 / precision 0.300 / f1 **0.246**. Recall +118%, f1 +55%, precision −33%. | A/B measured here 2026-09-04, n=10 novels, single run. The precision fall is the predicted cost of summarization and is the Forge verifier's target. Three novels score zero recall, undiagnosed. |
| E12 | **Accurate retrieval, full split: SubEM 0.7885 / F1 0.669 over 2,000 questions** (22 samples), gemma-300m in-process, hybrid RRF k=1, no reranker. Per source: eventqa_65536 0.954, eventqa_131072 0.894, ruler_qa1_197K 0.830, eventqa_full 0.768, ruler_qa2_421K 0.630, longmemeval_s* 0.410. | Measured here 2026-09-04 on the bench box. Comparisons to the benchmark paper's AR averages are directional only — their source mix differs from these 22 samples. |
| E13 | **Our conflict-resolution baseline decomposes into multi-hop 0.067 (n=60) and single-hop 0.333 (n=15, easiest context only)**, not the single 0.120 first reported: the harness took the first five of eight samples, which are four multi-hop plus one single-hop. | Recomputed here from our own results file 2026-09-04, after an aggregate was mistakenly compared against published balanced averages. The imbalance was invisible because the harness does not pin context length. |
| E14 | **Supersession keyed on (subject, predicate) alone is wrong for multi-valued properties**: learning "speaks German" retired "speaks French". Cardinality belongs to the predicate's description, not the instance. | Found here 2026-09-04 by an archetype reading of the model, reproduced by a failing test, fixed, and pinned. |

| E15 | **Fact atomisation without traversal makes multi-hop conflict resolution worse, not better; traversal is what pays it back.** Widened to 3 samples x 25 questions with fresh scopes: **chunks 0.053, facts + two-hop walk 0.187** (SubEM, n=75 each). The single-sample arm that motivated this (n=15) read chunks 0.067 / facts-alone **0.000** / facts+walk 0.400 — the ordering held at wider n, the magnitude did not. Atomisation narrows retrieval: a chunk carries ~50 facts so a top-10 sometimes catches both hops by luck, ten atomic claims almost never do. Extraction and traversal are one technique. | Measured here 2026-09-04 on FactConsolidation mh_6k. **The widening is the lesson**: 0.400 from one sample became 0.187 across three, so the single-sample figure must never be quoted as the effect size. Ingestion order (sequential vs parallel) made no difference. F1 stays terrible in both arms (0.024 graph, 0.012 chunks) — the answer arrives buried in evidence, which is what trunk compaction (row 5t) is aimed at. Ingestion *timings* from this run are polluted: I ran Gradle builds concurrently and drove load to 159. |
| E16 | **Search by memory type filtered after retrieval, so a selective type usually returned nothing.** A page of one type was fetched across all types and then trimmed, yielding whatever of that type out-ranked everything else. Measured: asking for three section summaries over a segment of twenty chapters returned 0 before the fix, 3 after. This is the cause of the three LRU novels at zero recall — their summaries existed, the tier asked by type, and got an empty list, so the model answered from parametric memory. It also caps every tier arm: no sample ever retrieved more than 4 of the 41 summaries requested. | Found here 2026-09-04 by diagnosing why three novels produced identical answers. **The tier-vs-flat result (judged f1 0.246 vs 0.159) was measured through this bug**, with 3 of 10 novels contributing no context — direction stands, margin understates the tier, arm needs re-running. Topics/entities remain post-filtered and under-return the same way. |

| E17 | **Fixing the type post-filter roughly doubled long-range precision and moved recall not at all.** Same novel, same config (section=8/arc=6), only the filter changed: retrieved 2 -> **19**, precision 0.200 -> **0.389**, recall 0.080 -> 0.080, judged f1 0.114 -> 0.133. 19 is now essentially everything obtainable — 440 chunks make ~55 sections, ~9 arcs and 1 global, and the tier requests 1+30+10, so ~20 exist to be had. | Measured here 2026-09-04, n=1 (readiness gate before the ten-sample re-run). **The cap has moved from the filter to the request shape**: the tier asks for 10 of ~55 section summaries, so recall cannot rise however well retrieval works. Raising the section request is a separate arm, deliberately not folded into the re-run, which reproduces the original arm exactly so the numbers stay comparable. |

| E18 | **Predicate fragmentation was real, large, and is now 42% smaller.** A claim is keyed by `(subject, predicate)` compared literally, but only entities were ever normalised. Measured on 25 chunks of FactConsolidation through our own extraction prompt: **109 distinct predicates**, 38 stems with multiple spellings — `married` (10 uses), `married-to` (6), `is-married-to` are three keys for one relation, so a later marriage could not supersede an earlier one and every chain through such a pair broke. Two fixes, measured separately: tightening the extraction instruction alone gives **109 → 69**; morphological canonicalisation on top gives **69 → 63**. Singletons fell 26/109 → 10/69. | Measured here 2026-09-05, one sample, extraction only (no retrieval arm yet). **The prompt is the stronger lever**, and the two are complementary rather than redundant. Canon is deliberately narrow: leading auxiliaries plus only `-of`/`-to`, never `-by`/`-in`/`-at`/`-with`/`-for`, because those mark different relations — a stem merge would fuse `founded-by` with `founded-in`. Validated offline on all 109 before implementation: 36 merges, none of them a fusion it must not make. **Residue is the ambiguous participles** (`born`/`born-in`, `created`/`created-by`) where the bare form does not say its direction; those need a vocabulary, not morphology. No claim yet that any of this moves a benchmark number. |

| E19 | **The mature-library answer to predicate normalisation is worse than 20 lines of affix stripping, measured.** OpenNLP's Porter stemmer (Apache-2.0, in-jar, no models) over our 69 measured predicates: **69 → 66, three merges** (`located`/`location`, `works`/`worked`, `works-in`/`worked-in`) against our canon's 36. It reaches **none** of the synonymy families — `spouse`/`married`, `birthplace`/`born`, `died`/`died-in` all stay separate — and mangles: `founded`→`found` (colliding with an unrelated verb), `died`→`di`, and `employer`→`employ` while `employed-by`→`emploi-by`, so it actively *prevents* a merge naive matching would catch. | Measured here 2026-09-05 by running the cached OpenNLP jar over the predicate list from E18. Stemming solves inflection, which the affix rules already handle; the residue is synonymy, which stemming cannot reach by construction. **A lemmatizer is the wrong tool for this problem**, not merely a weak one. |
| E20 | **Library survey of the base prototype (read, not recalled).** The base used **Stanford CoreNLP 4.5.7** for OpenIE triple extraction, **OpenNLP 2.4.0** for tokenise/sentence-split/NER only, and **JGraphT 1.5.2** for PageRank and graph algorithms. **It had no vetted solution for predicate normalisation either**: `RelationExtractor.normalizePredicate` is a hand-written `if (lower.contains("married") \|\| lower.contains("wed"))` chain over ~20 hardcoded constants, falling back to `lower.replaceAll("\\s+","_")` — more fragile than ours, since `contains("married")` also matches "unmarried". `HybridRelationExtractor` is "29+ regex patterns" with an LLM fallback. | Licenses verified from the published POMs, not recalled: **CoreNLP is GPL-3.0** — a hard blocker for an Apache-2 open-core library. **JGraphT is dual LGPL-2.1/EPL-2.0** — usable as a dependency, but a deliberate decision for the FSL commercial product. OpenNLP is Apache-2.0. **JGraphT is the one worth adopting**, and not for predicates: it addresses the unbounded path enumeration and hub-degree explosion in our hand-rolled `ClaimGraph.walk`, and offers the Personalised PageRank the base used for entity seeding where we substring-match. |

| E21 | **Ordering a walked neighbourhood matters enormously; which centrality does it barely matters.** Real claim graphs extracted from two FactConsolidation samples (498 and 2478 claims). Seeding from the entities a question names, walking 2 hops, then ranking the candidates — answer found in the top 3, of questions where any ordering could find it: **no ordering 0.167 / 0.059**, distance 0.167 / 0.039, betweenness 0.259 / 0.216, degree 0.370 / 0.255, hits-authority 0.463 / 0.373, pagerank 0.630 / 0.412, **katz 0.667 / 0.431**. At @10 the profile inverts and **personalised PageRank wins: 1.000 / 0.882** against pagerank's 0.944 / 0.725. n=54 and n=51. | Measured here 2026-09-05, two samples, replicated ordering. **The 4-7x gap between any ranking and none is the robust finding**; gaps among katz/pagerank/authority are 1-3 questions and are noise. **Betweenness was my hypothesis (bridges should suit multi-hop) and it was refuted on both samples.** PPR's profile — weak at @3, best at @10 — is because it concentrates near the seeds while the answer sits 2 hops out, so 1-hop neighbours crowd the top. PPR costs 12.6ms/query over the neighbourhood against 69ms over the segment. |
| E22 | **My structural objection to PageRank was right about seeding and exactly backwards about ranking.** I argued PageRank is wrong here because it rewards in-degree, and claim-graph objects are *values* (cities, dates), so it ranks values above entities — "close to backwards". True for seeding, where you need to start at the entity the question names. But for ranking *candidate answers* the bias is correct, because answers **are** values. Confirmed by hits-authority (pure pointed-at-ness) also scoring near the top, and by hits-hub scoring below it. | Reasoned from E21's data 2026-09-05. Recorded because the same fact supported opposite conclusions depending on which job was being done, and I stated the first one confidently before measuring the second. |
| E23 | **Reachability, not ranking, is the dominant conflict-resolution bottleneck.** On sample 0: gold answer unreachable within 1 hop for **99 of 100** questions, within 2 hops for 45, within 3 hops for 34. Sample 1 at 2 hops: 46 unreachable. | Measured here 2026-09-05. Every ranking result above is conditioned on the ~55% of questions where the walk reaches the answer at all, so **ranking work is capped at roughly half the questions** while a third remain unreachable even at 3 hops. That residue is extraction coverage and entity/predicate resolution, not traversal — which makes the vocabulary SPI and E18's predicate work the higher-leverage thread. |

## Observed, not yet established

Directional. Do not design on these alone.

| # | Observation | Why it is not yet evidence |
|---|---|---|
| ~~O1′~~ resolved 2026-09-02: semantic 0.544→0.801 on identical questions by swapping the embedder. It was capacity. Remaining question is where reachable in-process rungs land on that curve. Original: | **Our 22M quantized embedder underperforms on dialogue** (semantic 0.584 vs lexical 0.668 at n=479) — but the LongMemEval paper found large dense embedders *beating* BM25 here, so this is embedder capacity, not modality. The 12-question "collapse" and "fusion destroys information" scares were both sample-size artifacts, retired at n=479. | Resolves the old O1/O2. Decides nothing about the ceiling: that is the embedder-ladder run (gate #2). |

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

**D4. The embedder default is the next run, not a deferred choice.** O1′ survived at n=479:
all-MiniLM's weakness on dialogue costs more than any retrieval knob tuned so far, and the
LongMemEval paper's own ablation says a larger embedder reverses it. Gate #2 fires next — the JVM
ladder plus the OpenAI ceiling oracle, budget approved.

**D5. Diversity is untested, not inert.** E-series data shows MMR changing recall by nothing, but
curated candidate sets contain no near-duplicates. Conversational memory accumulates them by
nature — the same preference stated five times across months. Judge it on LongMemEval, or on a
corpus built to contain redundancy, before concluding anything.
