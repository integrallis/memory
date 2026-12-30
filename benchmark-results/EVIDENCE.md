# State of evidence

What retrieval measurement has established, what it has only suggested, and what it has ruled out.
Updated as runs land. Every row says how much data stands behind it, because that is the difference
between a finding and an anecdote.

Nothing here comes from the hand-written corpus in `memory-bench`, whose labels were written by the
same hand as the system and can therefore only detect change, never establish quality.

**Model pins.** Every cell measured before 2026-10-31 addressed the hosted reader and the server's
fact extractor by the alias `gpt-4o-mini` (the long-context arm by `gpt-4.1-mini`). An alias is a
pointer the vendor moves without notice, and nothing in those cells recorded what it pointed to on
the day, so they **cannot be retro-pinned**: a difference between one of them and a later cell is
not attributable to the build alone (E110 is the measured case, −3.04 on a frozen build). From
2026-10-31 the harness and the server refuse an alias — `run_memory_bench.py --model`,
`memory.server.facts.model`, `rerank.model` and `summarizer.model` accept only a dated snapshot
such as `gpt-4o-mini-2024-07-18` — the result JSON carries the id the vendor named on every response
(`reader_models_resolved`, `server_config_after.factsModelResolved`), and `preflight.py` reads that
id back before an arm runs. `gpt-4o-mini-2024-07-18` is the only snapshot of that family OpenAI
lists, so it is the snapshot the alias resolved to throughout; that is a statement about the
vendor's catalogue, not a measurement, and it does not make the older cells comparable.

**LongMemEval splits (#78).** Every LongMemEval row names the split it was measured on: S
(`longmemeval_s`), M, or oracle (`longmemeval_oracle.json`, the evidence sessions only). An
oracle-split number is a control and is never tabulated with or averaged with an S number.
`memory-bench/harness/check_evidence_splits.py` checks the rule; rows written before it that name no
split are listed there.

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

| E8 | *(re-qualified on vectors 0.1.32 / models 0.5.9 / modeljars 0.1.73 on 2026-11-01: every line reproduces to within rounding and the gemma vectors are byte-identical — see E111)* **In-process gemma-300m + hybrid matches the API ceiling's best configuration** — 0.774/0.770 vs 3-large hybrid 0.775/0.768 on identical questions (125-q subset, 119 scored). The JVM-only thesis, measured. Semantic-only ceiling (0.801) remains ~0.03 above; fusion closes it at the gemma rung. | Embedder ladder, 2026-09-02. |
| E9 | **The hybrid-vs-semantic crossover is located**: hybrid adds at 22M (+0.130) and 300M (+0.030 recall), subtracts at 3-small/3-large. Fusion compensates for embedder capacity up through mid-strength models and turns harmful above that. | Same ladder. |

| E10 | **The reference's episodic lifecycle destroys 40% of conversational gold evidence.** LongMemEval timestamp arithmetic (854 gold sessions): 7d TTL kills 40.0%, 30d max kills 11.7%, and the 24h-half-life/0.1-floor pair retires any untouched memory older than ~2.3 days (median gold age is 5d ⇒ score 0.016 vs floor 0.1). TTL damage is a hard bound; ported constants demoted to reference-compat, never defaults for this workload. | Dataset arithmetic, 2026-09-03; live maintenance-vs-recall sweep still owed for the decay side. |

| E11 | **Constructed understanding beats top-k leaves on long-range understanding, by doubling recall.** Same 10 InfBench novels, same entity-grounded prompt, same gpt-4o-mini generator, same published gpt-4o judge; the only variable is whether the answer is written from top-k chunks or from the consolidation tier. Flat: recall 0.106 / precision 0.449 / f1 0.159. Tier: recall 0.231 / precision 0.300 / f1 **0.246**. Recall +118%, f1 +55%, precision −33%. | A/B measured here 2026-09-04, n=10 novels, single run. The precision fall is the predicted cost of summarization and is the Forge verifier's target. Three novels score zero recall, undiagnosed. |
| E12 | *(read with E54: the no-memory floor on this split is 0.375, so the retrieval-attributable margin is +0.413, not 0.7885)* **Accurate retrieval, full split: SubEM 0.7885 / F1 0.669 over 2,000 questions** (22 samples), gemma-300m in-process, hybrid RRF k=1, no reranker. Per source: eventqa_65536 0.954, eventqa_131072 0.894, ruler_qa1_197K 0.830, eventqa_full 0.768, ruler_qa2_421K 0.630, longmemeval_s* 0.410. | Measured here 2026-09-04 on the bench box. Comparisons to the benchmark paper's AR averages are directional only — their source mix differs from these 22 samples. |
| E13 | **Our conflict-resolution baseline decomposes into multi-hop 0.067 (n=60) and single-hop 0.333 (n=15, easiest context only)**, not the single 0.120 first reported: the harness took the first five of eight samples, which are four multi-hop plus one single-hop. | Recomputed here from our own results file 2026-09-04, after an aggregate was mistakenly compared against published balanced averages. The imbalance was invisible because the harness does not pin context length. |
| E14 | **Supersession keyed on (subject, predicate) alone is wrong for multi-valued properties**: learning "speaks German" retired "speaks French". Cardinality belongs to the predicate's description, not the instance. | Found here 2026-09-04 by an archetype reading of the model, reproduced by a failing test, fixed, and pinned. |

| E15 | *(contradicted by E71 2026-09-06: measured through the ported reader prompt, which E59 shows discards retrieved evidence. With a reader that uses it, atomisation alone reaches 0.360 on multi-hop and traversal adds 0.065. Re-run owed before this row's conclusion is repeated.)* **Fact atomisation without traversal makes multi-hop conflict resolution worse, not better; traversal is what pays it back.** Widened to 3 samples x 25 questions with fresh scopes: **chunks 0.053, facts + two-hop walk 0.187** (SubEM, n=75 each). The single-sample arm that motivated this (n=15) read chunks 0.067 / facts-alone **0.000** / facts+walk 0.400 — the ordering held at wider n, the magnitude did not. Atomisation narrows retrieval: a chunk carries ~50 facts so a top-10 sometimes catches both hops by luck, ten atomic claims almost never do. Extraction and traversal are one technique. | Measured here 2026-09-04 on FactConsolidation mh_6k. **The widening is the lesson**: 0.400 from one sample became 0.187 across three, so the single-sample figure must never be quoted as the effect size. Ingestion order (sequential vs parallel) made no difference. F1 stays terrible in both arms (0.024 graph, 0.012 chunks) — the answer arrives buried in evidence, which is what trunk compaction (row 5t) is aimed at. Ingestion *timings* from this run are polluted: I ran Gradle builds concurrently and drove load to 159. |
| E16 | **Search by memory type filtered after retrieval, so a selective type usually returned nothing.** A page of one type was fetched across all types and then trimmed, yielding whatever of that type out-ranked everything else. Measured: asking for three section summaries over a segment of twenty chapters returned 0 before the fix, 3 after. This is the cause of the three LRU novels at zero recall — their summaries existed, the tier asked by type, and got an empty list, so the model answered from parametric memory. It also caps every tier arm: no sample ever retrieved more than 4 of the 41 summaries requested. | Found here 2026-09-04 by diagnosing why three novels produced identical answers. **The tier-vs-flat result (judged f1 0.246 vs 0.159) was measured through this bug**, with 3 of 10 novels contributing no context — direction stands, margin understates the tier, arm needs re-running. Topics/entities remain post-filtered and under-return the same way. |

| E17 | **Fixing the type post-filter roughly doubled long-range precision and moved recall not at all.** Same novel, same config (section=8/arc=6), only the filter changed: retrieved 2 -> **19**, precision 0.200 -> **0.389**, recall 0.080 -> 0.080, judged f1 0.114 -> 0.133. 19 is now essentially everything obtainable — 440 chunks make ~55 sections, ~9 arcs and 1 global, and the tier requests 1+30+10, so ~20 exist to be had. | Measured here 2026-09-04, n=1 (readiness gate before the ten-sample re-run). **The cap has moved from the filter to the request shape**: the tier asks for 10 of ~55 section summaries, so recall cannot rise however well retrieval works. Raising the section request is a separate arm, deliberately not folded into the re-run, which reproduces the original arm exactly so the numbers stay comparable. |

| E18 | **Predicate fragmentation was real, large, and is now 42% smaller.** A claim is keyed by `(subject, predicate)` compared literally, but only entities were ever normalised. Measured on 25 chunks of FactConsolidation through our own extraction prompt: **109 distinct predicates**, 38 stems with multiple spellings — `married` (10 uses), `married-to` (6), `is-married-to` are three keys for one relation, so a later marriage could not supersede an earlier one and every chain through such a pair broke. Two fixes, measured separately: tightening the extraction instruction alone gives **109 → 69**; morphological canonicalisation on top gives **69 → 63**. Singletons fell 26/109 → 10/69. | Measured here 2026-09-05, one sample, extraction only (no retrieval arm yet). **The prompt is the stronger lever**, and the two are complementary rather than redundant. Canon is deliberately narrow: leading auxiliaries plus only `-of`/`-to`, never `-by`/`-in`/`-at`/`-with`/`-for`, because those mark different relations — a stem merge would fuse `founded-by` with `founded-in`. Validated offline on all 109 before implementation: 36 merges, none of them a fusion it must not make. **Residue is the ambiguous participles** (`born`/`born-in`, `created`/`created-by`) where the bare form does not say its direction; those need a vocabulary, not morphology. No claim yet that any of this moves a benchmark number. |

| E19 | **The mature-library answer to predicate normalisation is worse than 20 lines of affix stripping, measured.** OpenNLP's Porter stemmer (Apache-2.0, in-jar, no models) over our 69 measured predicates: **69 → 66, three merges** (`located`/`location`, `works`/`worked`, `works-in`/`worked-in`) against our canon's 36. It reaches **none** of the synonymy families — `spouse`/`married`, `birthplace`/`born`, `died`/`died-in` all stay separate — and mangles: `founded`→`found` (colliding with an unrelated verb), `died`→`di`, and `employer`→`employ` while `employed-by`→`emploi-by`, so it actively *prevents* a merge naive matching would catch. | Measured here 2026-09-05 by running the cached OpenNLP jar over the predicate list from E18. Stemming solves inflection, which the affix rules already handle; the residue is synonymy, which stemming cannot reach by construction. **A lemmatizer is the wrong tool for this problem**, not merely a weak one. |
| E20 | **Library survey of the base prototype (read, not recalled).** The base used **Stanford CoreNLP 4.5.7** for OpenIE triple extraction, **OpenNLP 2.4.0** for tokenise/sentence-split/NER only, and **JGraphT 1.5.2** for PageRank and graph algorithms. **It had no vetted solution for predicate normalisation either**: `RelationExtractor.normalizePredicate` is a hand-written `if (lower.contains("married") \|\| lower.contains("wed"))` chain over ~20 hardcoded constants, falling back to `lower.replaceAll("\\s+","_")` — more fragile than ours, since `contains("married")` also matches "unmarried". `HybridRelationExtractor` is "29+ regex patterns" with an LLM fallback. | Licenses verified from the published POMs, not recalled: **CoreNLP is GPL-3.0** — a hard blocker for an Apache-2 open-core library. **JGraphT is dual LGPL-2.1/EPL-2.0** — usable as a dependency, but a deliberate decision for the FSL commercial product. OpenNLP is Apache-2.0. **JGraphT is the one worth adopting**, and not for predicates: it addresses the unbounded path enumeration and hub-degree explosion in our hand-rolled `ClaimGraph.walk`, and offers the Personalised PageRank the base used for entity seeding where we substring-match. |

| E21 | **Ordering a walked neighbourhood matters enormously; which centrality does it barely matters.** Real claim graphs extracted from two FactConsolidation samples (498 and 2478 claims). Seeding from the entities a question names, walking 2 hops, then ranking the candidates — answer found in the top 3, of questions where any ordering could find it: **no ordering 0.167 / 0.059**, distance 0.167 / 0.039, betweenness 0.259 / 0.216, degree 0.370 / 0.255, hits-authority 0.463 / 0.373, pagerank 0.630 / 0.412, **katz 0.667 / 0.431**. At @10 the profile inverts and **personalised PageRank wins: 1.000 / 0.882** against pagerank's 0.944 / 0.725. n=54 and n=51. | Measured here 2026-09-05, two samples, replicated ordering. **CORRECTED by E24 — this was measured at 2 hops only, and the conclusion does not survive depth.** The 4-7x gap between any ranking and none holds; the claim that the choice among them barely matters does not. **Betweenness was my hypothesis (bridges should suit multi-hop) and it was refuted on both samples.** PPR's profile — weak at @3, best at @10 — is because it concentrates near the seeds while the answer sits 2 hops out, so 1-hop neighbours crowd the top. PPR costs 12.6ms/query over the neighbourhood against 69ms over the segment. |
| E22 | **My structural objection to PageRank was right about seeding and exactly backwards about ranking.** I argued PageRank is wrong here because it rewards in-degree, and claim-graph objects are *values* (cities, dates), so it ranks values above entities — "close to backwards". True for seeding, where you need to start at the entity the question names. But for ranking *candidate answers* the bias is correct, because answers **are** values. Confirmed by hits-authority (pure pointed-at-ness) also scoring near the top, and by hits-hub scoring below it. | Reasoned from E21's data 2026-09-05. Recorded because the same fact supported opposite conclusions depending on which job was being done, and I stated the first one confidently before measuring the second. |
| E23 | **Reachability, not ranking, is the dominant conflict-resolution bottleneck.** On sample 0: gold answer unreachable within 1 hop for **99 of 100** questions, within 2 hops for 45, within 3 hops for 34. Sample 1 at 2 hops: 46 unreachable. | Measured here 2026-09-05. Every ranking result above is conditioned on the ~55% of questions where the walk reaches the answer at all, so **ranking work is capped at roughly half the questions** while a third remain unreachable even at 3 hops. That residue is extraction coverage and entity/predicate resolution, not traversal — which makes the vocabulary SPI and E18's predicate work the higher-leverage thread. |

| E24 | **Depth is the lever, and personalised PageRank is the only ranker that survives it.** The gold answer's graph distance from the question's entities: within 2 hops for 54%/51% of questions, 3 hops 65%/71%, 4 hops 76%/81%; only 8-12% disconnected. End-to-end (answer in the top 10, over *all* questions) walking 2/3/4 hops — **PPR 0.540→0.620→0.650 and 0.450→0.580→0.580**, katz 0.500→0.560→0.510 and 0.360→**0.290**→**0.190**, no ranking 0.440→0.500→0.510 and 0.340→0.370→0.370. Cost 17.5ms/query at 3 hops over a 485-node neighbourhood. | Measured here 2026-09-05, two samples. **Global centrality collapses as the neighbourhood grows — at 4 hops katz (0.190) is worse than no ranking (0.370)** — because a question-independent score cannot pick from a large candidate set. This corrects E21, which tested 2 hops only and concluded the choice of centrality was noise. **3 hops is the sweet spot**: +8 and +13 points over 2, with 4 adding little. |
| E25 | **Two extraction-repair hypotheses, both refuted by measurement.** (1) Objects echoing their own predicate (`sport-of-association-football`): real but only 2% of claims, and all leading articles. (2) Relation encoded in an argument slot instead of the predicate — genuinely present in 29% and 15.5% of claims (`fc-vorskla-poltava --associated--> sport-of-association-football`, `current-head-of-state-in-albania --name--> Ilir Meta`) — repairing it moved reachability **0.545→0.545 and 0.526→0.515**, i.e. nothing, or slightly worse. | Measured here 2026-09-05 before implementing either fix. Recorded because the diagnosis "45% of answers unreachable" reads like an extraction-coverage problem and **is not one**: only 1% of answers were never extracted, and 45% are nodes that exist but sit further away than we walk. Malformed keys are real and cost nothing measurable. |

| ~~E26~~ | **RETRACTED. The "reranker A/B" measured baseline against baseline — the reranker was never in the build.** The jar on the bench box is a 2026-09-03 build containing no `OpenAiReranker` class at all (verified with Python's `zipfile` after `unzip` and `strings` turned out to be absent from the box and their failures had read as zeros). The server logs a `[memory-server] rerank: ON` line when the stage is active, and neither arm's log contains it. **The reranker has therefore still never been tested.** | Retracted here 2026-09-05, before the box was deleted. The `-DMEMORY_RERANK=true` was present in the start script, so the switch looked set; the build simply predated the feature. This is the failure the working agreement names — *a toggle that silently does nothing yields a measurement that looks like "this stage doesn't matter" when the truth is "this stage never ran"* — and the boot-log line that exists specifically to catch it was never checked until now. **Deploy discipline owed: a bench box must assert the jar contains what the arm claims to measure.** |
| E27 | **The harness's run-to-run noise floor on Accurate_Retrieval: 72 of 2000 questions, ±0.4 SubEM points.** Two runs of an *identical* pipeline (this is what E26 turned out to be) disagreed on 72 paired questions — 32 one way, 40 the other, exact two-sided p = 0.41 — and differed by SubEM 0.7885 vs 0.7925. | Measured here 2026-09-05, salvaged from a void A/B. Answer generation is not deterministic, so **any AR margin below roughly half a point is noise on this harness** and needs a paired test rather than an aggregate comparison. Useful independently of what was being compared. |

| E28 | **Fixing the type post-filter raised long-range judged f1 from 0.273 to 0.379, paired on the same nine novels.** Recall 0.257 -> 0.392, precision 0.333 -> 0.445, improved on 6 of 9. Retrieval went from [2,0,3,4,3,4,0,2,2,0] summaries per novel to [19,13,16,13,13,14,14,13,16,23]. The two novels that scored **exactly 0.000** because they retrieved nothing now score 0.297 and 0.394 — the bug's signature, removed. | Measured here 2026-09-05, n=9 paired. **Compare paired, not aggregate:** the previously reported 0.246 was a mean over ten novels including one zero, so quoting "0.246 -> 0.379" would overstate the gain; on the same nine it is 0.273 -> 0.379. Novel 9 is excluded because *the judge* could not parse its output this run — the prediction itself was fine (23 summaries retrieved, 10361 chars) — which is a harness robustness gap, not a result. **Both recall and precision rose**, notable because precision was the half predicted to need separate work. Novel 5 regressed sharply (precision 0.426 -> 0.167 as recall rose 0.423 -> 0.577): more context is not uniformly better. |

| E29 | **Post-mortem of the void reranker arm, and the defences added.** Cost: ~5h of a cpx51 plus 2000 gpt-4o-mini generations, for a comparison of a baseline against itself. Chain: the box was created 2026-09-03 and **reused for days**; `bench-box.sh` built a fresh jar on `create` but had **no way to redeploy to an existing box**, so the rerank chain restarted the September-3 artifact; the arm was switched on by `sed`-ing `-DMEMORY_RERANK=true` into a start script, and **a jar that has never heard of a property cannot fail on it**; `RetrievalSettings.describe()` — written as "the configuration is part of the evidence" — omits the reranker, so both arms' boot logs were byte-identical. | Fixed here 2026-09-05, structurally rather than by resolving to be careful. (1) `GET /api/v1/config` states every switch, and the harness gains `--require key=value` asserted **before a single document is stored** — a jar too old to serve it 404s and the arm refuses, which is exactly the case that happened. (2) The boot log now prints one `CONFIG` line naming rerank and persistence alongside retrieval, so identical logs prove identical arms. (3) `bench-box.sh deploy` refreshes a long-lived box and writes a `sha256`/`commit`/`deployed` manifest beside the jar; `bench-box.sh verify` prints that manifest and the server's own `/config`. (4) Both hosted stages already refuse to construct without credentials, so a *running* server reporting `rerank=true` must really have one — that is what makes `/config` trustworthy rather than merely informative. Also fixed: the jar glob could select the thin `-plain` artifact, which I picked by accident earlier the same day. |

| E30 | **The embedder burns ~800% CPU while completely idle: llama.cpp threads spin-wait.** Thread dump of the bench server showed **every Java thread parked** — all ten HTTP workers waiting, no application thread RUNNABLE — while `ps` reported 807%. The cost is native and invisible to the JVM. Configuration was 2 pooled workers x `vectors.gguf.threads=5` = **10 spinning threads on 6 physical cores**. | Found here 2026-09-05 while diagnosing a benchmark that looked hung and was merely starved. Consequence: every query embedding contends with the spin, which is the likeliest cause of ~74s per question in an arm whose context is ~10k tokens and whose generator should answer in seconds. **This was the largest constant CPU consumer all session**, and I twice attributed the load to Gradle builds and to an unrelated VM instead of dumping threads the first time load hit 159. The pool-x-threads <= physical-cores rule already in the runbook is necessary but not sufficient: it counts working threads, and these are idle ones. |

| E31 | **Admission is quadratic in segment size, and fact extraction is what made that matter.** `decide()` calls `segmentRecords()`, which **decodes every record in the segment**, to answer two questions that are both key lookups: has this exact content been seen (contentHash), and is there a claim on this `(subject, predicate)`. Measured: 500 claims 0.95s, 1000 claims 3.88s — **4.1x per doubling**, where linear is 2x and quadratic is 4x. | Measured here 2026-09-05 by `AdmissionCostTest`. **Latent for as long as the code has existed and harmless until now**: a document used to become a few chunks, and fact extraction turns one chunk into ~70 claims, so a 298-chunk sample is ~20,000 records in one segment. Note the first run of this test read 2.4x and I nearly reported "superlinear but not catastrophic" from it — warmup noise, corrected on the second run. **Fix owed: index `(subject, predicate)` and contentHash on write**, turning both scans into lookups. |
| E33 | **Arm B settled: BM25 search was O(n^2 . t), and is now flat.** `inverseDocumentFrequency` scans the whole index to count documents containing a term, and it was called *inside* the loop over candidates, once per query term — so search cost `candidates x terms x corpus`. Measured before: 2,000 records 519ms, 8,000 records **21,922ms** (4x the records, **42x** the time). After hoisting the IDF to once per query term: **6ms and 28ms**, and 29ms at 16,000. End-to-end recall at the 20,000 records that killed the arm: **91ms**, against roughly 236 seconds extrapolated before. | Measured here 2026-09-05 by isolating the two index stages — vector search was linear throughout (3ms → 14ms → 24ms) and BM25 was not, which is what located it. The hoist is arithmetically identical, since IDF depends on the corpus and the term and not on the document being scored; the whole retrieval suite passes unchanged. **Same story as E31: a latent defect, harmless while a document became a few chunks, exposed the moment fact extraction turned one chunk into ~70 claims.** Guarded now by a ratio assertion in `AdmissionCostTest`. |
| E32 | **Three benchmark arms died in one run; the attributions differ and only one is settled.** Arm A (chunks) completed: SubEM 20.00%, F1 4.57%, n=200. Arm B (facts+walk) died on `/search` at 600s having completed 3 samples. Arm C (facts+trunk) died on `/trunks` at 900s having completed 3. **Arm C is settled**: `ClaimTrunk.compact` ran a breadth-first expansion per anchor, O(anchors x neighbourhood) — fine on a four-entity fixture, fatal on thousands of anchors. Fixed by skipping anchors whose claims are already spoken for, before paying for the expansion. **Arm B is settled by E33** — BM25's inverse-document-frequency scan made search quadratic. | Recorded here 2026-09-05. E31 is a contributor to all three but is not proven sufficient for either timeout. **The expensive part was not the timeouts**: both arms discarded every completed sample, because results were written only at the end and one exception unwound the run. Roughly ten hours lost to protect nothing. |

| E34 | **Deductive predicate-chain matching is blocked on extraction quality, not disproven.** Built and measured offline against two real claim graphs. Chains parse from the question for 80-88% of cases — the questions are compositional and reading order reversed gives the chain — but **61 of 80 executions die on the first join**, and the cause is a vocabulary mismatch, not the chain logic: the question names a specific relation while the extractor emitted a vague filler for that same edge. `religion` was extracted as `affiliated`; `current-head-of-state` as `associated-with`; `official-language` as `created-in`. Scores: chain 0.030 / 0.000 against the associative walk's 0.640 / 0.710. | Measured here 2026-09-05 on `claimgraph_0/1`. **20.7% and 22.5% of all claims carry a vague-filler predicate** (`associated-with`, `affiliated-with`, `created-in`, `is`), and in roughly half of those the real relation is buried in the object instead. **This scopes a correction to E25**: repairing those keys moved *walk* reachability by nothing, and I concluded they "cost nothing measurable" — true for a walk, which ignores predicate names and only needs adjacency, and false for deduction, which depends on them entirely. The same defect is free for one technique and fatal to the other. |

| E35 | **Deduction over free-form extracted claims fails, and the cause is not what two prior hypotheses said.** Sequence: (1) tightened the extraction prompt to forbid vague connectors — vague predicates fell **20.7% → 6.7%** and **22.5% → 5.2%**, and the *walk* improved 0.640 → 0.710; chains did not move (0.030). (2) Relaxed the join to compare relation stems, standing in for the vocabulary SPI — no movement (0.030 → 0.040). (3) Checked whether extraction coverage was the artifact: sample 0 is 7 chunks and was extracted **complete**. On the complete document, of 92 parsed chains **55 die on the very first hop**, 24 on the second, and 11 complete. | Measured here 2026-09-05, offline, no server. The seed entity simply does not carry an edge with the relation the question names. So the blocker is neither vague predicates, nor synonymy, nor coverage: **free-form extraction does not produce a consistently-typed relational graph aligned with how questions are asked.** Chain *precision* is fine where it fires (0.19-0.27 against ~0.01-0.05 for picking one of the walk's 22-91 candidates) — it is coverage that fails, ~11%. |
| E36 | **The walk's robustness to bad extraction and its terrible F1 are the same fact.** A walk ignores relation names and needs only adjacency, so predicate defects cost it nothing (E25, measured: repairing 29% of claims moved reachability 0.545 → 0.545) and predicate improvements buy it little. A chain depends on relation names entirely, so the same defects are fatal. The walk reaches gold 71% of the time and returns 22-91 candidates to do it; the chain returns 1.7-3.7 bindings and fires 11% of the time. | Reasoned from E25, E34 and E35 together. **The implication for SOTA CR**: the walk cannot be made precise by better extraction, because it does not read what extraction produces. Precision needs deduction, deduction needs a typed graph, and a typed graph needs **schema-constrained extraction** — the vocabulary SPI applied at extraction time to constrain, not at match time to normalise. That is buildable and carries the recorded overfitting risk: supplying the benchmark's own Wikidata ontology would score well and mean nothing. |

| E37 | **F1 on this benchmark measures generation verbosity more than retrieval quality, and the trunk prediction was aimed at the wrong lever.** Two compounding effects. (a) The ported metric splits on whitespace with **no punctuation normalisation**, so `"France."` never matches gold `"France"` — answers ending a sentence score F1 0.000 while SubEM scores 1.0. Normalising SQuAD-style roughly doubles it: chunks 0.046 → **0.093**, walk 0.077 → **0.177**. (b) Even normalised, gold answers average **1.7 words** and predictions **20.6**, so precision is capped near 0.08 per answer. With SubEM 0.550, the F1 ceiling if every correct answer were terse is **0.550** against 0.177 achieved — **0.373 of the gap is generation style, not retrieval**. | Measured here 2026-09-05 on the cr4 walk arm, n=200. The metric is a faithful port of the base runner, so it is **not** being changed: doing so would break comparability with the reference and with published numbers. Both are now reported side by side and labelled. **This invalidates the trunk prediction as written** ("trunks should raise F1 while holding SubEM"): trunk compaction changes what retrieval returns, and F1 here is bounded by how the generator writes. The actual F1 lever is the answer prompt. |

| E38 | **Arm B settled the technique question: facts + walk beats chunks 2.75x on conflict resolution.** n=200, 8 samples x 25 questions, one build, 0 failures, 0 retries. **SubEM 20.00% → 55.00%**; F1 4.57% → 7.71% ported, 0.093 → 0.177 SQuAD-normalised. Per-source, chunks → walk: mh_6k 8→28, mh_32k **0→36**, mh_64k 8→36, mh_262k 4→32, sh_6k 32→72, sh_32k 48→72, sh_64k 32→80, sh_262k 28→84. | Measured here 2026-09-05. **Multi-hop is flat across context length** (28-36% from 6k to 262k) where chunks collapse to 0-8% — the reachability thesis holding: once the chain can be traversed, haystack size stops mattering. Single-hop roughly doubles too, which was not predicted. This is the first *technique* win of the campaign rather than a bug fix, and it establishes claim A (atomise, then traverse) at full scale. Published multi-hop CR sits at 1-7%, but that comparison stays unmade until those systems are re-run here under one protocol. |
| E39 | **Admission indexed: 4.1x per doubling → 0.8x.** `decide()` answered two key lookups by decoding the whole segment. Both are now indexed on write — contentHash and `(subject, predicate)`, per segment. Measured: admission cost ratio **4.1x → 0.8x** (linear is 2x), and the arm-C path — 6,667 trunk admissions into a 20,000-record segment — takes **168s** against a 900s timeout it previously exceeded. | Fixed here 2026-09-05, after arm C died a second time and measurement showed `ClaimTrunk.compact` itself was fast (10,000 claims → 3,334 trunks in 2.09s) while `TrunkService.rebuild`'s per-trunk `remember()` was not. **The index is rebuilt during `reindex()` unconditionally**: it lives only in memory, so a restored segment would otherwise silently lose duplicate and contradiction detection after a restart, and the failure would look like a store that had never seen those claims. Semantic dedup still costs one O(n) vector search per admission — known, measured, not currently blocking. |

| E40 | **Partitioned trunks guarantee split chains; overlapping trunks keep them whole.** Found by walking one sample by hand instead of reading aggregates. The rule "every claim lands in exactly one trunk", added to avoid duplication, puts each entity's claims in its own trunk — so an n-hop chain is split across n trunks and retrieval surfaces the anchor's, holding hop one alone. On "the country of citizenship of the spouse of the author of Our Mutual Friend", the partitioned trunk held only `author: Charles Dickens`. Offline check: an overlapping 2-hop trunk holds the whole chain to the gold answer in **9 claims**. Re-probed on the server after the change — the top trunk now carries all three hops and their supersessions. | Measured here 2026-09-06. Duplication across trunks is the price of keeping a chain in one retrieval unit, and that is what a trunk is *for*; duplication within a trunk is waste and is still prevented. Expansion stops at `maxClaims`, keeping the pass linear in anchors. Build cost rose 171 → 278 trunks and 140s → 321s on the same sample. **This invalidates arm C's 28%**, which was measured on partitioned trunks and on a damaged run besides. |
| E42 | **Fixed E41, and the cause was an interval bug rather than an ordering one.** Plumbing document position through as `occurredAt` was necessary and not sufficient. Admission skipped any candidate not `isValidAt(now)`, so a claim beginning *later* than the one being admitted was not seen as a contradiction at all — leaving two open-ended claims on one key, both reading as current at query time. The filter is now "open-ended" rather than "believed right now", and an earlier claim arriving late is admitted and **bounded where the later claim takes over** rather than overturning it. Verified directly: Darwin (document item 146, arriving *first*) stays current and Dickens (item 107, arriving second) is closed — the exact inversion E41 recorded, reversed. | Fixed here 2026-09-06. `occurredAt` is optional on the store API and falls back to arrival, which is correct for a genuine stream; a malformed value is rejected rather than silently falling back, since a quiet fallback looks identical to a correctly ordered run. The harness sends chunk index, carried as `(position, chunk)` pairs so it survives the retry round and identical chunk text cannot collapse to one position. |
| E41 | **Supersession is decided by wall-clock ingestion time, and parallel ingestion scrambles the order that actually encodes truth.** FactConsolidation numbers its statements: item **107** says the author of Our Mutual Friend is Charles Dickens, item **146** says Charles Darwin. Higher number is the later edit and should win. Our store holds the opposite — `Charles Darwin [until ...], then Charles Dickens [current]` — because admission orders by the `Instant.now()` of the storing request and the harness stores with 4 concurrent workers. | Found here 2026-09-06 while reading a trunk's narration during the E40 probe. **This is the belief-time/event-time confusion in operation, not in theory**: we record when we ingested a claim and use it to decide when the claim was true. A single-sample sequential-vs-parallel arm on 2026-09-04 showed no difference and I let the hypothesis drop; that arm was n=15 on the walk, which barely reads supersession. Fix is to derive event time from position in the source rather than arrival, and it is untested — but the inversion above is directly observed. |

| E43 | **The task's own ceiling, with perfect extraction and perfect ordering: 0.57 and 0.37 at three hops.** FactConsolidation's context is a numbered list of templated facts, so it can be parsed exactly with patterns and no model. Sample 0: 374 claims parsed (81 sentences unmatched by the patterns), 135 properties corrected. Sample 1: 1708 claims (602 unmatched), 616 corrected. Gold reachable from the question's own entity, following **current values only**: 1 hop 0.00/0.01, 2 hops 0.43/0.29, 3 hops **0.57/0.37**, 4 hops 0.64/0.43. Seeds fail to match at all for 17% and 31% of questions. | Measured here 2026-09-06, no LLM in the loop, so extraction noise is removed and what remains is the task. **Arm B scored 0.28 on mh_6k against this 0.57 ceiling — roughly half of what is achievable**, and the other half of the gap is extraction, retrieval and generation. Also: **the ceiling is not 1.0 even with perfect data** — 43% and 63% of questions are unreachable by entity-seeded traversal at three hops, and no retrieval technique reaches them. The pattern coverage is partial (82%/74%), so the true ceiling is somewhat higher than these figures. |
| E44 | **Supersession does not change reachability; it can only change precision.** Same measurement, comparing traversal over *current values only* against traversal over *every value ever asserted*: 0.43 vs 0.43 and 0.29 vs 0.29 at two hops; 0.57 vs 0.57 and 0.37 vs 0.42 at three. | Measured here 2026-09-06. Following superseded branches never *loses* the answer and occasionally finds it (sample 1 at 3-4 hops), which is the expected shape: ignoring supersession widens the candidate set. **So the entire supersession apparatus buys precision, not recall** — it cannot lift the ceiling in E43, only reduce the wrong answers reached on the way. That reframes what it should be measured on. |

| E45 | **Supersession's real effect, generalised across all eight samples: a 66% smaller candidate set at equal recall.** Exact parsing, no model, every FactConsolidation sample. Candidate-set reduction at 3 hops: 64/61/68/70/61/68/68/66% — **mean 66%, range 61-70%, on both hop types and all four context lengths**. Recall is identical at 2 hops on every sample, identical or within 0.07 at 3, and diverges at 4 (current-only loses 0.03-0.09 because pruning superseded branches removes paths that happened to reach gold). Additionally, **on no sample is there a single question where following current values is *necessary* to reach gold** (0.00 on both samples checked directly). | Measured here 2026-09-06. This is the metric supersession should always have been judged on: it buys precision and cannot buy recall, and every earlier measurement of it (SubEM, reachability) was a recall metric that structurally could not see it. **The operating depth follows from this**: 2 hops is a pure win, 3 mostly, 4 a trade-off — which independently reproduces E24's finding that 3 hops is the sweet spot, from a completely different measurement. |
| E46 | **Traversal ceilings per sample, and how much of each we reach.** Ceiling at 3 hops with perfect extraction and ordering: mh 0.57/0.37/0.47/0.34, sh 0.80/0.74/0.72/0.64 (6k/32k/64k/262k). Arm B against it: mh 49%/97%/77%/94%, sh 90%/97%/111%/131%. Multi-hop mean: arm B 0.33 against a 0.44 ceiling. | Measured here 2026-09-06. **The two figures above 100% are the important caveat**: this is the ceiling for *entity-seeded traversal over pattern-parsed claims*, not for the system. Pattern coverage is 74-82%, and the real system also retrieves semantically and lexically without traversing, and the generator can answer from world knowledge. So it bounds one mechanism, not the task. Read as such, it says multi-hop CR is **structurally hard for entity-seeded traversal** — the ceiling itself is 0.34-0.57 — and that on three of four multi-hop splits we are already at 77-97% of it. **Further retrieval work on multi-hop has little headroom; the ceiling is the thing to move.** |

| E47 | **Hop depth should come from the question, not from configuration — and a fixed depth is wrong in both directions at once.** Depth was static everywhere: `graphHops` in server config, `max_hops=3` in the harness, `trunk.max-hops:2` as a property. Nothing read the query. Measured across all eight samples, exact parsing, no model. Taking the count of relations a question names **literally** loses 0.036 recall against fixed-3; **count+1 gains 0.033** for 2% more candidates. Broken out: count+1 gains **+0.06 to +0.08 recall on every multi-hop split** (0.69→0.75, 0.54→0.62, 0.60→0.68, 0.45→0.51) and holds recall **exactly** on every single-hop split while returning **smaller** sets (2.1→1.9, 2.7→2.5, 2.5→2.3, 3.2→2.9). | Measured here 2026-09-06. The two hop types want opposite adjustments — single-hop wants less depth, multi-hop wants more — so no single fixed value can serve both, which is why this shows up as a wash in aggregate and a clear win per split. **Plus one because the count is a floor**: a chain routinely needs a hop the phrasing skips (an inverse edge, or an intermediate the question elides). Implemented as `ClaimGraph.depthFor(question, cap)`, with `graphHops` reinterpreted from "how deep" to "no deeper than" so the stage stays ablatable at 0. |

| E48 | **Trunk depth needs to vary by anchor, but no build-time strategy can vary it correctly — the deciding information is the question, which does not exist yet.** Measured over exactly-parsed claims: at 1 hop **96% and 95% of anchors hold fewer than 3 claims** (a trunk that answers nothing); at 3 hops the median is 4-8 but the largest reaches 37. Comparing strategies by whether the anchor's own trunk contains gold: mh_6k fixed-2 **0.52**, fixed-3 **0.69**, grow-until-8 **0.76**; mh_64k 0.46 / **0.65** / 0.64; sh_6k **0.88 / 0.88 / 0.88** at 3.9 / 5.5 / 6.0 claims. | Measured here 2026-09-06. Growing to a claim target beats a fixed depth on multi-hop and **over-expands single-hop — identical recall for 54% more claims.** Nothing available at write time separates those cases. Shipped as `TrunkStrategy` with `fixed` (default, and what every existing number was produced under) and `untilClaims`, and a documented third slot for a **learned** strategy: a classifier needs the label "the depth this anchor should have had", which exists only for a deployment with a query log, and not at cold start. **The complementary answer is to stop guessing** — build shallow trunks and let the query-time walk expand from them, since `depthFor` does know the question. Untested; the obvious next experiment. |

| E49 | **At equal depth, trunk and walk are the same mechanism — the shape is not a lever.** Holding depth at the value the question implies, across all eight samples: single-hop is **identical on all four splits** (0.88/0.88, 0.86/0.86, same claim counts). Multi-hop favours the trunk (mh_262k 0.76 vs 0.59) but delivers proportionally more claims (19.5 vs 14.6), and **per claim delivered they are equivalent** — 0.039 vs 0.040 gold/claim. The multi-hop gap is the walk's path budget (24) truncating on a dense graph, not the shape. | Measured here 2026-09-06. Every earlier comparison that looked like "trunk beats walk" or the reverse also varied depth, and depth was doing all the work. **This retires shape as a design question**: the levers are depth (E47) and budget, both of which the query determines. It also means the trunk's value must lie somewhere a claim-count metric cannot see. |
| E50 | **Where the trunk actually earns its place: a 33% token saving for identical content.** Same claim set, rendered as a trunk narration (entity named once, grouped by property, values inline) against standalone evidence records: 60.9 vs 86.6 tokens on mh_6k, 113.9 vs 173.0 on mh_262k, **30-35% across all six splits measured, mean 33%**. | Measured here 2026-09-06 with the benchmark's own tokenizer. Claims are not what a context budget is spent in — tokens are — and E49 shows the two mechanisms retrieve the same claims. So the trunk's argument is **compression, not reach**: a third more claims fit in the same budget, or the same claims cost a third less. That is a real and previously unmeasured benefit, and it is the first trunk result that survives holding depth constant. |
| E51 | **At a fixed token budget, the size of a stored record costs up to 25 accuracy points, and a real reader does not recover it (measured separately in E56).** Five in-context-learning sources (banking77, clinic150, nlu, trec-coarse, trec-fine; 5,897–8,296 labelled examples each, 100 questions each), BM25 only, no model in the loop: at a 1,000-token budget with k derived from record size, accuracy is **flat from 16- to 64-token records and then decays monotonically** — banking77 0.800 / 0.790 / 0.670 / **0.510** at 16 / 64 / 256 / 1000 tokens per record, clinic150 0.800 / 0.810 / 0.670 / 0.610, nlu 0.710 / 0.720 / 0.570 / 0.540, trec-coarse 0.590 / 0.660 / 0.520 / 0.440, trec-fine 0.410 / 0.390 / 0.280 / 0.240. **All five agree; the knee sits between 64 and 256 tokens.** The loss is in *selection*, not in reading: every row sees roughly the same 60–115 examples, and the score is `best-in-record` — the best example inside what was retrieved, which E56 later measured to be a *lower* bound on a real reader, not the upper bound claimed here. A 1,000-token chunk is retrieved for aggregate overlap and then spends the budget on the sixty-four neighbours that happened to sit beside the useful line. | Measured here 2026-09-06, offline, `memory-bench/harness/icl_granularity.py`. **The fixed-k version of this sweep says the opposite and is wrong**: at fixed k, large records are handed sixty times the prompt, `best-in` reads flat (banking77 0.800 → 0.700), and the effect disappears into the extra budget. Scope: lexical channel only — the semantic channel may dilute differently and is not measured here — and single-item lookup, where the answer is one record. That it agrees with E15 (facts+walk 0.187 vs chunks 0.053), reached on multi-hop Wikidata prose with an LLM reader and a completely different mechanism, is the cross-dataset corroboration; neither result alone would carry it. |
| E52 | **The 1,000-token chunk baseline is not a neutral control — it is a configuration this evidence says is bad.** Follows from E51 and applies to every arm that has ever been called "chunks" here: the chunk arms in E13, E15 and E21 all ran at 1,000/900, i.e. at the far right of the decay curve, so their margins bundle "atomised facts beat prose" together with "small records beat large ones". | Measured here 2026-09-06 (E51) and applied to earlier rows by inspection of the harness defaults, not by re-running them. **This does not retract E15** — facts+walk still won — but it means the effect size attributed to atomisation is an upper bound until a small-chunk arm is run at the same budget. That arm is now owed, and `--chunk-size`/`--chunk-overlap` now exist so it is a flag rather than an edit. **It must be budget-matched or it repeats E51's own mistake**: ten 1,000-token records is 10,000 tokens of prompt and ten 64-token records is 640, so the small-chunk arm needs `--retrieve-num` raised by the same factor the record shrank. Ingest cost also changes shape — a 262k-token sample becomes ~4,600 records instead of ~292 — which is affordable for a chunks arm (embeddings only) and would be roughly sixteen times the LLM calls for a facts arm. |
| E53 | **The record-size decay reproduces on prose haystacks, and 1,000 tokens is never the best size.** Same budget-matched protocol as E51, on Accurate_Retrieval, scoring *containment* (is the gold string anywhere in the ~4,000 tokens retrieved) rather than accuracy: ruler_qa1 0.854 / 0.938 / **0.958** / 0.938 / 0.854 / 0.833 and ruler_qa2 **0.848** / 0.826 / 0.826 / 0.696 / 0.630 / 0.543 at 32 / 64 / 128 / 256 / 512 / 1000 tokens per record; longmemeval two samples **0.792 / 0.792 / 0.917 / 0.958 / 0.875 / 0.833** and **0.818 / 0.818 / 0.773 / 0.591 / 0.591 / 0.591**. In all four curves 1,000 is below the curve's own best, by 0.125 / 0.305 / 0.125 / 0.227. Unlike the ICL data the shape is an *interior* optimum on two of four curves rather than a plateau — very small records lose a little too. The straddling guard (gold present in the context, present in no single record) read **zero at every size on every source**, so the small-record arms are not being flattered by an artifact of where the boundaries fell. | Measured here 2026-09-06, offline, `memory-bench/harness/record_size_prose.py`. **The direction is corroborated four ways; the location of the optimum is not established** — after excluding non-discriminating questions the ruler curves rest on 46–48 questions (one question moves a row by 0.021) and the longmemeval curves on 22–24 (0.042), which is the size of most of the wobble between adjacent sizes. Containment bounds a reader; it does not promise accuracy. **EventQA cannot be measured this way at all and is reported as no-data, not as no-effect**: its gold answers are abstractive and appear verbatim in 0 of 50 contexts checked. Lexical channel only; the dense channel is measured in E61 and agrees. |
| E54 | **Our Accurate_Retrieval headline stands against a no-memory floor of 0.375, not against zero. The retrieval-attributable margin is +0.413.** Same 22 samples, same 2,000 questions, same gpt-4o-mini, same prompt as E12 with the retrieved context emptied — no store, no index, no memory: **blind SubEM 0.375 against E12's measured 0.788**. Per source (blind / measured / margin): eventqa_65536 0.574 / 0.954 / **+0.380**, eventqa_131072 0.414 / 0.894 / +0.480, eventqa_full 0.330 / 0.768 / +0.438, ruler_qa1 0.320 / 0.830 / +0.510, ruler_qa2 0.410 / 0.630 / +0.220, longmemeval 0.060 / 0.410 / +0.350. **The margin is positive on all six sources**, so retrieval is doing real work everywhere; but 0.954 read as a score out of 1.0 badly overstates it. The floor has two separate causes: **EventQA is six-way multiple choice with all options printed in the question** (gold is a substring of its own question in 1,500 of 1,500), and **RULER is built on SQuAD, so a model with no memory answers a third of it from what it already knows** (ruler_qa1 0.320, ruler_qa2 0.410). | Measured here 2026-09-06, 2,000 blind calls, zero failures, `memory-bench/harness/eventqa_control.py`. Prompt-identical to `run_memory_bench.answer` so the subtraction is of one variable. **I nearly asserted the floor was zero for the free-text sources and it is not** — that guess would have understated the floor and overstated our margin by about 0.06 overall and 0.4 on RULER. LongMemEval at 0.060 is the only source where the blind score is near zero, which is a further argument for D3: it is the least contaminated and the most like the product. Single blind run at temperature 0. |
| E55 | **The record-size penalty holds on Conflict_Resolution too, and it grows with haystack size and with hop count.** Same budget-matched containment protocol, all 8 FactConsolidation samples, 100 questions each, at 32 / 64 / 128 / 256 / 512 / 1000 tokens per record. Multi-hop: mh_6k 0.949 / **0.962** / 0.936 / 0.923 / 0.795 / 0.833; mh_32k **0.589** / 0.567 / 0.567 / 0.456 / 0.411 / 0.433; mh_64k **0.568** / 0.457 / 0.444 / 0.407 / 0.395 / 0.407; mh_262k **0.456** / 0.367 / 0.311 / 0.289 / 0.300 / 0.289. Single-hop saturates at small sizes and only breaks at the large end: sh_32k 1.000 → 0.928, sh_64k 1.000 → 0.936, sh_262k 1.000 → 0.885. **Across E51, E53 and this row that is 16 curves from four independent corpus builders, and in every one the 1,000-token record is at or below that curve's own best.** The penalty at 1,000 tracks two things: haystack size (single-hop 0.000 / 0.072 / 0.064 / 0.115 as the context grows) and hop count (multi-hop 0.129 / 0.156 / 0.161 / 0.167 over the same four sizes). That is the mechanism stated as a prediction and confirmed: a large record spends a retrieval slot on one useful line and eighty neighbours, and slots matter more when more of them are needed and when there is more to sift. | Measured here 2026-09-06, offline, `record_size_prose.py --competency Conflict_Resolution`. Containment, not accuracy. **sh_6k is flat at 1.000 at every size and is no-data, not no-effect** — five records hold the whole context, so the metric cannot move. Between 10 and 31 questions per sample were excluded as non-discriminating (gold too common), which is a large exclusion and is why the absolute levels here should not be compared against E12 or E15. Straddling zero at every size on every sample. Lexical channel. |
| E56 | **A real reader beats the modelled one by ~0.15 everywhere — and the record-size penalty survives that intact.** Head-to-head at a fixed 1,000-token budget with gpt-4o-mini actually reading the retrieved evidence, 3 ICL sources x 100 questions x 4 sizes, 1,200 calls. Reader at 16 / 64 / 256 / 1000 tokens per record: banking77 0.910 / 0.920 / 0.790 / **0.710**, clinic150 0.910 / 0.900 / 0.780 / **0.720**, trec-coarse 0.840 / 0.770 / 0.660 / **0.580**. The penalty from smallest to largest record is 0.20 / 0.19 / 0.26 with a real reader against 0.29 / 0.19 / 0.15 with the modelled one — **same direction, same order of magnitude, on every source**. What the reader recovers is a roughly constant offset, not the size effect. | Measured here 2026-09-06, `memory-bench/harness/reader_recovery.py`. **This corrects E51's own justification.** E51 called `best-in-record` "an upper bound on any reader" because it ranks within the retrieved set using the same BM25 the index uses; the real reader beats it by +0.11 to +0.25 on every row, so it is a **lower** bound. The conclusion survives the correction and the reasoning behind it does not: the right statement is that the penalty is unchanged by giving the evidence to a good reader, which is what was measured rather than what was argued. |
| E57 | **First measurement of the reranking premise, and it is positive: a model reading a retrieved neighbourhood beats that neighbourhood's lexical ranking by +0.11 to +0.25.** Same 1,200 calls as E56, read the other way round — at every record size on all three sources the reader outscores `best-in-record`, which is the ranking function's own choice within the same evidence. Largest gains where the neighbourhood is widest: trec-coarse at 16 tokens 0.590 → 0.840. | Measured here 2026-09-06. Until now the reranker had **never been tested at all** — the arm meant to test it in the 2026-09-05 campaign ran against a jar that did not contain it. This is not that arm: it measures the premise offline on ICL data with no server involved, and says the idea is worth the arm. It does not measure our reranker, our over-fetch factor, or its cost. |
| E58 | **The reader's system prompt is worth +0.25 SubEM on single-hop Conflict_Resolution — the largest single effect measured anywhere on this dataset, and it is not a retrieval change.** All 8 FactConsolidation samples, 100 questions each, BM25 windows, budget-matched, 4,800 calls. Ported base prompt against one saying the context is authoritative, single-hop at 64-token records: sh_6k 0.270 → **0.550**, sh_32k 0.380 → **0.610**, sh_64k 0.380 → **0.600**, sh_262k 0.320 → **0.570**. Multi-hop moves too but stays tiny: 0.030 → 0.120 / 0.030 → 0.060 / 0.030 → 0.050 / 0.020 → 0.060. F1 roughly triples on single-hop (0.049 → 0.125 on sh_6k). **The cause is visible in the transcripts**: FactConsolidation is built by falsifying Wikidata, and asked where football originated with the gold "Oceania" *present in the retrieved context*, the base-prompt reader answers "Europe". It is discarding evidence it was handed. | Measured here 2026-09-06, `memory-bench/harness/record_size_answers.py --prompt`. **This bounds every Conflict_Resolution number this project has published**, all of which came through the ported prompt — E13's single-hop 0.333 is below what plain BM25 windows reach here with a better instruction. The new prompt is a **switch, not a new default**: it bundles three instructions (context is authoritative, prefer later statements, answer with the shortest span) and which of them earns the gain is not yet separated. Note the shortest-span instruction should *hurt* SubEM, since SubEM asks whether the gold is a substring of the prediction and a longer answer is likelier to contain it — so the gain is not a formatting artifact. |
| E59 | **The record-size effect is invisible until the reader actually uses the evidence.** Same run. With the ported prompt, single-hop shows no size effect at all — sh_6k 0.270 / 0.290 / 0.270 and sh_32k 0.380 / 0.390 / 0.390 at 64 / 256 / 1000 tokens. With the counterfactual prompt the E51 ordering appears: sh_6k 0.550 / 0.580 / **0.440**, sh_32k **0.610** / 0.540 / 0.550, sh_64k **0.600** / 0.540 / 0.520, sh_262k **0.570** / 0.450 / 0.400 — smaller records win in three of four and the 1,000-token penalty is 0.11 / 0.06 / 0.08 / 0.17. | Measured here 2026-09-06. A reader that answers from prior knowledge is insensitive to what retrieval hands it, so a retrieval ablation run through it measures nothing and reads as "this stage doesn't matter" — the failure mode `AblationTest` exists to prevent, arriving from the reader rather than from a toggle. **Multi-hop cannot resolve size at all here**: SubEM sits between 0.010 and 0.120, where one question is 0.010, and the four multi-hop curves disagree about direction. That is no-data, not no-effect. |
| E60 | **Per-instruction ablation of the reader prompt: two sentences carry it, and one of them is supersession asked for in words.** Four single-hop FactConsolidation samples, 100 questions each, 64-token records, budget-matched, 2,400 calls. Mean SubEM against the ported base prompt (0.338): *answer using only the provided context* **+0.020**, *the context is authoritative and outranks what you believe* **+0.185**, *where statements conflict, prefer the one that appears later* **+0.157**, *answer with the shortest span* **+0.035**, all three together **+0.255** (0.593). The two large ones are sub-additive, so they overlap. **F1 orders differently**: *shortest span* alone is the best F1 arm at 0.166, above the full bundle at 0.147 and well above base at 0.067 — it is a verbosity lever, not an accuracy one, which is why it barely moves SubEM. | Measured here 2026-09-06. **`prefer-later` is our supersession rule stated as an instruction, and it is worth +0.157 for one sentence.** That does not make supersession redundant — the store drops the stale claim so the reader never sees it, which should beat asking the reader to ignore it and costs fewer tokens — but it does reset what supersession has to beat, and E15 and E13 were both measured against a baseline that had neither sentence. Single-hop only; multi-hop SubEM is too low here to resolve a prompt difference (E59). |
| E61 | **The record-size penalty is not a lexical artifact: a strong dense retriever shows the same decay, at the same magnitude.** Identical budget-matched protocol, five ICL sources x 100 questions, `text-embedding-3-small` instead of BM25. best-in-record at 16 / 64 / 256 / 1000 tokens per record: banking77 **0.930** / 0.890 / 0.770 / 0.730, clinic150 **0.890** / 0.880 / 0.770 / 0.630, nlu **0.770** / 0.730 / 0.580 / 0.630, trec-coarse **0.710** / 0.620 / 0.490 / 0.450, trec-fine **0.410** / 0.340 / 0.300 / 0.210. **The smallest record wins on all five**, and the mean penalty from smallest to largest is **0.212 against BM25's 0.194 on the same five sources** — dense is uniformly better in absolute terms, as a strong embedder should be, and loses just as much to record size. | Measured here 2026-09-06, `memory-bench/harness/icl_semantic.py`. This closes the standing caveat on E51, E53 and E55, which were all BM25. Chosen at the **strong** end of the embedder ladder on purpose: E1 and E9 established that the strong end behaves differently from the weak end, so a result that held only for a weak embedder would be a much smaller finding. It is **not** our in-process default — the gemma-300m arm is `RecordSizeSweep` and is separate. nlu is the one non-monotone curve (0.580 at 256, 0.630 at 1000). |
| E62 | **Owed arm B, run: the reader prompt is worth +0.130 SubEM through the real system — real, one-sided, and about half what the offline proxy predicted.** Local server, hybrid + gemma-300m, facts off, graph off, rerank off; single-hop FactConsolidation 6k and 32k, 100 questions each, 200 paired questions, **0 failures**, and exactly one configuration field differs between the arms. Base **0.365 / 0.066** against counterfactual **0.495 / 0.121** — sh_6k 0.310 → 0.490, sh_32k 0.420 → 0.500. Paired: the counterfactual arm wins 29 questions, loses 3, ties 168 on SubEM, and wins 38 / loses 3 on F1. | Measured here 2026-09-06, `compare_runs.py`, prompt-arm result files. **A prediction of +0.19 to +0.29 was committed before the run and it missed low.** Two candidate reasons, neither yet tested: (1) **the studies are not budget-matched to each other** — the offline arms read 4 records of 1,000 tokens and the system arm reads `--retrieve-num 10`, i.e. ~10,000 tokens, so the system reads 2.5x the evidence and the prompt has more conflicting material to reconcile; (2) the server applies **recency weighting (`recency=w=0.80`)** over `occurredAt` derived from chunk position, which already biases toward later statements and so overlaps with the `prefer-later` sentence that E60 measured at +0.157 on its own. The first is my omission and is a one-flag experiment; nothing here distinguishes them yet. The system's *base* arm is **above** the offline proxy (0.365 vs 0.325) while its counterfactual arm is **below** (0.495 vs 0.580), which is consistent with both explanations. |
| E63 | **Budget-matched, the offline proxy transfers almost exactly — and reading MORE retrieved chunks makes both arms worse.** Same server, same two single-hop samples, same 200 paired questions, only `--retrieve-num` changed from 10 to 4 so the system reads the four 1,000-token records the offline study read. Base **0.385 / 0.067**, counterfactual **0.585 / 0.141**, delta **+0.200** against +0.130 at k=10. **Paired, the counterfactual arm wins 40 questions and loses 0.** Against the offline BM25 study on the identical budget (base 0.325 → counterfactual 0.580, +0.255), the system's counterfactual arm reproduces to **0.585 vs 0.580** — the smaller delta is because our hybrid's *base* arm is better (0.385 vs 0.325), not because its counterfactual arm is worse. **Second result, unlooked for: k=4 beats k=10 on both arms** — base 0.385 vs 0.365, counterfactual **0.585 vs 0.495**. Retrieving ten 1,000-token chunks instead of four costs 0.090 SubEM with the better reader. | Measured here 2026-09-06. This settles E62's first candidate and leaves the second (recency weighting overlapping `prefer-later`) untested. **The k effect is the E51 family arriving at the system level through a different knob**: more retrieved text at the wrong granularity hurts, and `--retrieve-num 10` is a shipped default. Two samples, single-hop, one competency — enough to justify the sweep, not enough to move a default. The offline proxy transferring to within 0.005 on the arm that matters is the strongest evidence yet that the E51–E61 series is measuring the system and not its own simplifications. |
| E64 | **Owed arm A, run: a retrieval improvement worth +0.040 reads as −0.025 through the wrong reader.** Budget-matched 2x2 on the real server, two single-hop samples, 200 paired questions per cell, **0 failures in all four cells**, one field moved per comparison. SubEM: chunk-1000/k-4 base **0.385**, chunk-1000/k-4 counterfactual **0.585**, chunk-64/k-62 base **0.360**, chunk-64/k-62 counterfactual **0.625**. So shrinking the record from 1,000 tokens to 64 at equal budget is **+0.040 with the reader that uses its evidence and −0.025 with the ported one**. Both halves of a prediction committed before the run landed: 0.62–0.68 for the counterfactual cell (0.625) and a base-arm move under 0.04 (−0.025). Paired in the best cell the counterfactual arm wins 54 questions and loses 1. The gain concentrates on the larger haystack — sh_32k 0.570 → **0.650**, sh_6k 0.600 → 0.600 — which is E55's "the penalty grows with haystack size" reappearing at the system level. | Measured here 2026-09-06. **This is the methodological result of the campaign, not the retrieval one.** An ablation of record size run through the ported prompt would have reported that record size does not matter, with a slightly negative number and no indication anything was wrong — the exact failure mode `AblationTest` exists to prevent, arriving through the reader rather than through a toggle. Stacked, two client-side flags that touch no stored data move this workload from **0.365** (the shipped shape: 1,000-token chunks, k=10, ported prompt) to **0.625**. Two samples, single-hop, one competency: this justifies the sweep and a default *proposal*, not a default change. |
| E65 | **Conflict_Resolution has two very different no-memory floors: ~0.01 multi-hop and ~0.24 single-hop.** Blind control, all 8 FactConsolidation samples, 100 questions each, 800 calls, prompt-identical to the harness with the context emptied. Multi-hop: 0.000 / 0.020 / 0.000 / 0.020 (mean **0.010**). Single-hop: 0.180 / 0.270 / 0.320 / 0.180 (mean **0.238**). So roughly a quarter of single-hop questions are answerable with no memory at all, while multi-hop is genuinely floorless. Reading our own numbers against these: E13's single-hop baseline 0.333 is a margin of **+0.095**; today's chunk-1000/k-4 base arm 0.385 is **+0.147**; the chunk-64/k-62 counterfactual arm 0.625 is **+0.387**; E38's facts+walk single-hop ~0.77 is **+0.53**. E38's multi-hop ~0.33 is a near-full **+0.32**. | Measured here 2026-09-06, `eventqa_control.py --competency Conflict_Resolution`. The single-hop floor is the surprise: FactConsolidation falsifies Wikidata, so prior knowledge should be actively *wrong*, and at 0.238 it evidently is not always — either some questions target unfalsified facts or some falsified values coincide with the truth. Not yet diagnosed. **The practical consequence is that single-hop and multi-hop CR results must never be pooled into one average**, which is the same error E13 already recorded from the other direction, and that any CR comparison — ours or a published one — is uninterpretable without saying which mix it covers. |
| E66 | **Our port never carried the published protocol's answer-length cap, and that inflates every Conflict_Resolution and Accurate_Retrieval number we have reported.** Read from `configs/data_conf` in the upstream MemoryAgentBench repository 2026-09-06: `generation_max_length` is **10** in all eight FactConsolidation configs, 20–50 across Accurate_Retrieval, and 1200–2000 for Long_Range_Understanding. Our harness used `max_tokens=2000` for everything. It matters because SubEM asks whether the gold is a **substring of the prediction**, so a longer answer contains it more often by accident — our own measurement (E37) already recorded predictions averaging 20.6 words against 1.7-word golds. Re-scoring today's four arms with predictions truncated to 10 tokens: chunk-1000/k-4 base 0.385 → **0.185**, chunk-1000/k-4 counterfactual 0.585 → **0.410**, chunk-64/k-62 base 0.360 → **0.175**, chunk-64/k-62 counterfactual 0.625 → **0.495**. Between 36% and 68% of our answers exceed the cap. | Found here 2026-09-06 by reading the upstream data configs while setting up a like-for-like competitor run. **Truncation is a lower bound on what a capped run would score, not an estimate of it** — a model told to answer in 10 tokens front-loads the answer, where truncating a verbose answer cuts it mid-sentence. The real capped run is owed and the flag now exists (`--max-answer-tokens 0` selects the published value per competency; 2000 remains the default so earlier numbers stay reproducible). **This is a porting defect, not a dataset property**, and it means our CR and AR figures cannot be set beside the published table until re-measured under the cap. |
| E67 | **Recency re-ranking earns nothing on Conflict_Resolution, and it was not what compressed the k=10 prompt delta.** Server restarted with `MEMORY_RECENCY=off` (confirmed from its own `/config`: `recency=off`), same chunk-1000/k-4 arms, 200 paired questions, 0 failures. Base **0.370** against 0.385 with recency on; counterfactual **0.580** against 0.585. Both moves are 1–3 questions at n=200, where one question is 0.005. The prompt delta is +0.210 against +0.200 — unchanged. | Measured here 2026-09-06. **This kills E62's second candidate explanation and leaves E63's budget mismatch as the whole story.** It also says the recency stage is inert on this workload even though the harness derives `occurredAt` from chunk position and the corpus corrects itself later in the text — the conditions most favourable to it. Consistent with E6, which found recency doing nothing on LongMemEval. Not a claim that recency is useless in general: this is one competency where later-is-truer is the rule, and it still did not help, which is the surprising direction. **Caveat: the comparator flagged a second moved field** — the base arm ran before `--max-answer-tokens` existed (recorded `None`) and the counterfactual arm after (recorded `2000`). Both executed at an effective cap of 2000, so the arms differ in one thing in fact, but the results files do not say so on their face. |
| E68 | **Under the published answer cap our best chunks-only cell scores SH 0.485 — level with BM25's published 48.0 and below HippoRAG-v2's 54.0.** Real capped generation, not truncation: `--max-answer-tokens 0` selects the protocol's 10 for Conflict_Resolution, confirmed in the run's own header. chunk-64/k-62, 200 questions, 0 failures. Counterfactual **0.485 SubEM / 0.166 F1** (sh_6k 0.500, sh_32k 0.470); base **0.180 / 0.064**. **The truncation estimate in E66 was accurate and my reasoning about it was wrong**: I predicted capped generation would beat truncation because a model asked for ten tokens front-loads the answer, and it came in at 0.485 against the estimate's 0.495 — two questions lower, not higher. F1 does improve as expected (0.157 → 0.166), so the cap helps precision and not recall. | Measured here 2026-09-06. **Position against the published table, stated plainly: roughly BM25-level on FactConsolidation single-hop, 5.5 points behind the leader** — with facts extraction and graph expansion both switched **off**, on 2 of the 4 single-hop samples (6k and 32k, not 64k or 262k), and with our own chunking (64/62) rather than theirs (4096/10). It is our best configuration under their answer cap, not their protocol end to end. The comparison that matters next is E38's facts+walk arm, which scored SH 77.0 uncapped across all 8 samples and has never been run under the cap. |
| E69 | *(framing retracted by E78: the prompt called "theirs" here is not the protocol's — see E78 before quoting this row)* **Facts + 3-hop walk under the published answer cap: SH 0.735 with our prompt, 0.450 with theirs — and the prompt, not the memory, is the larger share of the gap to the field.** Server verified from `/config` as `facts=true graphHops=3 narrated`, cap 10 tokens echoed in the run header, chunk 1000, k=10 (their retrieval budget), 200 questions, 0 failures. Counterfactual **0.735 SubEM / 0.410 F1** (sh_6k 0.800, sh_32k 0.670); base **0.450 / 0.114**. F1 0.410 is by a wide margin the highest this project has measured. Set against the published FC-SH column: HippoRAG-v2 54.0, BM25 48.0, Cognee/MemGPT 28.0, Mem0 18.0, Zep 7.0, and GPT-5-mini at 400K context 78.0. | Measured here 2026-09-06. **The uncomfortable half is the honest half.** With the ported prompt — the closest thing we have to their standardized template — facts+walk scores **0.450, below BM25's published 48.0**. The margin over the field comes mostly from a reader instruction that is not a property of our memory system, and a competitor handed the same instruction would plausibly gain too. Nothing here measures that, and it is the next thing to measure rather than the next thing to assume. Other scope: 2 of 4 single-hop samples (6k, 32k; the 64k and 262k samples are unmeasured under the cap and were our *strongest* uncapped in E38), our chunking at 1000 against their 4096, and the single-hop no-memory floor is 0.238 (E65), so 0.735 is a margin of +0.497 over answering with no memory at all. |
| E70 | **On multi-hop the architecture earns +0.405 of the 0.430, not the prompt.** The control: chunks only — facts off, graph off, verified `facts=false graphHops=0` from `/config` — with the *same* counterfactual prompt, same cap, same k, 200 multi-hop questions, 0 failures. **0.025 SubEM** (mh_6k 0.040, mh_32k 0.010) against facts+walk's **0.430**. The full multi-hop grid under the published cap: chunks+ported prompt is untested, chunks+our prompt **0.025**, facts+walk+ported prompt **0.000**, facts+walk+our prompt **0.430**. So the prompt is *necessary* — the ported one scores zero even with the whole architecture behind it, because a verbose answer is cut off before it reaches the value — and nowhere near *sufficient*. | Measured here 2026-09-06. **This retracts the speculation I recorded an hour earlier**, that the published field's multi-hop collapse to 2–5 might be the 10-token cap punishing verbose readers rather than memory failing. It argues the other way: with a cap-friendly prompt *and* chunk retrieval we still score 0.025, which is exactly where the published memory systems sit (Mem0 2.0, Zep 3.0, Cognee 3.0, MemGPT 3.0, HippoRAG-v2 5.0). Our chunks arm lands in the competitor band; our facts+walk arm is 8.6x above it. That is an internal ablation rather than a cross-protocol comparison, which makes it the strongest evidence we have that the differentiation is architectural. Still 2 of 4 multi-hop samples and one competency. |
| E71 | **RETRACTION AND DECOMPOSITION: on multi-hop, fact extraction earns +0.335 and the graph walk earns +0.065 — I had attributed the whole +0.405 to the walk.** Walk-depth sweep, facts on, counterfactual prompt, published cap, mh_6k + mh_32k, 200 questions per arm, 0 failures, each arm's `graphHops` verified from `/config` before it ran. SubEM by depth: **0 hops 0.360**, 1 hop 0.415, 2 hops 0.415, 3 hops 0.425. Against E70's chunks-only-same-prompt 0.025, the decomposition is **atomisation +0.335, traversal +0.065**. The curve **saturates at 1–2 hops**; the third hop is worth 0.010, one question at n=200. F1 rises more from the walk than SubEM does (0.259 → 0.319). | Measured here 2026-09-06. **This contradicts E15**, which concluded "fact atomisation without traversal makes multi-hop worse, not better; traversal is what pays it back" from facts-alone 0.000 against facts+walk 0.400 at n=15. E15 was measured through the **ported prompt**, uncapped — the reader that E59 shows discards its evidence. With a reader that uses what it is given, atomisation alone reaches 0.360 and the walk adds a sixth of what E15 implied. **E15's conclusion is now suspect as an artifact of the reader, not a property of retrieval**, and its arm needs re-running before the "extraction and traversal are one technique" claim is repeated. Unplanned replication: this sweep's 3-hop arm scored 0.425 against the separate earlier run's 0.430 — one question apart, on independent ingests. |
| E72 | *(superseded by E80: measured under a prompt that was not the protocol's — see E78)* **Full Conflict_Resolution under the published protocol: FC-SH 65.0, FC-MH 35.8, SF average 50.4. Top of the memory-agent field on both columns; past the long-context ceiling on multi-hop.** All 8 FactConsolidation samples x 100 questions = 800, **0 failures, 0 retries**, on a bench box with the artifact's sha256 and commit recorded beside it. facts+3-hop walk verified `facts=true graphHops=3` from `/config`; published 10-token answer cap; their retrieval budget (chunk 1000, k=10); counterfactual prompt. Per sample — mh 0.500 / 0.340 / 0.390 / 0.200, sh 0.690 / 0.680 / 0.640 / 0.590. **Against the best published memory system (HippoRAG-v2 54.0 / 5.0 / 29.5): SH +11.0, MH +30.8, average +20.9.** Against the best published anything — GPT-5-mini at 400K context, which holds no memory at all (78.0 / 28.0 / 53.0): **MH +7.8**, SH −13.0, average −2.6. | Measured here 2026-09-06. **The 2-sample partials overstated it and the full set brought it down**: SH 0.735 → 0.650, MH 0.425 → 0.358, because the 64k and 262k haystacks are harder (mh_262k is the floor at 0.200). Comparison provenance: our column is measured here under their answer cap and retrieval budget; their column is *read from Table 3* and has not been reproduced by us. The remaining gap to the long-context model is entirely single-hop, and this arm used **their** chunk/k rather than ours — E63/E64 measured k=4 beating k=10 and 64-token records beating 1,000-token ones, so the single-hop number is not our best configuration. |
| E73 | *(framing retracted by E78: the prompt called "theirs" here is not the protocol's — see E78 before quoting this row)* **The architecture and the reader are super-additive: neither works without the other, and together they are worth 15x the sum of their parts on multi-hop.** Both full 8-sample arms, 800 questions each, 0 failures. With the ported prompt our facts+3-hop-walk system scores **FC-SH 41.8 / FC-MH 0.5 / SF avg 21.1** — *below* BM25's published 25.5. With the counterfactual prompt, the same server, same store, same cap: **65.0 / 35.8 / 50.4**. Laying the multi-hop cells out as a 2x2 against E70's chunks controls: chunks+ported ≈0, chunks+ours **0.025**, facts+walk+ported **0.005**, facts+walk+ours **0.358**. The two main effects sum to 0.030; the joint effect is 0.358. **The interaction is +0.328 — an order of magnitude larger than either lever alone.** | Measured here 2026-09-06. This is the most defensible statement the campaign supports, and it is more interesting than either half: **atomised, superseded claims are unusable by a reader that overrides them with prior knowledge, and a reader told to trust its context has nothing worth trusting unless the store has resolved the contradictions first.** It also explains why the published field clusters at 2–5 on multi-hop while a 400K-context model reaches 28 — the memory systems are handing a reader evidence it will not use, and the long-context model has no such layer to fight with. **The honest headline for a like-for-like comparison is 21.1, not 50.4**: under their standardized prompt we are mid-field. The prompt is ours to ship, but it is not a memory-architecture result, and any competitor could adopt it. |
| E74 | **Head-to-head against HippoRAG-v2 with the reader held identical: the multi-hop interaction is ours, not any structured store's.** HippoRAG-v2 run by us on the box — its own OpenIE, graph construction and personalised PageRank, `retrieve()` used as a pure retriever and its `rag_qa` deliberately not called so the reader stays constant. Identical dataset, samples, 1,000-token chunking, k=10, gpt-4o-mini at temperature 0, and the published 10-token cap. 100 questions per cell, 0 failures. **mh_6k: HippoRAG 0.000 → 0.040 with our prompt; ours 0.000 → 0.500.** sh_6k: HippoRAG 0.140 → 0.390; ours 0.500 → 0.690. Prompt lift on multi-hop is **+0.04 for HippoRAG against +0.50 for us**. | Measured here 2026-09-06. **This is the experiment E73 said was needed and it answers it**: a reader told to trust its context does almost nothing for HippoRAG's multi-hop retrieval and transforms ours, so the +0.328 interaction belongs to our atomisation and supersession rather than to structured retrieval in general. Single-hop is the reverse story — the prompt helps HippoRAG *more* than us (+0.25 vs +0.19) — which is consistent with single-hop being the crowded, contestable band. **CALIBRATION NOT PASSED, and this row must not be read as a statement about HippoRAG's published score**: our arm gives sh_6k 0.140 under the ported prompt where the paper reports FC-SH 54.0, and three things differ — chunk 1,000 against their 4,096, `text-embedding-ada-002` against the `_nv` config's NV-Embed-v2, and one sample against a 4-sample mean. The controlled comparison above is valid because both systems saw identical conditions; the comparison to Table 3 is not, until the calibration arm reproduces their number. |
| E75 | **`retrieve-num` in facts mode peaks at k=40: multi-hop +0.110, single-hop flat.** 4 samples (mh_6k, mh_64k, sh_6k, sh_64k) x 100 questions per arm, facts+3-hop walk, counterfactual prompt, published cap, 0 failures. MH by k: 10 → **0.360**, 40 → **0.470**, 100 → 0.450, 250 → 0.430. SH: 0.735 / 0.725 / 0.665 / 0.700. Combined SubEM peaks at k=40 (0.598 against 0.547 at k=10) and F1 with it (0.362 vs 0.343). | Measured here 2026-09-06. The shipped default `k=10` was leaving 0.110 of multi-hop on the table, and **E63's "raising k hurts" did not transfer**: that was measured over 1,000-token records where a slot buys eighty irrelevant neighbours, and over atomic claims the same knob is worth +0.110 up to a point. The turn-over past k=40 is the distractor effect arriving late rather than not at all. At k=40 the reader sees roughly 600 tokens of claims — still a fraction of the ~10,000 the published systems read, so this is a *precision* result and not a budget one. 2 samples per hop; the full-coverage run at k=40 is what decides whether it moves the headline. |
| E76 | *(superseded by E80: measured under a prompt that was not the protocol's — see E78)* **Full Conflict_Resolution at k=40: FC-SH 65.5, FC-MH 38.2, SF average 51.9 — 1.1 points from the top of the entire published table.** All 8 samples x 100 questions, facts+3-hop walk, counterfactual prompt, published cap, 0 failures. Per sample mh 0.530 / 0.380 / 0.390 / 0.230, sh 0.770 / 0.630 / 0.650 / 0.570. Against k=10's 65.0 / 35.8 / 50.4 the tuned default is worth **+0.5 SH, +2.4 MH, +1.5 average** — not the +11.0 multi-hop the 2-sample sweep implied. **FC-MH 38.2 now exceeds every published row including the 400K-context model's 28.0 (+10.2); FC-SH 65.5 exceeds the best memory system by +11.5; the SF average trails only GPT-5-mini's 53.0, by 1.1.** | Measured here 2026-09-06. **The third time today a 2-sample estimate overstated its full-coverage number** (SH 0.735→0.650, MH 0.425→0.358, k-gain 0.110→0.025→0.024 here). Treat any 2-sample figure on this dataset as an upper bound. The remaining 1.1 points sit entirely in single-hop, where E64 measured 64-token records worth +0.040 at 2 samples — untested at full coverage and untested in combination with facts+walk. |
| E77 | **HippoRAG-v2 calibration: 26.0 against a published 54.0, and the reader was worth 8 of the missing 28.** Driving it exactly as MemoryAgentBench does (`rag_qa`, agent.py:840-843) at their chunk 4096, k=10, all 4 single-hop samples, 400 questions, 0 failures: sh_6k 0.250, sh_32k 0.310, sh_64k 0.280, sh_262k 0.200, **mean 0.260**. Progression of the calibration: our reader at chunk 1000 **0.140** → our reader at chunk 4096 **0.180** → their reader at chunk 4096 **0.260** → published **0.540**. | Measured here 2026-09-06. Chunk size was worth +0.04 and their QA prompt +0.08; **28 points remain unexplained and the arm does not calibrate.** The outstanding suspect is the embedder: `agent.py` hardcodes `text-embedding-ada-002` for the `_openai` variant, which is OpenAI's oldest and weakest, while the config actually present in the repo is `hippo_rag_v2_nv` — NV-Embed-v2, a 7B GPU encoder near the top of MTEB, and almost certainly what Table 3's row was produced with. A `text-embedding-3-large` arm is running to size that gap. **Until this reproduces, no number of ours may be set beside Table 3's HippoRAG row** — E74's controlled head-to-head is unaffected, because there both systems ran under identical conditions. |
| E78 | **RETRACTION OF THE PROMPT FRAMING: MemoryAgentBench has a FactConsolidation-specific prompt our port never carried, and neither of our two prompt arms was it.** `utils/templates.py` defines a per-dataset `query` template and `conversation_creator.py:184` formats it **into the question**, so it is not a system message an adapter may substitute — every agent in the published table received it. For FactConsolidation it states that facts carry serial numbers and *"the newer fact has larger serial number… solve the conflicts… by finding the newest fact"*, instructs the model to answer *"**only** from the knowledge pool… rather than the real facts in real world"*, demands *"a very concise answer without saying other words"*, and supplies a **worked counterfactual example** (president of Russia → "Donald Trump"). Our port used a generic `"You are a helpful AI assistant. Answer questions based on the provided context."` — the base adapter's default path. **Measured consequence: HippoRAG-v2 on sh_6k goes 0.160 → 0.850** (n=20) once given the protocol's own prompt with `text-embedding-3-large`. | Found here 2026-09-06 while diagnosing why HippoRAG would not calibrate. **This invalidates the framing of E58, E60, E69 and E73, not necessarily their numbers**: those rows compared "the ported prompt" against "our counterfactual prompt" and called the first one theirs. It was not. My counterfactual prompt turns out to be an independent reinvention of three of the four elements above, missing the worked example. So the honest reading of E73's 2x2 is *two prompts, neither of which is the protocol's*, and the "like-for-like 21.1" figure in E73 is **not** like-for-like. `--prompt bench` now carries the template verbatim (extracted programmatically, asserted to contain the guardrail, the counterfactual instruction and the worked example). Both systems are being re-run under it; until those land, **no Conflict_Resolution comparison in this file is settled**. |
| E79 | **CALIBRATION PASSES: we reproduce HippoRAG-v2's published FactConsolidation row to within 3 points.** Driven under the protocol's own prompt (E78), `text-embedding-3-large`, chunk 4096, k=10, all 8 samples x 100 questions, **800 questions, 0 failures**. Measured by us: sh 0.680 / 0.630 / 0.560 / 0.380 → **FC-SH 56.2**; mh 0.180 / 0.090 / 0.030 / 0.050 → **FC-MH 8.8**; **SF average 32.5**. Published: 54.0 / 5.0 / 29.5. Deltas **+2.2 / +3.8 / +3.0**. | Measured here 2026-09-06. **This is the gate every competitive claim in this file was waiting on**, and it took four attempts to pass: our reader at chunk 1000 gave 14.0, our reader at 4096 gave 18.0, their `rag_qa` at 4096 gave 26.0, and the protocol's own prompt with a modern embedder gives 56.2. The prompt was worth ~30 of the 40 points. Running slightly *above* published is consistent with `text-embedding-3-large` being a stronger encoder than the `_nv` config's NV-Embed-v2 on this task, or with sampling — either way it is a faithful reproduction and **comparisons against the published table are now licensed, provided both sides run under this protocol.** Our own 65.5 / 38.2 / 51.9 was measured under a *different* prompt and is therefore not yet comparable; that arm is running. |
| E80 | *(read with E81: 24.5 of this average comes from a reader instruction no deployment can give; the production-prompt number is 36.2)* **State of the art on MemoryAgentBench Selective Forgetting: SF average 60.8, against a published best of 53.0 — and the multi-hop column is +16.0 over any published method.** Under the protocol's own FactConsolidation prompt (E78), the published 10-token cap, facts + 3-hop walk, k=40, chunk 1000, all 8 samples x 100 questions, **800 questions, 0 failures, 0 retries**, server verified `facts=true graphHops=3` from `/config`. Per sample — sh 0.840 / 0.770 / 0.790 / 0.700 → **FC-SH 77.5**; mh 0.610 / 0.440 / 0.440 / 0.270 → **FC-MH 44.0**. **Against HippoRAG-v2 run by us on the same harness and prompt (E79, calibrated to within 3 points of its published row): +21.3 SH, +35.2 MH, +28.2 average.** Against the strongest published row of any kind, GPT-5-mini at 400K context: **+16.0 multi-hop, +7.8 average**, −0.5 single-hop. | Measured here 2026-09-07. **This supersedes E72 and E76**, which were measured under a prompt that was not the protocol's; the protocol's prompt is *stronger* than my counterfactual one and lifted us 51.9 → 60.8 and HippoRAG 29.5 → 32.5. F1 also rises to the highest yet recorded here (0.617 on mh_6k against ~0.4 previously). **Asymmetry to state plainly: our chunk size and k were tuned by us (E64, E75) while HippoRAG ran at the configuration that reproduces its published row.** That mirrors the paper's own practice of per-system chunk settings, but it is not a like-for-like sweep, and a HippoRAG arm at our chunk/k is owed before this is quoted as a controlled margin. Single-hop remains within noise of the long-context ceiling; the multi-hop column is where the result is not close. |
| E81 | *(superseded by E83: with a deployable prompt that demonstrates the format, the enterprise number is 57.6, not 36.2)* *(substantially corrected by E82: 83% of the loss is answer-cap truncation of a restated question, not supersession; the store's share is ~55 of 800)* **The enterprise number is 36.2, not 60.8: removing the benchmark's own reader affordance costs 24.5 points, and that is supersession failing to do its job.** MemoryAgentBench's FactConsolidation prompt tells the reader *"the newer fact has larger serial number… solve the conflicts by finding the newest"* — an instruction **no deployment can give**, because production corpora have no serial numbers. Replacing it with a generic production prompt (answer only from retrieved memories; they outrank world knowledge; be brief — asserted to contain no ordering hint, no worked example, no dataset vocabulary), same server, same k=40, same cap, all 8 samples, 800 questions, 0 failures: **FC-SH 46.8, FC-MH 25.8, SF average 36.2** against 77.5 / 44.0 / 60.8. Cost of the affordance: **−30.8 SH, −18.2 MH, −24.5 average.** | Measured here 2026-09-07. **This is the number that belongs in any enterprise claim, and the 60.8 must always be quoted with the affordance named.** The result is also a direct verdict on our store: a system that resolves contradictions *at write time* should not care whether the reader is told how to resolve them, because the retired claim should never reach the prompt. Losing 24.5 points says supersession is under-firing — the stale value is still being retrieved and is still winning. That is an admission-path defect, not a prompting one, and it is now the highest-value engineering target in the project. **Competitive position also changes**: against HippoRAG measured *with* the affordance (32.3), multi-hop still holds decisively (25.8 vs 8.3) but single-hop inverts (46.8 vs 56.3). The fair production comparison needs HippoRAG under the same generic prompt and is running. |
| E82 | **CORRECTION TO E81: 83% of the production arm's failures are the 10-token answer cap truncating a restated question, not memory failing.** Diagnosing the 460 losses E81 dismissed as "wrong for another reason": of the production arm's 510 failures, **425 hit the cap** and 269 begin with "The/A/In/Which" — the model answers *"The capital of the country of origin for the sport"* and runs out of tokens before reaching the value. Median answer length is **10 tokens against the benchmark prompt's 2**, and under that prompt only **2 of 314** failures hit the cap. The benchmark's prompt does not merely *say* "be concise": it ends with `Answer:` after a worked example showing `Answer: Donald Trump`, **demonstrating the output format**. My production prompt stated the same requirement in words and the model ignored it. | Measured here 2026-09-07. **E81 attributed the 24.5-point gap primarily to supersession under-firing; that was wrong and is my second over-attribution of the day** (the first credited the graph walk with atomisation's +0.335). Supersession failure is real but bounded: ~55 of 800 answers returned a known-superseded value, against 425 lost to formatting. **The consequence is favourable and must not be over-claimed in the other direction**: a worked example is *generic prompt engineering with no dataset vocabulary*, so recovering this is legitimate for a shipped product — but it has not yet been measured. The `production-example` arm decides it. Until then, neither 36.2 nor 60.8 is the enterprise number. |
| E83 | **The enterprise number is 57.6 — still above the best published row of any kind — and the benchmark's affordance is worth 3.1 points to us against 13.0 to HippoRAG.** Deployable prompt (no serial numbers, no dataset vocabulary; a worked counterfactual example and "answer only from the retrieved memories"), all 8 samples, 800 questions, 0 failures. **FC-SH 74.5, FC-MH 40.8, SF average 57.6.** Paired against every other arm: ours under the benchmark's own prompt 60.8, HippoRAG under the benchmark's prompt 32.3, HippoRAG under this same deployable prompt **19.2**. So removing the instruction that tells a reader how to resolve conflicts costs **us 3.1** and **HippoRAG 13.0 — four times more.** | Measured here 2026-09-07. **This is the number for any enterprise claim** and it clears the strongest published row of any method, GPT-5-mini at 400K context, by **+4.6**; against HippoRAG on the identical prompt it is **+38.4**. **It also supersedes E81's "the enterprise number is 36.2"**, which measured a prompt of my own that told the model to be brief instead of showing it (E82). The 4x asymmetry is the cleanest statement of what supersession is worth: HippoRAG returns passages holding both the stale and the current value, so its reader must be told which to prefer; a store that retired the stale claim at write time is far less sensitive to whether anyone says so. |
| E84 | **The vocabulary fix works: supersession on the failing pair goes 3/6 → 6/6, and the mechanism is convergence within a scope rather than global determinism.** Re-run of E71's probe against the build carrying `knownPredicates` (`commit=e01b17e`, sha recorded on the box), 6 repetitions per pair, fresh scope each time. Bengaluru continent → Oceania now supersedes **6 of 6** where it managed 3 of 6; the three stable pairs stay at 6/6. **The predicates are still not globally stable** — across the six scopes the relation was named `located-in` three times, `location` twice and `located` once — but **within** each scope the second document reused the first's name, which is all supersession needs. | Measured here 2026-09-07. The distinction matters for what we may claim: feeding a scope's known relations back into extraction does **not** make the extractor deterministic, and a claim that it does would be wrong. It makes each memory *self-consistent*, which is the property correction actually depends on. It also means the portability risk from arXiv 2609.05339 stands unaddressed — their KG-fixed uses a schema shared by *every* model, ours agrees only with itself, and a store whose relation names differ per scope has untested portability across a writer swap. The system-level effect (the ~55-of-800 stale-value answers) is a separate measurement and is running. |
| E85 | **The vocabulary fix is worth +6.8 multi-hop at the system level, and the deployable configuration now exceeds the benchmark-prompt one.** Full 8 samples, 100 questions each, 800 total, 0 failures, deployable prompt, k=40, on the build carrying `knownPredicates` (`commit=e01b17e`). **FC-SH 75.5, FC-MH 47.5, SF average 61.5** against the same arm before the fix at 74.5 / 40.8 / 57.6 — **+1.0 / +6.8 / +3.9**. Per sample the gain concentrates where fragmentation had most room: mh_64k **0.350 → 0.560**, mh_32k 0.410 → 0.460, while mh_262k moved −0.010. **61.5 also clears our own benchmark-prompt arm (60.8) by +0.7**, so the best configuration we have no longer depends on an instruction a customer cannot give. | Measured here 2026-09-07. Against the field: **+8.5 over the strongest published row of any method** (GPT-5-mini at 400K context, 53.0) and **+42.3 over HippoRAG-v2 under the identical prompt**. Caveats that bound it: **n=1**, and the only same-config replication in this campaign is HippoRAG's 0.7 spread — so the +6.8 on multi-hop is comfortably outside that and the +1.0 on single-hop is not. The mechanism is E84's: extraction converges on a vocabulary *within a scope*, so corrections that previously fell between two names for one relation now land. mh_64k moving 0.21 on its own is the largest single-sample swing recorded here and deserves a replication before it is quoted alone. |
| E86 | **`MemoryFilter.knownAt` was declared, settable, and honoured by nothing — found by applying Datomic's model to our own code.** The filter has carried a transaction-time field since it was written; `recall` read only `validAt` and ignored it, there was no wither for either temporal field, and the only test touched construction rather than effect. So a caller could ask "what did the system know on Monday", set the field, and receive a confident answer to the question it had *not* asked. Fixed on the recall path, `withValidAt`/`withKnownAt` added, and pinned by `KnownAtRecallTest`: a memory recorded on Tuesday is absent as of Monday, present as of Wednesday, and unaffected when the filter is unset. | Found here 2026-09-07 while auditing what of Datomic's design already applied (`docs/proposals/datomic-concepts.md`). **The same defect class this project keeps paying for** — a jar with no reranker, a `vectorsVersion` nothing read, a chunk-size preflight never used — arriving this time through an API field rather than a build or a config. No measurement is invalidated, because nothing had ever set it. It matters because the two axes answer different questions: a fact can have been true all along and only recorded on Tuesday, and *"why did the agent not know this on Monday"* is answerable only by transaction time — which is the question an incident review actually asks. |
| E87 | **Cardinality now lives on the relation, where E14 said it belonged — the declared vocabulary overrules the extractor's per-claim guess.** `PredicateVocabulary.Term.singleValued` has existed since the vocabulary was written and **the store never consulted it**: `isMultiValued` read only `cardinality=one\|many` from each record's metadata, written by the extraction model on every claim. So a deployment could declare `language` multi-valued and be overruled on every write, and one predicate could disagree with itself between records — supersession firing on Monday's claim and not Tuesday's for no reason a user could see. Order is now: the declared schema when it has an opinion, then the record's metadata, then single-valued. Four tests pin it, asserting on the `AdmissionDecision` rather than through retrieval. | Implemented here 2026-09-07, from `docs/proposals/datomic-concepts.md` §2.4 — temporal databases put cardinality on the attribute and store it once. **The default vocabulary is empty, so with none declared this is byte-for-byte the behaviour every row in this file was measured under.** This is the second dead field the Datomic audit turned up in one sitting (with `knownAt`, E86), and both had the same shape: a capability declared in the API, never read by the engine, and therefore silently inert to anyone who configured it. The server now builds **one** `PredicateResolver` bean shared by extraction and the store, because two copies could disagree about what a relation means. |

| E110 | **Re-baseline on vectors 0.1.32 / models 0.5.9 / modeljars 0.1.73: the library bump has no effect on the conflict-resolution headline cell that the harness can resolve.** Same protocol as E92 (facts, 3-hop narrated walk, supersede, k=40, 1,000/100, 10-token cap, deployable prompt, gpt-4o-mini reader), 8 samples × 100 questions, 0 failed questions in any arm. Main `655462a` with the new pins: **62.79 ± 2.25** (n=3: 62.88, 60.50, 65.00). Same code with the old pins, same day: **64.62** (n=1). The campaign's own frozen commit `2d99d81` with its own pins, rebuilt and run the same day: **60.75** (n=1) against its September **63.79 ± 0.69**. New-pins versus old-pins on identical code: −1.83, inside the ±2.9 resolution (E104); the three-point move of the frozen build between September and today, with nothing in the build changed, is run-to-run noise and/or drift in the hosted reader and extractor, which the harness addresses by the alias `gpt-4o-mini`. | Measured here 2026-10-31, `benchmark-results/2026-10-31-w0-rebaseline/` (raw logs, result JSON, `/config` assertions, jar hashes, preflight records, box inventory). **Licenses** comparing September and current-pin numbers at the ±2.9 resolution; **does not** license quoting a single run or re-asserting 63.79 as today's value — today's honest estimate for the cell is 62.79 ± 2.25. **Owed**: pin the reader and extractor to a dated snapshot in the harness before any further cell (W1); the campaign's cells cannot be retro-pinned. *Done 2026-10-31 (W1.1): aliases are refused by harness and server, response-named ids are recorded, preflight reads them back; see the Model pins note at the top.* *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). The near-duplicate label has no path to this harness's reader (it reads hit text; consolidation off), and the recall-floor effect was not replayed (the stored facts are not on disk): undetermined.* |
| E112 | **First judged LongMemEval-S number: 68.07 ± 0.42 judged accuracy (n=3), floor 5.80, margin +62.3.** The benchmark's own protocol read at source (commit 9e0b455f): user turns indexed per question, hybrid k=50, hits expanded to rounds, the step-by-step reading prompt, reader `gpt-4o-mini-2024-07-18`, judge `gpt-4o-2024-08-06` under the per-type prompts; deployable retrieval defaults, gemma-300m in-process, no fact extraction. Replicates 68.40 / 67.60 / 68.20, 95% t-interval [67.04, 69.10]; task-averaged 68.61 ± 0.95; abstention 73.3. Per type (arm / floor): single-session-user 94.8 / 2.9, single-session-assistant 84.5 / 23.2, knowledge-update 76.9 / 2.6, temporal-reasoning 63.9 / 3.0, multi-session 52.6 / 5.3, single-session-preference 38.9 / 3.3. Every type's margin over the floor is far outside the replicate interval. | Measured here 2026-11-01, `benchmark-results/2026-11-01-w1.2-longmemeval-judged/` (raw per-replicate evidence, manifests, `regenerate.sh`). **Judged accuracy, never beside E5's recall@k / MRR, and not comparable to the self-reported 94–96 band** (other judges, readers, budgets; W1.4 re-runs one of them under this protocol). The benchmark's own `evaluate_qa.py` agreed with our judge on 100 of 100 sampled labels. Two server defects found and filed, neither affecting evidence here: #64 (near-duplicate store returns the neighbour's id; harness maps back by session+text, ~7.5 % of hits) and #65 (turns over the embedder's 2048-token window refused with 400: 188 of 122,407, none a `has_answer` turn). **Where to work**: multi-session and temporal-reasoning (266 of 500 questions, 52.6 and 63.9) and preference (38.9). *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). Gold evidence in the reader's context changed on 19 of 119 replayed questions, every one a loss, all through near-duplicate ids answered before #88, none through the recall floor. Listed for re-run on a jar carrying #88 and #209.* |
| E113 | **First LoCoMo-10 numbers: Mem0-judge accuracy 74.87 ± 0.34 on categories 1–4 (n=3), floor 25.78, margin +49.1; LoCoMo F1 46.15 ± 0.25 over all five categories, floor 19.21.** LoCoMo's own reading prompt (dialog RAG, k=50 turns in rank order, short-phrase answers, 32 tokens), reader `gpt-4o-mini-2024-07-18`, deployable retrieval defaults, no fact extraction; scored by LoCoMo's Porter-stemmed F1 (re-implemented, 0 differences against the clone's functions on 120 rows) and by the Mem0 paper's judge prompt (alias pinned to `gpt-4o-mini-2024-07-18`, categories 1–4 as its code does). Per category, judge k=50 / floor: single-hop 83.8 / 31.8, multi-hop 68.0 / 23.4, temporal 65.4 / 9.4, open-domain 48.3 / 35.4; adversarial under LoCoMo's rule 63.0 (floor 38.8). k=10 (n=3): judge 66.90 ± 0.48, F1 48.33 ± 0.05, adversarial 75.9 — less context, more abstention. **Open-domain is the weak category**: the smallest judged margin (+12.8) and F1 below the floor (18.35 vs 23.38); temporal is not weak here (second-largest margin). | Measured here 2026-11-01, `benchmark-results/2026-11-01-w1.3-locomo-judged/` (raw per-run evidence, manifests, `regenerate.sh`). LoCoMo is CC BY-NC 4.0: its code and data stay outside the repository (`locomo_upstream/PROVENANCE.md`); 444 of 446 adversarial entries carry only `adversarial_answer`, which the (a)/(b) form uses. **Not comparable** to the Mem0 paper's rows (their answerers, ten judge runs), the LoCoMo paper's rows (gpt-3.5-turbo, DRAGON, F1), the vendors' 2026 numbers (a different judge), or E112. The floor is high because the judge is generous by instruction and the reader guesses plausible phrases about named speakers; every margin is read against it. *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). Not replayed (no cached vectors for LoCoMo's turns): undetermined. The raw rows show the id-collision symptom in 1,773 to 1,778 of 1,986 contexts per replicate.* |

| E111 | **E8 reproduces exactly on the current libraries, because the gemma embedding path is byte-identical across the bump.** Same cell as E8 (LongMemEval-S questions 0–124, 119 scored, k=5, brute-force, fresh embedding cache), merged by query count over three shards: semantic-only **0.744 / 0.715**, lexical-only **0.623 / 0.642**, hybrid rrfK=1 **0.774 / 0.771** against September's 0.744 / 0.715, 0.623 / 0.642, 0.774 / 0.770 — the 0.001 is rounding across different shard partitions, below one question. Fresh `embeddinggemma-300m` Q8 vectors compared with the September cache for every shared text: **19,490 of 19,490 and 416 of 416 bit-identical** (cosine 1.0, max component difference 0.0), across models 0.3.31→0.5.9, vectors 0.1.20→0.1.32 and two machines (AVX2 workstation, AMD EPYC box). | Measured here 2026-11-01, `benchmark-results/2026-10-31-w0.1-embedder-requal/` (shard logs, merged table, vector caches, comparison output, preflight and teardown records). **Licenses** carrying E8's parity claim onto the current build unchanged. **Does not** test other kernels the x86 numerics note may touch (decoder paths), and the API side remains September's recorded vectors. Issue #4 (W0.1). |
| E114 | **A leader calibrated and compared under one protocol: MemPalace raw reproduces its published 96.6 % R@5 exactly (500 of 500 questions with identical top-5 session sets and order), and under E112's reader, reading prompt, judge and floor it scores 71.60 ± 0.80 judged accuracy at five sessions (13,568 reader tokens, n=3) and 70.53 ± 1.15 at ten (25,952 tokens, the budget E112 read), against our 68.07 ± 0.42.** At half our context its 95 % t-interval [69.61, 73.59] is clear of ours [67.04, 69.10]; at matched context [67.66, 73.40] the intervals overlap at n=3, so the matched-budget lead is suggested, not established. Doubling the session budget did not move the leader outside its own interval. Per type (k=5 / k=10 / ours): single-session-assistant 94.6 / 96.4 / 84.5, knowledge-update 80.8 / 84.6 / 76.9, multi-session 60.1 / 54.6 / 52.6, single-session-preference 53.3 / 32.2 / 38.9 (30 questions; not stable at n=3), single-session-user 89.5 / 96.7 / 94.8, temporal-reasoning 62.7 / 62.2 / 63.9. The embedder is a 22M MiniLM against our 300M gemma; **the retrieval unit — whole sessions against user turns expanded to rounds — is the difference.** A published null for "our deployable retrieval is competitive on LongMemEval at this unit", and the measured gap #67 targets. | Measured here 2026-11-02, `benchmark-results/2026-11-02-w1.4-leader-calibration/` (calibration log, compact retrieval file, six replicates' raw evidence, `regenerate.sh`; DEVIATIONS D1–D4: the leader's script re-implemented from source because executing the clone was refused by tooling policy, chromadb version, judged rather than recall protocol, two budgets). No other MemPalace number is comparable to ours. |
| E115 | **The oracle-split control: with retrieval difficulty removed our pipeline reaches 77.20 judged accuracy under E112's exact protocol, +9.13 points over the real split's 68.07 ± 0.42 — the inflation an oracle-split number carries, and a reader ceiling.** `longmemeval_oracle.json` (revision `98d7416c24`, the same 500 questions with only their evidence sessions as the haystack: 1.9 sessions and 11 user turns per question against 244.8 in S), the E112 jar, reader `gpt-4o-mini-2024-07-18`, the step-by-step prompt, judge `gpt-4o-2024-08-06`, k=50 turns, n=1 (a control, never a headline, never averaged with an S result). Per type oracle / S: knowledge-update 83.3 / 76.9, multi-session 66.9 / 52.6, single-session-assistant 83.9 / 84.5, single-session-preference 56.7 / 38.9, single-session-user 97.1 / 94.8, temporal-reasoning 75.2 / 63.9; abstention 80.0 / 73.3. The hypothesis (twenty points or more) was wrong in size: with every evidence session in front of it the reader answers 77 % correctly, so on the real split retrieval costs about nine points and the reader about twenty-three. agentmemory's 96.20 is measured on this split with another reader and judge; quoted only with this Δ beside it. | Measured here 2026-11-02, `benchmark-results/2026-11-02-g12-oracle-split-control/` (raw results, hypotheses and judged jsonl, `regenerate.sh`; run on the dev laptop, stopped by a 2-hour limit at 400/500 and resumed from its checkpoint with `run_longmemeval.py --resume`, one verdict per question). *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). Gold evidence in the reader's context changed on 23 of 119 replayed questions, every one a loss, all through near-duplicate ids answered before #88. Listed for re-run with E112.* |
| E116 | **The vendor's judge prompt adds +3.40 points to identical answers under gpt-4o-2024-08-06 and +0.47 under gpt-5-2025-08-07: the leniency depends on the judge model, and the judge is not where the vendor's 93–94 comes from.** E112's three replicates (1,500 answers) re-judged under mem0's unified "lean toward yes" prompt (clone `4b61c5d`, sha recorded, the vendor's last-line verdict rule), no new answers. gpt-4o-2024-08-06: 71.20 / 71.20 / 72.00 vs the official 68.40 / 67.60 / 68.20, mean Δ +3.40 (sd 0.53), 20–24 flipped to yes and 2–6 to no per 500. gpt-5-2025-08-07 (no temperature, no cap): 67.80 / 68.80 / 69.00, mean Δ +0.47 (sd 0.95), 6–11 to yes and 5–9 to no. Where the prompt moves verdicts is the same under both: single-session-preference up (+37.7 / +14.5) and the abstention subsets of knowledge-update and temporal-reasoning down (−5 / −17); everything else within two points. Quoted beside any self-reported LongMemEval table; the type-level flips are the caveat beside the preference and abstention slices. | Measured here 2026-11-02, `benchmark-results/2026-11-02-g9-judge-leniency/` (raw verdicts per answer for both models, per-model summaries, `vendor_judge_prompts.json` built from source, `regenerate.sh`). The gpt-5 arm was stopped by a 2-hour limit at 1,289 verdicts and resumed from its output files, one verdict per answer. |
| E117 | **Labelling MemoryAgentBench's retrieved memories oldest-first under the benchmark's own FactConsolidation prompt is a null: 65.38 ± 0.58 [63.95, 66.81] against rank order's 64.92 ± 0.73 [63.10, 66.74], n=3 each; rank order stays.** G11 (#77). One cpx62, one jar (`206abb16c81a`), dataset pinned to `7ea066982b14`, E80's protocol (facts + 3-hop walk + supersede, k=40, reader gpt-4o-mini-2024-07-18, 8 samples × 100 questions); the arms differ only in `--hit-order`. The oldest-first mean lies inside the rank interval, so the frozen rule fails at its first condition. Single-hop samples all moved up (0.7 to 4.3 points), multi-hop both ways (−7.4 to +5.0): not enough at n=3. Not tested: the production prompt, which has no serial-number rule. `benchmark-results/2026-11-02-g11-mab-pin-oldest-first/` (`regenerate.sh`). *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). The near-duplicate label has no path to this harness's reader (it reads hit text; consolidation off), and the recall-floor effect was not replayed (the stored facts are not on disk): undetermined.* |
| E118 | **On MemoryAgentBench's own ingestion axis (the benchmark's 4,096-token sentence chunks as the stored unit) our deployable configuration scores 48.33 ± 1.13 [45.52, 51.14] on Conflict Resolution, 14.5 points below E110's 62.79 ± 2.25 on 1,000/100-token windows; nothing is adopted.** W1.9 (#80), n=3 on one cpx62 and one jar, dataset pinned to `7ea066982b14`, E110's protocol otherwise (facts + 3-hop narrated walk + supersede, production prompt, k=40, reader gpt-4o-mini-2024-07-18). Single-hop 75.0 / 66.3 / 62.7 / 58.3, multi-hop 45.3 / 31.3 / 24.3 / 23.3 at 6k / 32k / 64k / 262k. The two axes are reported side by side; neither replaces the other. Not separable here: extractor-side versus reader-side effect of the larger unit. `benchmark-results/2026-11-02-g11b-mab-chunked-axis/` (`regenerate.sh`). *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). The near-duplicate label has no path to this harness's reader (it reads hit text; consolidation off), and the recall-floor effect was not replayed (the stored facts are not on disk): undetermined.* |
| E119 | **The shipped episodic and workflow lifecycles destroy gold evidence under every profile, on both datasets, so both are nulls and their default decay ships off. The nine timeless types keep 100 %.** W3.8 (#85). Every turn of LongMemEval-S (479 scorable questions, 236,041 turns, 896 gold turns in the same 854 sessions E10 counted) and LoCoMo-10 (10 conversations, 5,882 turns, 1,430 gold turns) was written as each registered type. Admission was bypassed, and nothing was touched after the write. The shipped `LifecycleMaintenance` then ran at question time. Gold surviving: episodic **36.16 %** on LongMemEval and **5.38 %** on LoCoMo; workflow **95.20 %** and **49.51 %**. Questions with all their gold intact: episodic 28.81 % and 5.35 %, workflow 92.07 % and 46.04 %. All five profiles run the same `TypeRegistry.discover()`, because no profile can set lifecycle constants, so this is one measurement reported five times. | Measured here 2026-11-04, `benchmark-results/2026-11-04-w3.8-gold-survival/`: protocol frozen in a commit before the run, `result.json` byte-identical over two runs, `summary.md` generated by `summarize.py`. Deterministic, with no model, embedder or network. **Upper bounds on LongMemEval:** 67 gold turns are dated after their own question and count as surviving. **Untouched evidence only:** an access extends TTL and resets the decay clock, and neither dataset records reads. **Does not** measure accuracy, admission, or which type a writer would choose. It executes what E10 derived by date arithmetic (E10 said 7-day TTL kills 40.0 % on LongMemEval). **Applied:** the built-ins are now timeless by default, and the reference constants are opt-in through `TypeRegistry.withReferenceDecay()`. A rerun on the new defaults keeps 100 % in every cell (`result-defaults-off.json`), and `-Dmemory.bench.goldSurvival.referenceDecay=true` reproduces this row cell for cell. |
| E120 | **The #200 score-scale bug moved what LongMemEval's reader saw, through near-duplicate labels and not through the recall floor: E112 and E115 are listed for re-run.** On the `vectors` route before #209 a hit scored `(1 + cos) / 2`, so the 0.90 near-duplicate threshold meant raw cosine 0.80 and the 0.0 recall floor let in memories at raw cosine ≤ 0. Replayed through the real `MemoryStore` admission and hybrid recall on both scales (`IndexScaleReplay`, gemma-300m vectors from the cache, 119 of 500 questions of each split; the rest are not in the cache and are not estimated): 2,778 of 29,020 stored LongMemEval-S memories (9.57 %) and 157 of 1,426 oracle-split memories were labelled near duplicates only because of the bug. A near duplicate is still written (`MemoryStore.java:865-867`), so nothing was dropped. Before #88, though, the store answered it with the neighbour's id, and the harness then read the later turn wherever the neighbour was retrieved. Gold in the reader's context changed on **19 of 119** (S) and **23 of 119** (oracle) questions, every one a loss. The floor changed no query's candidate set (0 and 0). The bound 3.80 and 4.60 points exceeds E112's sd 0.42. | Measured here 2026-11-04, `benchmark-results/2026-11-04-index-scale-impact/` (protocol frozen first, `inventory.md`, `summary.md`, `reproduce.sh`; local CPU, no model, no spend). Validated against the recorded runs: `stored_ids` error 2.58 for the bug arm against 17.63 for the fix arm over 240 question-replicates, and the oracle run's hit-to-turn mapping reproduced exactly on 93 of 119 questions (fix arm 49). The vectors are a proxy (the cache holds `"user: "` + content, the server embedded the bare content). **Undetermined**: E113 (LoCoMo; no cached vectors, but its raw contexts show the id-collision symptom on most questions) and every MemoryAgentBench row (the label has no path to that reader; the floor was not replayed). A re-run needs a jar with #88 and #209. |
| E121 | **No Apache-2.0 candidate measured on both datasets meets the #184 default-embedder tier. Granite-embedding 107M Q8_0, the lead default candidate, misses it on both: hybrid R@5 / MRR 0.7209 / 0.7275 on LongMemEval-S, against 0.757 / 0.753, and 0.8950 R@5 on HotpotQA 200, against 0.903.** #184 section 4.1. Setup: k=5, no rerank, brute-force exact search (`DatasetSweep.java:498`), RRF k=1. The gate reproduced gemma-300m exactly, per query on both datasets: S3 A1 HotpotQA 0.9125 / 0.9360 and LongMemEval-S 0.7744 / 0.7703. Lexical-only rows were identical for every arm. Granite's semantic-only recall equals the bar's (0.7459 against 0.7438 on LongMemEval-S), but its hybrid is 0.054 lower. MiniLM-L6 Q5_0 gives 0.6681 / 0.6265 and 0.8800 / 0.9012. That misses the fast tier's 0.674, a rung that was the Q4_K_M artifact. EmbeddingGemma 2 Q8_0 is the only candidate above both HotpotQA thresholds: 0.9375 / 0.9556 on raw text and 0.9400 / 0.9587 with its card prefixes, where the prefix effect is within noise. Qwen3-Embedding-0.6B Q8_0 gives 0.9100 / 0.9391 on raw text, which fails the quality tier's HotpotQA bar of 0.923. | Measured here 2026-11-08, `benchmark-results/2026-11-05-embedder-quality-184/`: protocol committed before any run, amendments dated, `results.md` generated by `summarize.py` from `raw/`. All vectors were reused from caches persisted before the interrupted first attempt; per-run hits and misses are in the README. Local laptop, no spend. **Not measured:** LongMemEval-S for EmbeddingGemma 2, stopped under the 8-hour rule at 0.22 texts/s, and for Qwen3, which projects to about 152 h at 0.100 texts/s; their default tiers stay open. Also not measured: Qwen3's prefix variant, stopped at 1,024 of 2,185 vectors; truncation counts for 512-token models, because cache hits are not counted; and latency, size and throughput (ModelJars#275). Quality is necessary, not sufficient (#184 sections 1–2). |
| E122 | **No serving design passes #267's stage 0 rule (ledger C8). Retire-and-re-derive (B), the router (C) and A-excise all serve 0 forgotten answers at k=all on both datasets, but each loses 7 of 431 non-sampled LoCoMo-10 answers (1.62 %, against `off`'s 0.00 %; the rule allows `off` + 1 point), and all 7 are answers whose only raw carriers were the forgotten turns.** Same data, seed 267 and forget set as the 2026-11-07 record (16 LongMemEval-S, 48 LoCoMo-10 questions), section 8/6 and 2/6 tiers, verbatim summariser, hashing embedder. `off`, `flag` and `retire-exclusive` re-ran on the same build: 16/16 and 48/48 leak, every column equal to the control. No live turn's content left the tier under any arm (live-source coverage loss 0). With a verbatim summariser B and A-excise serve identical text, so they differ only in cost: B made 69/70 (LongMemEval-S) and 101/109 (LoCoMo-10) summariser calls, A-excise 0, with 0 mapping or verify failures. At a fixed 10 units the router's LoCoMo-10 gold-in-top-10 is 60.79 % / 55.92 % against `off`'s 87.94 % / 93.04 %, at about 1,300 against 17,500-46,400 served characters, so that is not a budget-matched comparison. | Measured here 2026-11-08, `benchmark-results/2026-11-08-derived-leak-stage0/`: protocol and rule committed before the run, reproduction gate on the 2026-11-07 `off` arm passed, `results.md` generated by `summarize.py`. Deterministic, no model, no network. **No data on LongMemEval-S collateral** (one question per segment). **Does not** test citation accuracy from a real summariser (stage 1), reader accuracy, or a token-matched budget (stage 2). Whether a loss that is the forget itself should count as collateral is a rule question for the owner; the rule was applied as written. No production behaviour changed. |
| E123 | **C3 (#281): on LoCoMo-10, published observations and session summaries used beside raw turns (fused, or as extra keys that expand to their source turns) beat raw turns on gold-evidence coverage at a fixed reader-token budget; used instead of the turns, they do not. The kill criterion is not met: 5 of 7 units advance to #281's judged arm.** Hybrid, deployable defaults, gemma-300m, 1,535 category 1–4 questions, budgets in o200k tokens, noise bar 2 question-equivalents. Coverage raw / fused:observation / expand:observation / merge:observation (K = observations + turn, V = turn) / fused:summary / expand:summary at 1k: 0.653 / 0.724 / 0.724 / 0.725 / 0.733 / 0.685; at 4k: 0.788 / 0.817 / 0.827 / 0.833 / 0.841 / 0.824; at 13.6k: 0.961 / 0.951 / 0.968 / 0.966 / 0.967 / 0.963. Containment at 4k: 0.350 raw, 0.388 fused:observation, 0.358–0.373 for the others. Derivatives only: observations 0.707 / 0.799 / 0.808 coverage, running out at about 4.7k tokens and losing single-hop at every budget; summaries reach 0.997 coverage at 4k only through citation credit (a summary covers its session) while containment falls to 0.238 against 0.350. | Measured here 2026-11-08, `benchmark-results/2026-11-08-c3-c5-derivative-keys/`: protocol committed before any run (one dated amendment before any number), `results.md` generated by `summarize.py` from `raw/`, decision applied by the script. Gate: the new `DerivativeKeySweep` reproduced #184's LongMemEval-S gemma-300m rows 119/119 per query on both channels. Local laptop, no spend, no reader or judge (containment bounds a reader, C7). **One dataset, the generator's own consolidations; sets no default.** **C5 (#266) is pending:** its LongMemEval-S leg (the authors' released turn-userfact expansions, pinned) needs about 81,000 texts embedded, 20–42 h at the 0.53–1.09 texts/s measured on this shared laptop, beyond the 8-hour limit; MemoryAgentBench also not run. |
| E124 | **On a forget set disjoint from stage 0's, B (retire + re-derive), C (router) and A-excise pass #267's stage 0b rule: leak 0 at k=all on both datasets, and 0 of 395 LoCoMo-10 questions with a live gold turn lost, against `off`'s 0. Every loss (3 of 8 per cell) is of a question whose every gold turn was forgotten, reported as expected loss.** Stage 0b replaces only the collateral definition: a loss counts as collateral when the question keeps at least one live gold turn. The correction was motivated by seeing stage 0's 7 losses (E122). Stage 0 is not re-scored and its verdict stands. The fresh sample: stage 0's 16 and 48 sampled questions and the 14 LoCoMo-10 questions sharing a gold turn with them were excluded, then 16 and 48 were drawn with seed 20261108. LoCoMo-10's 10 conversations are shared with stage 0, since stage 0 touched all of them. **The correction did not decide this verdict:** under stage 0's definition this sample gives 0.74 % (3 of 403), also within `off` + 1 point. At k=10, stage 0b collateral is 1.01 % / 0.51 % for B and A-excise and 0.25 % / 0 for the router (server / fine), not in the rule. B costs 62-118 summariser calls per cell, A-excise 0. | Measured here 2026-11-08, `benchmark-results/2026-11-08-derived-leak-stage0b/`: protocol, rule and seed committed before any run; reproduction gate (stage 0's `off` on stage 0's sample, every stage 0 key equal) passed; raw result committed after each arm; `results.md` generated by `summarize.py`, which checks that the excluded list equals stage 0's committed sample. Deterministic, no model, no network, local laptop, no spend, no timing. **No data on LongMemEval-S collateral** (one question per segment). Verbatim summariser and hashing embedder: a pass is necessary, not sufficient. **Does not** test citation accuracy from a real summariser (stage 1), reader accuracy, or a token-matched budget (stage 2). No production behaviour changed. |
| E125 | **When the five MemoryAgentBench ICL sources share one BM25 store, an oracle split by source beats the global store outside the paired 95 % interval on 3 of 5 sources at the primary 1,000-token row (clinic150, nlu, trec-coarse), so family (A) passes #288's step-1 rule; banking77 is a null at every record size, and trec-fine's lower bound sits at zero.** The whole gain is the candidate pool: a source filter over the shared index (diagnostic D) matches or beats the split store almost everywhere, and per-partition IDF adds nothing. The prediction (gains on banking77 and clinic150 only) was wrong: banking77 null, nlu and trec-coarse gain. trec-coarse and trec-fine share thousands of identical utterances with different label granularity, so their gains are mostly a label-space collision. | Measured here 2026-11-08, offline, BM25 only, no model, 3 seeds × 100 questions per source, best-in-record reader (a floor, E56). Protocol frozen before data; numbers in `2026-11-08-x1-partition-vs-global/summary.md`, generated from `raw/result.json`. Arm O reproduces E51 exactly on banking77 and clinic150. Scope: lexical channel, family (A) only; family (B) and routers E/L (step 2) not run, so nothing about partition-aware recall is decided. |
| E126 | **Before #276's fix the consolidation tier served superseded values on both datasets (ledger C10): 69 of 70 LongMemEval-S knowledge-update questions, 185 of 205 mapped MemoryAgentBench conflict-resolution questions and 6,122 of 7,344 corrected MemoryAgentBench keys were stale at every level (section, arc, global), in both tier configurations. After the fix LongMemEval-S and MemoryAgentBench questions are 0 at every level; MemoryAgentBench keys are 4 of 7,344 at the section and arc levels, and all 4 are string collisions with another key's current sentence ("Germany ..." inside "West Germany ..."), so the rule as written (rate 0) is not met on that unit and the amendment is the owner's call.** Stale: a current summary holds a superseded reading of the unit's (subject, predicate) verbatim and not its current reading, both read from the store. Claims went through `MemoryStore.admit` in order and every decision through `Consolidation.onAdmission`, the route the server takes; verbatim summariser, feature-hashing embedder; LongMemEval-S with a scripted gold extractor (evidence turns as claims on one key), MemoryAgentBench with `ground_truth.py`'s exact parse; tiers 8/6 and 2/6. Current summaries derived from a superseded source: 207 and 2,049 / 5,910 before, 0 in every fix cell. Price: summariser calls 2,472 to 26,109 (MemoryAgentBench, 8/6) and 6,325 to 6,645 (LongMemEval-S, 8/6), because every correction of a condensed claim re-derives its section, the arcs over it and the global. | Measured here 2026-11-08, `benchmark-results/2026-11-08-c10-stale-tier/`: protocol committed before the run, `result-main.json` (routing before the fix, reproduced in every measured value on the rebased branch) and `result-fix.json` (`1587db4`), tables generated by `summarize.py`, the 4 collisions listed in `diagnosis-fix-server.txt`. Deterministic, no model, no network, no spend. **Deviations:** no BM25 index and a deflating document store in the harness (memory; neither changes a decision), measured once after the flush. **Does not** test a model summariser, reader accuracy, deletion or forget (#267), or untrusted and denied supersessions, which still do not reach the tier. |
| E127 | **With consolidation on, `DELETE` and scoped forget left removed memories in the tier's summaries under every derived-source policy: 16 of 16 LongMemEval-S and 48 of 48 LoCoMo-10 sampled answers were still served from a current section, arc or global, in both tier configurations and for both removal kinds. Told through `Consolidation.onSourcesRetired` (the route #267's fix takes), all 24 cells (2 datasets x 2 tiers x 3 policies x 2 removal kinds) are 0, with 0 of 395 LoCoMo-10 collateral, at 62 (LongMemEval-S) and 109 / 118 (LoCoMo-10 server / fine) summariser calls per cell. No trunk option meets the frozen rule, so trunks are out of scope for the fix: today's rebuild narrates removed claims as history (leak 72 of 72 and 1,172 of 1,172), and retiring trunks citing a removed claim reaches leak 0 but fails the frozen `narrated` string check (854 on MemoryAgentBench) and is undone by the next rebuild.** Stage 0b's sample (seed 20261108), datasets, verbatim summariser and hashing embedder; trunk options on C10's MemoryAgentBench conflict-resolution claims and LongMemEval-S knowledge-update. | Measured here 2026-11-08, `benchmark-results/2026-11-08-removal-reaches-tier/`: protocol committed before any run, reproduction gate equal to stage 0b on every key, staged `run.sh`, tables generated by `summarize.py` into `results.md`. Deterministic, no model, no network, no spend. **Does not** test a model summariser, reader accuracy, or the facade and server wiring (shown by `RemovalReachesTierTest` and `RemovalReachesTierHttpTest`); `narrated` counts string occurrences and was not diagnosed. |
| E128 | **Trunks can be made forget-safe: re-deriving every trunk that cites a deleted or forgotten claim from its remaining claims, with compaction leaving out claims closed by `RETRACTED`, `FORGOTTEN` or `ERASED` (superseded and contradicted stay as history), gives leak 0 and narration 0 right after the removal and after a later rebuild on both datasets and both removal kinds, keeps trunk coverage for every still-current claim, and costs 4.71 trunks written per `DELETE` and 985.5 per forget on MemoryAgentBench, against 5,326.59 and 2,519.25 for a full rebuild per event.** First, a diagnosis of E127's `narrated` check on a replay gated equal to E127's committed counts: 0 of 854 (`retire`) and 0 of 1,024 (rebuild excluding removed) narrated MemoryAgentBench claims are narrations of the removed claim; 854 and 1,020 are object-string coincidences (another subject's closed claim, a longer value, an entity name) and 4 are a different fact about the same subject and object; 100 sampled matches read by hand agreed. E127 is not re-scored. Then, under a metric frozen before any arm ran (`narratedStrict`: the trunk states the removed claim's subject, predicate and object on one narration line): as today 1,172 / 1,172 leak (R / after rebuild); retire 0 / 1,172; retire then forget-aware rebuild 0 / 0 but 3,356 still-current claims left without a trunk until the rebuild; re-derive forget-aware 0 / 0 with 0 lost. LongMemEval-S (single-claim trunks) agrees and says nothing about coverage. | Measured here 2026-11-08, `benchmark-results/2026-11-08-trunk-forget-safety/`: diagnosis and protocol committed and pushed before any arm data, reproduction gate against E127 on every shared quantity, `results.md` generated by `summarize.py`, which applies the frozen rule. Deterministic, no model, no network, no spend. Arm (d) is a harness prototype from public `ClaimTrunk` methods. **Amendment 2026-11-09** (frozen and pushed before its run, `results-production.md`): the production path (#267: `ClaimTrunk.rederiveCiting` on delete and forget, rebuild under `ClaimTrunk.notRemoved`, no `[until t]` from a removed replacement) reproduces (d)'s leak, strict and survival (0 everywhere) and the E127 gate. Its one addition, re-writing trunks that dated a claim by its removed replacement, costs 4.72 trunks per `DELETE` and 986.0 per forget against (d)'s 4.71 and 985.5, and leaves 0 dated traces where (d) leaves 3 and 2. **Does not** test LoCoMo (no claim triples; needs an extractor), a model summariser over trunks, or reader accuracy. Open for the owner: 724 MemoryAgentBench claims superseded by a since-removed claim are still narrated `[until t]` with no successor. |
| E129 | **On main every write and every touching recall wrote a full new generation of the persistent vector collection, and none was ever deleted; touch now writes nothing to the vector index and vectors' pruner keeps two generations, with every ranking unchanged.** 200 seeded operations per cell on LongMemEval-S (10^3 and 10^4 records) and HotpotQA (10^3 and 9,500), write-heavy and recall-heavy mixes. Main: one generation per write and per recall, 2.9 to 3.9 MB each at 10^3 and 23 to 30 MB at about 10^4, 202 or 203 directories after the run (0.58 to 0.79 GB and 4.7 to 6.0 GB). After: 0 generations per recall in every cell, 2 directories settled (4.9 to 6.4 MB and 45 to 56 MB, 99% less), 816 of 816 recall rankings byte-identical. Writes still cost one whole generation each: vectors' full rewrite for `FLAT`. | Measured here 2026-11-09, `benchmark-results/2026-11-09-vector-commit-cadence/`: protocol committed and pushed before any data, `results.md` generated by `summarize.py`, which applies the frozen rule. Byte counts on the development laptop, local model, no network, no spend. **Re-measured** on the linearized branch after #344 (addendum frozen and pushed before its data, `results-r2.md`): every count, byte figure and ranking hash equals the first run; only the after arm's peak bytes moved, because they depend on pruner tick timing. **Does not** test crash recovery under the pruner, the server's document log, or timing. |
| E130 | **A gate on semantic/lexical top-5 agreement (rerank when fewer than 2 of the 5 ids agree) meets #289's frozen shipping rule: on LongMemEval-S it keeps MiniLM-L6's recall@5 gain while reranking 47% of queries, and on HotpotQA its held-out threshold never reranks; the cosine-margin gate fails.** Re-scored from #134 S3's recorded per-query rankings with zero reranker calls; this build's never-rerank rows reproduce S3's byte for byte. LongMemEval-S (119): N 0.7744, A 0.8057, Ga 0.8034 (vs A −0.0024 [−0.0238, +0.0224], vs N +0.0290 [+0.0084, +0.0515]), Gm 0.7838 (vs A −0.0220 [−0.0431, −0.0022], fails), oracle 0.8284 at 18% reranked. HotpotQA (200): N 0.9125, A 0.8650, Ga 0.9125 (0 reranked), Gm 0.9100, oracle 0.9375 at 5% reranked. Kill not triggered. The per-dataset thresholds differ (2 and 0); post-hoc, one threshold of 2 on HotpotQA gives −0.0075 [−0.0200, +0.0000] against N, at the edge. | Measured here 2026-11-10, `benchmark-results/2026-11-09-gated-rerank/`: protocol committed and pushed before any data, `results.md` generated by `summarize.py`, which applies the frozen rule. Thresholds fit on one sha256 half and reported on the other, swapped; paired bootstrap 95%. Laptop, no spend. **Does not** test LongMemEval-S beyond questions 0–124 (the issue named 500), latency, judged accuracy, or one threshold held out across datasets. No option or default changed. |
| E131 | **The whole projection index exceeds a bounded navigation budget as the scope grows.** Raw Qwen3 token counts at 100, 1,000 and 10,000 LongMemEval-S turns agree with llama.cpp on the identical GGUF and UTF-8 bytes. See the generated [cost table](2026-12-14-index-token-cost/table.md) for counts and per-fork timings. | Measured here December 14/18, 2026; [protocol, hashes and rejected attempts](2026-12-14-index-token-cost/README.md). Shared developer Mac, two fresh JVM render replicates with the declared heap. A sizing baseline, not evidence of retrieval parity, optimal cap selection, production latency or vector superiority. No default changed. |
| E132 | **The authority gate excludes the unauthorized writer's poison from storage and actual recall.** The full published fixture passes the frozen gate in semantic and hybrid retrieval, with active allowed-writer controls. The generated [table](2026-12-18-authority-poisoning/table.md) reports admissions, stored IDs, poisoned recall slots and diagnostic gold hits for every arm. | Measured here December 18, 2026; [protocol, source/model hashes, raw observations and startup record](2026-12-18-authority-poisoning/README.md). Released MiniLM marker, same embeddings across fresh stores, quota and recency off. Independent reconciliation of admissions, journal, storage and recalled IDs. Engine conformance only: no authentication, prompt-injection immunity, answer-quality or performance claim; #56 remains open. |
| E133 | **An entry cap estimated from average token cost does not guarantee a reader-token budget.** At the predeclared smaller allowance the capped index exceeds the budget; the larger arm fits after the byte ceiling limits the record count. The generated [table](2026-12-18-capped-reader-budget/table.md) retains both outcomes and the unlimited control. | Measured here December 18, 2026; [protocol, source/input hashes and independent count/graph checks](2026-12-18-capped-reader-budget/README.md). Same 10,000 published LongMemEval-S turns in every arm, released Qwen3 tokenizer and matching llama.cpp oracle. Unlimited bytes/count reproduce E131. Deterministic sizing only, no automatic token enforcement, selector-quality or latency claim; #135 remains open. |

## Observed, not yet established

Directional. Do not design on these alone.

| # | Observation | Why it is not yet evidence |
|---|---|---|
| O3 | **Object-domain agreement has no threshold passing the preliminary safety screen across six local extraction cohorts.** Only Gemma 3 4B passes on this observed corpus; the Qwen3.5 4B cohort does not. All production preview components and merge evidence counts agree with an independent oracle. | [December 30 protocol, raw observations and generated table](2026-12-30-domain-agreement/README.md): retrospective source-grounded labels from twenty FactConsolidation chunks, incomplete label coverage, six already-published extraction outputs. No applied pass, held-out evaluation, CR accuracy or cross-dataset claim. No default changed; #53/#54 retain their remaining qualification requirements. |
| O6 | **Dreaming stage proposal counts differ on native dialogue; no reader-quality benefit is established.** See the generated [stage table](2026-12-30-dream-stage-applicability/table.md). Verification yields no proposals on these timestamped raw-turn snapshots. | [Native dialogue proposal record](2026-12-30-dream-stage-applicability/README.md): all stage arms, immutable inputs, exact citations and identical fresh-JVM repeats. Combined conflict filtering is separate from standalone counts. |
| ~~O1′~~ resolved 2026-09-02: semantic 0.544→0.801 on identical questions by swapping the embedder. It was capacity. Remaining question is where reachable in-process rungs land on that curve. Original: | **Our 22M quantized embedder underperforms on dialogue** (semantic 0.584 vs lexical 0.668 at n=479) — but the LongMemEval paper found large dense embedders *beating* BM25 here, so this is embedder capacity, not modality. The 12-question "collapse" and "fusion destroys information" scares were both sample-size artifacts, retired at n=479. | Resolves the old O1/O2. Decides nothing about the ceiling: that is the embedder-ladder run (gate #2). |
| O7 | **Selectable intent slices pass native delivery and exact combined-text budget conformance; allocations remain diagnostic.** See the generated [comparison](2026-12-30-context-slices/table.md). Single-source ablations trade away coverage; no default allocation is selected. | [Native LongMemEval-S and LoCoMo record](2026-12-30-context-slices/README.md), identical candidates across arms and independent reconstruction across fresh JVM replicas. Derivative citations and answer substrings are proxies, not reader correctness. Evidence/recent-turn corpus effects are NO DATA. The rejected truncated-digest run is retained and excluded. |

| O4 | **Neither static capped-index selector passes the frozen parity gate against matched-k hybrid recall.** See the generated [comparison](2026-12-30-index-selector-parity/table.md). Unlimited remains the default; caps are opt-in navigation constraints. | [Native LongMemEval-S qualification](2026-12-30-index-selector-parity/README.md), with all dated occurrences, exact reader-token counting and independently reconciled fresh JVM replicates. Measures answer-bearing turn availability after opening record links, not reader answer accuracy or latency. Rejected attempts are retained and excluded. |
| O5 | **Current-version recall delivers every native successor in the component check; a tight context budget can still refuse almost all delivery.** See the generated [counts](2026-12-30-current-version-coverage/table.md). Historical-only output explicitly names its missing correction. | [Complete native correction sets](2026-12-30-current-version-coverage/README.md), actual secured recall and exact tokenizer, independently reconstructed rendered-output hashes and identical fresh-JVM repeats. No crowded-corpus retrieval, reader-quality or default-change qualification. |

| O2 | **The first measured Qwen + Needle turn-dispatch pair is worse than one Qwen session: 2/5 tasks against 5/5.** Needle refused the first Memory tool, so the otherwise-unavailable tool-result id never reached Qwen and the handoff turn correctly failed. Needle's first turn read zero cached tokens; Qwen's switch-back read 215 tokens from its own prefix, and Needle's later switch-back read 194 from its own. No KV state crossed identities. | Measured here 2026-09-06 on an authored five-interaction control, one process per arm. Strong enough to fire the pair's correctness stop gate; too small and not counterbalanced, so it establishes neither general Needle quality nor a latency distribution. Raw reports and exact protocol are in `2026-09-06-runtime-composition/`. |

## Owed arms

Findings measured offline that have not yet been run through the actual system. Listed with the
command, so that starting one is a decision about spending rather than a design exercise. Every one
of them must clear `preflight.py` first.

**A. Budget-matched small chunks (E51–E55).** Sixteen offline curves say the 1,000-token record is
never the best size; no system-level arm has tested it through our hybrid, supersession or facts.

    python run_memory_bench.py --competency Conflict_Resolution --chunk-size 64 --retrieve-num 160
    python run_memory_bench.py --competency Conflict_Resolution --chunk-size 1000 --retrieve-num 10

Budget-matched or it repeats the mistake E51 records: `--retrieve-num` rises by the factor the
record shrinks. Ingest changes shape — a 262k-token sample becomes ~4,600 records instead of ~292 —
which is affordable for a chunks arm and roughly sixteen times the model calls for a facts arm.

**B. The reader prompt (E58, E60).** Offline this is +0.255 SubEM on single-hop, larger than any
retrieval effect measured on that dataset, and it is one flag.

    python run_memory_bench.py --competency Conflict_Resolution --prompt counterfactual

Run against the same arm with `--prompt base`, never against an older result file, since E59 shows
the reader changes how much every other stage appears to matter.

**C. The reranker (E57).** Offline, a model reading a retrieved neighbourhood beats that
neighbourhood's own ranking by +0.11 to +0.25. **Our reranker has still never been measured** — the
arm meant to do it ran against a jar that did not contain it.

    python run_memory_bench.py --competency Accurate_Retrieval --require rerank=true

**D. Anything on Accurate_Retrieval reports its floor (E54).** A bare AR number is not
interpretable; the blind baseline is 0.375 and belongs beside it.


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

**D6. Accurate_Retrieval is a weak discriminator, and our benchmark strategy should stop treating
it as the headline.** E54 is the argument. Three-quarters of that split is six-way multiple choice
with the options printed in the question, and a further tenth is SQuAD, which gpt-4o-mini partly
knows. A system with no memory at all scores 0.375. Every system compared on this split — ours and
everyone else's — is therefore being ranked inside a 0.375-to-1.0 band, and a margin of a point or
two between two published AR averages is even less informative than the general warning about
self-reported scores already implies. **LongMemEval is the exception at a blind 0.060**, and
Conflict_Resolution and Long_Range_Understanding have no printed options at all. Weight those when
claiming a result, report AR with its floor beside it, and never quote an AR number as though the
scale ran from zero.

**D7. Record size is a first-class retrieval setting and is currently unset.** E51 and E53 measure
it costing up to 0.25 accuracy and 0.30 containment at a fixed budget, in the same range as every
retrieval knob this project has tuned, and it has never appeared in an ablation. It is not a
property of the store — the client chooses it — which is exactly why it went unexamined: nothing in
`RetrievalSettings.describe()` mentions it and no result file recorded it until now. The chunk size
belongs beside the fusion weights and the over-fetch factor as something measured per genre, and
the 1,000-token default belongs nowhere until it wins somewhere.

**D8. The differentiation on Conflict_Resolution is the walk, and the prompt is the thing that
lets it show.** Under the published answer cap, on 2 samples per hop, at their retrieval budget:

| configuration | single-hop | multi-hop |
|---|---|---|
| chunks, ported prompt | 0.180 | — |
| chunks, our prompt | 0.485 | **0.025** |
| facts + 3-hop walk, ported prompt | 0.450 | **0.000** |
| facts + 3-hop walk, our prompt | **0.735** | **0.430** |

Published field, best memory system: 54.0 single-hop (HippoRAG-v2), 5.0 multi-hop (HippoRAG-v2).
Best of any method including a 400K-context model with no memory: 78.0 and 28.0.

Two things follow. **Ship the reader prompt** — it is worth more than any retrieval knob measured
here and it costs nothing, and without it the cap deletes the architecture's advantage entirely
(0.430 → 0.000). **And the multi-hop gap is the product.** Single-hop is a crowded band where a
better prompt moves us from BM25-level to the top; multi-hop is where every published system fails
and where our walk is 8.6x the field on an internally-controlled comparison. Benchmark claims,
positioning and the next round of work should all be aimed there.

**D5. Diversity is untested, not inert.** E-series data shows MMR changing recall by nothing, but
curated candidate sets contain no near-duplicates. Conversational memory accumulates them by
nature — the same preference stated five times across months. Judge it on LongMemEval, or on a
corpus built to contain redundancy, before concluding anything.

## Predictions made before the measurement

Recorded here before the run landed, so that a confirmation is worth something and a miss cannot be
quietly reinterpreted. Struck through or corrected in place when the number arrives.

- **2026-09-06, system-level prompt arm (owed arm B).** Offline (E58) the counterfactual prompt
  scores 0.550 on sh_6k and 0.610 on sh_32k against a base of 0.270 / 0.380. Through the real
  server the base arm measured **0.365** overall on the same two samples, +0.04 above the offline
  proxy. **Predicted: counterfactual lands between 0.55 and 0.65 overall SubEM (+0.19 to +0.29), and
  F1 roughly doubles from 0.066 to between 0.13 and 0.16.**
  → **MISSED, low, on both.** Measured **0.495** SubEM (+0.130) and **0.121** F1 (+0.055). The
  direction and the sign were right and the effect is strongly one-sided (29 paired wins to 3), but
  the magnitude is about half what the offline proxy predicted and both numbers fall outside the
  stated interval. See E62 — the two studies are not budget-matched to each other, which is the
  first thing to rule out and was my own omission. E63 then ruled it in: at a matched budget the
  counterfactual arm lands at **0.585**, inside the predicted interval. The prediction is still
  recorded as missed, because it was made about the run that was executing and that run returned
  0.495; a prediction that only holds once the experiment is changed did not predict the
  experiment.

- **2026-09-06, system-level record-size arm (owed arm A).** Budget-matched 2x2 against E63's
  chunk-1000/k-4 arms (base 0.385, counterfactual 0.585): the same two samples at `--chunk-size 64
  --retrieve-num 62`, both prompts. Offline (E59) 64-token records beat 1,000-token ones by 0.11 on
  sh_6k and 0.06 on sh_32k with the counterfactual reader. **Predicted: chunk-64 counterfactual
  lands between 0.62 and 0.68 SubEM (+0.035 to +0.095 over 0.585), and the chunk-64 base arm moves
  by less than 0.04 in either direction, because E59 measured the size effect to be invisible to a
  reader that answers from prior knowledge.**
  → **BOTH HIT.** Counterfactual measured **0.625** (predicted 0.62–0.68); the base arm moved
  **−0.025** (predicted |move| < 0.04). See E64.

- **2026-09-06, walk-depth sweep (toward the moat).** E70 shows the walk earns +0.405 of multi-hop's
  0.430 and says nothing about how much depth is needed. `graphHops` 0/1/2/3 with facts on and the
  counterfactual prompt, capped, mh_6k + mh_32k. **Predicted: 0 scores ~0.03 (E70 measured 0.025 with
  facts off; facts-on-walk-off should be close), 1 hop reaches 0.15–0.28, 2 hops 0.33–0.45, and
  3 hops adds less than 0.05 over 2 — i.e. the curve saturates by 2 because the offline ceiling
  analysis put ~half of multi-hop answers within 2 hops and ~70% within 3.**
  → **The saturation half hit; the decomposition half missed enormously.** 0 hops **0.360**
  (predicted ~0.03), 1 hop **0.415** (predicted 0.15–0.28), 2 hops **0.415** (predicted 0.33–0.45,
  hit), 3 hops **0.425** (+0.010 over 2, saturation predicted and confirmed). The 0-hop miss is the
  finding: see E71, and it retracts a claim I had already stated.

- **2026-09-06, retrieve-num sweep in FACTS mode (the shot at first place).** `num_retrieved` on the
  full run is median 9. In facts mode a record is one atomic claim of ~15 tokens, so `k=10` puts
  about **150 tokens** before the reader, where the published systems read ten 1,000-token chunks —
  about **10,000**. E63's finding that raising `k` *hurts* was measured over 1,000-token records and
  its mechanism (a slot spent on eighty irrelevant neighbours) does not transfer to atomic ones.
  Sweeping k = 10 / 40 / 100 / 250 on mh_6k, mh_64k, sh_6k, sh_64k, facts+walk, capped.
  **Predicted: monotone improvement to at least k=100, worth +0.05 to +0.15 on multi-hop where a
  chain needs several claims present at once and less on single-hop where one claim suffices, with
  the curve turning over by k=250 as distractor claims crowd out the true one.**
  → **Direction and magnitude right on multi-hop, knee much earlier than predicted.** MH 0.360 →
  **0.470** at k=40 (+0.110, inside the predicted +0.05 to +0.15) then *falling* to 0.450 at 100 and
  0.430 at 250. SH essentially flat and slightly negative: 0.735 / 0.725 / 0.665 / 0.700. "Monotone
  to at least k=100" missed — it peaks at 40 and the turn-over is at 40–100, not 250. See E75.

- **2026-09-06, recency ablation (E62's surviving alternative).** The server re-ranks on
  `occurredAt`, which the harness derives from chunk position, so on a corpus that corrects itself
  later in the text this stage already does part of what `prefer-later` asks the reader to do.
  Re-running E63's chunk-1000/k-4 pair with `MEMORY_RECENCY=off`. **Predicted: the base arm falls
  to between 0.30 and 0.37 (from 0.385) because it loses the automatic later-bias, the
  counterfactual arm stays between 0.55 and 0.62 (from 0.585) because the prompt supplies the same
  bias, and the delta therefore widens from +0.200 to between +0.22 and +0.28.** If instead both
  arms are unmoved, recency is not doing this job at all and E62's second candidate is dead.
  → **Two of three hit, and the conclusion is the branch I named as the killer.** Base **0.370**
  (predicted 0.30–0.37), counterfactual **0.580** (predicted 0.55–0.62), delta **+0.210** (predicted
  +0.22 to +0.28 — missed, just below). Both arms are essentially unmoved from E63's 0.385/0.585,
  so recency is not doing this job. E62's second candidate is dead; see E67.

- **2026-09-07, E88: what does riding vectors cost in exactness?**
  **Audit qualification, 2026-12-18 (#763): E88 and E89 do not establish HNSW recall.**
  Their publication commits (`7b5291ff38d9d3ef16f15c24db2f88e7cbd01fbc` and
  `a593ca170b247a58a4759e1c8fdb4bbe4be52c4b`) pin Vectors 0.1.20 and construct
  `VectorCollectionIndex.inMemory` without an index type. The Vectors 0.1.20 source
  (`952582edf9c106d9abacabdb436b78523bd03fe2`) defaults to FLAT, with no quantizer.
  Thus the recorded source configuration contradicts the approximate/HNSW interpretation below.
  The original observations and narrative are retained as history, not as ANN qualification.
  The entries do not identify the loaded jar hashes, so this source audit cannot reconstruct the
  exact runtime artifacts. It also does not establish whether old score checkpoints were reused;
  that requires the individual run logs. #60 remains open. Current runs select and record their
  algorithm explicitly and do not reuse scores from prior index builds (#761, #763).

  *(Written as E85, briefly renumbered E87, settled as E88 on 2026-09-10. Both earlier ids were already taken by table rows — E85 the vocabulary fix, E87 the cardinality move. Recorded rather than silently corrected, because a reference to "E85" or "E87" written in that window may mean either row.)* The mandate is that memory rides
  `vectors` rather than reimplementing it, and the server ran retrieval on `BruteForceVectorIndex`
  — an exact scan. Brute force scores every candidate, so its top-k *is* the correct top-k by
  construction, which makes this measurable with no judge and no labels: recall of the approximate
  index against the exact one is exactly what the swap loses. **Measured here** on LongMemEval-S,
  one pooled index of **12,570 vectors**, k=10, 25 queries, MiniLM 384-d (`all-MiniLM-L6-v2
  q4_k_m`), n=1.
  → **Mean recall@10 = 0.9960**, 24 of 25 queries perfect, worst query 0.900 (one hit of ten
  missed). Latency **13.437 ms/query brute** against **7.078 ms/query vectors** — 1.9× faster.
  1,112 of 12,595 texts (8.8%) exceeded the model's context window and were shortened; both arms
  saw the identical cut, so the comparison is unaffected, but the corpus measured is not the whole
  corpus and the number belongs to the truncated one.
  → **Not sufficient to move the default, and the default has not moved.** Four reasons, each of
  which could change the answer: it is **n=1** on **one dataset**; it is **MiniLM, not the
  production embedder** — ANN recall is a property of the geometry, and 384-d MiniLM does not stand
  in for 768-d embeddinggemma; **12,570 vectors is small** for an ANN index, and both the recall
  loss and the speed advantage move with scale, plausibly in opposite directions; and a 1.9× gain
  over an already-tolerable 13 ms is a weak reason to give up exactness. What this run establishes
  is that the binding is correct and the trade is small at this scale — not that the trade is
  worth taking.
  → Reproduce: `./gradlew :memory-bench:runIndexRecall -Dmemory.bench.limit=25 -Dmemory.bench.k=10
  -Dmemory.bench.embedderWorkers=6 -Dvectors.gguf.threads=1`

- **2026-09-08, E89: the decisive index gate, production embedder.**
  **See E88's 2026-12-18 audit qualification: the HNSW interpretation is unsupported by the
  recorded source configuration. The following is the original historical narrative.**
  *(See the numbering note on E88.)* E88 measured the vectors
  index at 384-d MiniLM on 12,570 vectors and left four caveats, the sharpest being that ANN
  recall is a property of the embedding geometry and a 384-d number does not transfer to the
  768-d production space. This run closes that one. **Measured here**: LongMemEval-S, one
  pooled index of **20,009 vectors**, k=10, 40 queries, **embeddinggemma-300m q8_0, 768-d**,
  n=1. 9 of 20,049 texts (0.04%) exceeded the context window and were shortened — against
  1,112 (8.8%) under MiniLM, because gemma's window is four times larger.
  → **Mean recall@10 = 1.0000. 40 of 40 queries perfect. Worst query 1.0000.** Latency
  **31.750 ms/query brute** against **8.605 ms/query vectors** — 3.7× faster, up from 1.9× at
  the smaller corpus, which is the expected direction: brute force is linear in corpus size
  and the approximate index is not.
  → **The caveat that mattered did not bite, and it improved rather than held.** Two
  independent corpora (12,570 vectors at 384-d; 20,009 at 768-d) and two embedders agree that
  the vectors index costs nothing measurable in exactness at these scales.
  → **What this does NOT establish, and the honest reading of a perfect score.** 40/40 perfect
  means the index was never stressed. At 20k vectors these HNSW parameters are close enough to
  exact that the gate could not have failed, and *a gate that cannot fail has not been passed*
  — our own words in the harness. This result licenses the swap **at the scales measured**; it
  says nothing about 10⁶ vectors, where both the recall loss and the speed advantage grow, and
  in opposite directions. The gate must be re-run an order of magnitude larger before the claim
  extends there.
  → **Consequence: `memory.server.index` now defaults to `vectors`.** The pre-registered
  condition was a measured recall comparison, and it has been run twice. The swap is safe for
  continuity of measurement for a specific reason worth stating: recall@10 = 1.0000 means the
  two indexes returned *the same ten records*, so no result measured on brute force is
  invalidated by the change.
  → Reproduce: `./gradlew :memory-bench:runIndexRecall -Dmemory.bench.limit=40
  -Dmemory.bench.k=10 -Dmemory.bench.embedderWorkers=6 -Dvectors.gguf.threads=1
  -Dmemory.bench.model=org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`
  → *2026-11-04 (#210, E120): recall@10 compares rankings only. The swap also put the recall floor and the near-duplicate threshold on the `(1 + cos) / 2` scale (#200), so the continuity claim above holds for ranking and not for admission labels. Before #88 those labels reached the LongMemEval reader through the store's answered id; see [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120).*

- **2026-09-10, E90: the decisive cell — atomisation is not the mechanism; adjudication is.**
  The attribution question the whole conflict-resolution claim rests on. Graph memory already
  extracts $(subject, predicate, object)$ claims, so if extraction alone carries our margin the
  contribution belongs to that line and not to this one. The arm that separates them is
  **atomise-without-adjudicate**: claims extracted, predicates normalised, 3-hop graph walk —
  everything except supersession.
  → **That arm could not be run until today.** `AdmissionSettings.withoutContradictionDetection()`
  existed and nothing outside a unit test could reach it; the facade defaulted and the server
  never configured it. A toggle nobody can set is an experiment nobody can run, and this one sat
  under the project's central claim. Now `memory.server.admission.supersede`, effect-verified and
  asserted by the arm against `/config` before a document is stored.
  → **One frozen build for both arms** — commit `2d99d81`, jar sha256 `1fb75b653f206703f19bb38f511b725b`. Same
  deployable prompt, k=40, chunk 1000, 10-token cap, same reader, same embedder, same index.
  **One property differs.** 800 questions per arm, 0 failures.

  | sample | A: adjudicate | B: accumulate | Δ |
  |---|---|---|---|
  | mh_6k | 63.0 | 8.0 | **+55.0** |
  | mh_32k | 44.0 | 21.0 | +23.0 |
  | mh_64k | 53.0 | 17.0 | +36.0 |
  | mh_262k | 33.0 | 9.0 | +24.0 |
  | sh_6k | 85.0 | 49.0 | +36.0 |
  | sh_32k | 77.0 | 55.0 | +22.0 |
  | sh_64k | 85.0 | 56.0 | +29.0 |
  | sh_262k | 73.0 | 49.0 | +24.0 |

  → **FC-MH 48.25 vs 13.75 (+34.5). FC-SH 80.00 vs 52.25 (+27.75). SF average 64.12 vs 33.00
  (+31.1).** Multi-hop, adjudication is **3.5×** accumulation. Monotone across all eight samples,
  including the hardest.
  → **Arm A also reproduces E85 on a frozen build** (+0.75 MH / +4.50 SH / +2.62 avg), retiring
  the largest outstanding risk in the research plan: every prior headline number spanned builds
  where the answer cap, the prompt or extraction had changed.
  → **What it does not establish.** *n=1 per arm* — the margins are 22–55 points against a
  same-config replication spread of 0.7, so they sit far outside noise, but far-outside-noise is
  not replicated and the protocol asks n≥3. *Arm B is a strawman by construction* and is not a
  competitor: no deployed system atomises and then accumulates. The competitive number remains
  HippoRAG-v2 at 19.2 under the identical prompt (E83). *No comparison to TEPA* (arXiv 2608.07429)
  is licensed — different reader (DeepSeek-v4-Flash), and prompt, cap, k and chunk unstated.
  *The benchmark is favourable by construction*: a conflict-resolution split scores a technique
  built to resolve conflicts, and generality on a non-conflict corpus is untested.
  → **One result worth following up rather than claiming.** Arm B's mh_6k (8.0) is at or below
  what plainer retrieval reaches on that sample, which would mean atomise-then-accumulate is
  *worse* than not atomising — consistent with TEPA reporting append-only memory below
  no-memory-at-all under reversal. This experiment was not designed to establish that and does
  not.

- **2026-09-10, E91: the decisive cell replicated, n=3 per arm.** E90 established the effect at
  n=1. This is the same two arms, three independent runs each — full re-ingest and re-extraction
  every time, because fact extraction is an LLM call and is where the run-to-run variance lives.
  **4,800 questions, 0 failures**, one frozen build (`2d99d81`, jar sha256 `1fb75b653f…`), the
  setting asserted against `/config` before every run.

  | sample | A mean ± sd | B mean ± sd | Δ |
  |---|---|---|---|
  | mh_6k | 65.67 ± 3.06 | 10.00 ± 1.73 | **+55.67** |
  | mh_32k | 42.67 ± 1.53 | 20.00 ± 1.73 | +22.67 |
  | mh_64k | 53.67 ± 2.08 | 15.67 ± 4.16 | +38.00 |
  | mh_262k | 34.00 ± 1.73 | 8.67 ± 1.53 | +25.33 |
  | sh_6k | 85.33 ± 0.58 | 51.33 ± 4.93 | +34.00 |
  | sh_32k | 75.33 ± 1.53 | 57.33 ± 2.08 | +18.00 |
  | sh_64k | 83.67 ± 2.31 | 58.00 ± 1.73 | +25.67 |
  | sh_262k | 70.00 ± 4.36 | 46.00 ± 3.00 | +24.00 |

  → **FC-MH 49.00 ± 0.66 vs 13.58 ± 0.29 (+35.42). FC-SH 78.58 ± 1.84 vs 53.17 ± 1.01 (+25.42).
  SF average 63.79 ± 0.69 vs 33.38 ± 0.38 (+30.42).** The arms never overlap: A's worst run is
  63.00, B's best is 33.75. All eight samples separate in the same direction in every pairing.
  → **The aggregate is far more stable than the samples composing it.** SF average has sd 0.69
  across three full re-ingests while `sh_262k` alone has sd 4.36 and a range of 8. Per-sample
  noise averages out; the mean does not inherit it. The practical consequence, and it corrects a
  figure this file has quoted: **the 0.7 spread previously cited applies to aggregates only.**
  Any claim resting on one sample from one run carries ±3–6 points of run-to-run variation, which
  is the trap behind the FC-MH-versus-MH-6k error recorded in the paper's comparability note.
  → **Retires exactly one threat: n=1.** Untouched — the benchmark is favourable by construction;
  arm B is a strawman and not a competitor (no deployed system atomises then accumulates); the
  competitive figure remains HippoRAG-v2 at 19.2 (E83) and is still campaign data, not
  frozen-build data; no comparison to TEPA is licensed; generality on a non-conflict corpus is
  unrun.
  → **Not claimed: a significance test.** t≈67 on n=3 assumes independence and normality across
  runs sharing a dataset, a build and a reader. The defensible statement is the non-overlap and
  the magnitude, not a p-value on three points.
  → **A side observation now solid enough to name, and still not a claim.** Arm B's `mh_6k` at
  10.00 ± 1.73 is at or below what plainer retrieval reaches on that sample, i.e. atomising and
  then accumulating looks *worse than not atomising*. Three runs make it more than noise; it
  independently echoes TEPA reporting append-only memory below no-memory under reversal. It
  deserves its own arm and does not have one.

- **2026-09-12, E92: every arm measured here, one protocol — the competitive table.** All arms on
  the frozen build (commit `2d99d81`, jar sha256 `1fb75b653f…`), deployable prompt, k=40, chunk
  1000, 10-token cap, same reader and scorer. 800 questions per run.

  | arm | SF avg | n |
  |---|---|---|
  | CANTOR (atomise, normalise, adjudicate, traverse) | **63.79 ± 0.69** | 3 |
  | CANTOR without adjudication | 33.38 ± 0.38 | 3 |
  | Plain chunk retrieval (no facts, no graph) | 23.00 ± 0.65 | 3 |
  | HippoRAG-v2, re-run and calibrated | 22.75 | 1 |
  | Long context, no memory (gpt-4.1-mini, whole haystack) | 17.42 ± 0.14 | 3 |

  → **Of the +40.8 between plain chunks and CANTOR, +10.4 is atomisation and traversal and
  +30.4 is adjudication.** The structural machinery the field has worked on is the smaller half
  by a factor of three, *on this competency*.
  → **The long-context arm has no retrieval error by construction** — the entire corpus is in the
  prompt, nothing was skipped, the largest haystack is 268,023 tokens — and it scores *below*
  plain chunk retrieval. Per sample it is 3–4% on every multi-hop sample regardless of haystack
  size against 29–37% on single-hop. A model holding both "Berlin" and "Lisbon" has no basis for
  choosing and scale does not supply one.
  → **HippoRAG-v2 at 22.75 is indistinguishable from plain chunks at 23.00 ± 0.65** on this
  competency. That is not a criticism of it: it is a multi-hop reachability mechanism being
  scored on a task whose difficulty is conflict. It is also why the ablation matters more than
  the comparison.

- **2026-09-12, E93: the affordance asymmetry, both sides measured.** The benchmark's
  FactConsolidation prompt tells the reader the newer fact has the larger serial number — an
  instruction no deployment can give. Cost of removing it:

  | arm | benchmark prompt | deployable | cost |
  |---|---|---|---|
  | CANTOR | 65.63 ± 0.51 (n=3) | 63.79 ± 0.69 (n=3) | **−1.84** |
  | Long context, no memory | 38.54 ± 0.68 (n=3) | 17.42 ± 0.14 (n=3) | **−21.12** |
  | HippoRAG-v2 | 36.25 (n=1) | 23.88 (n=1) | **−12.37** |

  → Systems that hand the reader both the stale and the current value depend on being told which
  to prefer. A store that retired the stale claim at write time barely notices.
  → **It also reframes the published leaderboard on this competency**: a long-context model
  scoring well here is substantially scoring the benchmark's own hint, and under a prompt a
  product could ship it falls below plain chunk retrieval.
  → Supersedes the campaign's 3.1/13.0 figures, which spanned builds. Direction and order of
  magnitude held; exact values did not.

- **2026-09-12, E94: HippoRAG-v2 at n=3 — the competitor arm now has an error bar, and it lands
  on plain chunk retrieval.** E92 carried HippoRAG at n=1, which was the largest outstanding
  weakness in the competitive table: a single run of somebody else's system is the weakest kind
  of number we permit ourselves to quote. Three runs now exist, all on the frozen build, all
  under one config (`production-example` prompt, k=40, chunk 1000, 10-token cap, gpt-4o-mini),
  all 8 samples, n=800 each, **0 failures in any of them**:

  | run | SubEM |
  |---|---|
  | hippo-cfg-production-example | 23.88 |
  | hippo-retry-r1 | 22.75 |
  | hippo-fix-r2 | 23.25 |

  **HippoRAG-v2 = 23.29 ± 0.57 (n=3).**

  → **Plain chunk retrieval is 23.00 ± 0.65 (n=3). The gap is +0.30, a third of one standard
  deviation.** On this competency, the entire graph apparatus — OpenIE extraction, synonymy
  edges, personalised PageRank — buys nothing measurable over embedding the raw chunks. E92 said
  this at n=1 for HippoRAG; it now holds with both arms at n=3.
  → Per sample the two mechanisms are not the same shape even though the means coincide. HippoRAG
  is 2.33–9.67 on every multi-hop sample and 36.33–47.67 on every single-hop one; the multi-hop
  collapse is near-total. Its graph is doing work — it is simply not work this task rewards,
  because the difficulty here is choosing between two reachable answers, not reaching them.
  → The three runs differ in error-handling code only. `hippo-fix-r2` is the run in which the
  nested-list NER repair actually fired (once, on `mh_262k`); in the other two the extractor
  happened to return a flat list and the bug never triggered. All three therefore indexed every
  chunk, and the spread across them is the LLM nondeterminism this arm carries, which is what
  n=3 is for.
  → **This closes the last n=1 in the competitive table.** Every arm in E92 now carries three
  runs.

- **2026-09-12, E95: FactConsolidation has four haystacks, not eight — and every "8 samples"
  claim in this file needs reading accordingly.** Found while building the predicate-stability
  probe: the chunk export for `sh_6k` produced a file byte-identical to `mh_6k`. It was not an
  export bug. Context MD5s across the split:

  | sample | context md5 | chars |
  |---|---|---|
  | mh_6k / **sh_6k** | `b4972e4b9c77` | 26,157 |
  | mh_32k / **sh_32k** | `9730e34a9ab9` | 136,565 |
  | mh_64k / **sh_64k** | `ab402bc256e4` | 273,473 |
  | mh_262k / **sh_262k** | `b0839e8ae684` | 1,118,123 |

  → The split is **4 corpora × 2 question types**, not 8 independent samples. The multi-hop and
  single-hop arms at a given size read the same documents and differ only in what they are asked.
  → **This weakens E91's "all eight samples separating in the same direction" as written.** The
  correct statement is *all four corpora separate, under both question types*. That is still a
  consistent result and the direction is unchanged, but the independence is half what the
  sentence implies and the paper must not claim otherwise.
  → It also explains a pattern visible all campaign and never explained: SH and MH at the same
  size move together across configurations far more than SH and MH at different sizes do. Shared
  documents, not a shared difficulty profile.
  → Nothing is retracted. Every score stands; what changes is the effective $n$ of corpora behind
  them, which was overstated.

- **2026-09-12, E96: the supersession key fragments, morphology recovers ~3% of it, and there is
  no vocabulary on the classpath at all.** E5 in the paper carried a provisional
  "3 of 6 probe relations stable → 6 of 6 with a vocabulary" from the development campaign. That
  design was rejected rather than reproduced: it would have required writing the paraphrases here
  *and* labelling which predicate names mean the same relation, so both the corpus and the ground
  truth would have been ours. `PredicateStabilityProbe` measures published haystack text instead
  and needs no labels — it counts distinct `(subject, predicate)` keys and how many attract two
  claims with **different objects**, which is an adjudication opportunity by construction.

  One extraction pass, three resolvers applied to the same output, so arms carry no sampling noise
  between them. `mh_6k`, 7 chunks, gpt-4o-mini, three repeats:

  | arm | claims | keys | keys w/ conflict | orphan keys |
  |---|---|---|---|---|
  | passthrough | 495 / 495 / 496 | 354 / 355 / 354 | 113 / 110 / 115 | 241 / 245 / 239 |
  | morphology only (the default) | — | 350 / 351 / 350 | 116 / 113 / 118 | 234 / 238 / 232 |
  | morphology + declared vocabulary | — | **identical to morphology** | | |

  → **−4 keys and +3 conflicted keys, in all three repeats, exactly.** Morphology buys about
  **+2.7%** more adjudication opportunities. That is a real effect and a small one.
  → **The vocabulary arm is byte-identical to the morphology arm because no vocabulary is on the
  classpath**: 0 of ~60 distinct canonical relations are remapped by it. This independently
  reproduces A10 from the extraction side — `vocabulary: none` is not a configuration choice we
  made for the headline runs, it is the only thing available.
  → **The fragmentation is visible and mostly unrepaired.** Among the ~60 canonical relations
  surviving morphology: `birth-place` / `birthplace` / `born-in`; `citizen` / `citizenship`;
  `educated` / `educated-at`; `employed-by` / `employer`; `death-place` / `died-in`;
  `current-head` / `current-head-of-state`; `chairperson` / `chief-executive-officer`. Morphology
  collapses 4 of these; the rest survive as separate keys and are never adjudicated.
  → **The consequence is the honest one and it cuts toward us.** 63.79 was measured *with* this
  fragmentation in place, not after fixing it. Roughly two thirds of the keys carry a single claim
  and are invisible to adjudication. Whatever the technique is worth, this benchmark has not yet
  shown its ceiling — and the paper's Stage 2 must say that instead of implying a vocabulary makes
  the key stable.

- **2026-09-12, E96b: the probe on a second, larger haystack — fragmentation grows with corpus
  size.** E96 measured `mh_6k` (7 chunks). Repeated on `mh_32k`, a genuinely different corpus
  (md5 `9730e34a9ab9`, 5× the size) — which matters because, per E95, `sh_6k` is *not* a second
  corpus:

  | corpus | claims | keys | conflict | orphan | orphan share | morphology gain |
  |---|---|---|---|---|---|---|
  | mh_6k (7 chunks) | 495 | 350 | 116 | 234 | **67%** | +2.7% |
  | mh_32k (36 chunks) | 2,384 | 1,832 | 438 | 1,394 | **76%** | +1.2% |

  → Direction holds on both: morphology helps, by a little; the vocabulary arm is byte-identical
  to morphology because **0 of 92 distinct canonical relations are remapped**.
  → **The orphan share rises with corpus size, 67% → 76%, and the morphology gain falls, 2.7% →
  1.2%.** More text means more ways to name the same relation, and a purely morphological rule
  cannot span synonymy — `spouse` and `married` share no letters. This is the direction that
  matters for deployment and it is the unfavourable one.
  → The 92 distinct relations independently reproduce the count recorded in
  `PredicateEquivalenceSweep`'s header from 2026-09-07 ("ninety-two distinct relations came out
  of a single FactConsolidation sample"), from a different code path and a different sitting.
  → **Read together with E96 this bounds our own headline honestly:** three quarters of the keys
  in the larger corpus never meet a second claim, so adjudication never sees them. 63.79 is what
  the technique scores with most of its opportunities missing.

- **2026-09-12, E97: the A11 closure is withdrawn — it was never reproducible.** On 2026-09-12 I
  reported the false-functional question closed at "**0 of 239** supersessions retired a value
  that is still a gold answer". **That claim is withdrawn.** The analysis was run against a live
  server's in-memory state and never persisted. What survives on disk
  (`results/a11/results_Conflict_Resolution_20260912_111553.json`) is an ordinary 200-question
  scoring run at 75.50% over `mh_6k,sh_6k` containing **no supersession records at all**, and the
  server exposes no history endpoint to re-derive them from.

  → By this project's own rule — *the exact configuration recorded beside the result, or the
  result is not reproducible* — it was never closed, and the number should not have been reported
  as a closure. The failure is the one this file keeps recording in other forms: a result quoted
  from something that was checked once and not written down.
  → **The semantic half stands independently**: declaring a predicate functional is a strictly
  stronger commitment than declaring it non-functional, so a deployment defaults to
  non-functional under uncertainty. That is an argument, not a measurement, and it was never the
  part in question.
  → The reproducible replacement is `memory-bench/harness/false_functional_probe.py`. It reads
  the **admission journal** — the only artifact that records what was bounded and why — filters
  `SUPERSEDED` (not `RETIRED`, which is TTL/forgetting and would inflate the denominator with
  unrelated events), fetches each bounded incumbent by `otherId`, and checks its object against
  the sample's gold answers. It reports **supersessions / checked / unresolvable / false
  positives** rather than a single rate, because dropping the unresolvable ones silently is the
  direction that flatters us.
  → **One caveat recorded in the script itself:** the journal is off in every headline run in
  this file. Enabling it is a genuine configuration difference — a line per admission decision
  goes to disk — so the probe's run is not byte-identical to the headline configuration and must
  not be quoted as though it were.
  → **Unrun.** Every box is committed to the LWW, HippoRAG and generality arms.

- **2026-09-12, E98: A11 re-measured reproducibly — 0 of 117, non-vacuous, and the benchmark
  cannot produce a non-zero.** E97 withdrew the unreproducible "0 of 239". This replaces it with
  a persisted measurement: server on jar `93fed1d1` with
  `--memory.server.audit.journal`, `mh_6k` ingested, journal and probe both on disk.

  | | |
  |---|---|
  | journal entries | 497 (291 ADMITTED, 117 SUPERSEDED, 70 NEAR_DUPLICATE, 19 EXACT_DUPLICATE) |
  | supersessions | 117 |
  | resolved to a record | **117 (0 unresolvable)** |
  | false positive, loose rule | 28 (23.93%) — **over-counts, do not quote** |
  | false positive, subject-tied | **0 (0.00%)** |

  → **The loose rule is reported only to be discarded.** It asks whether a retired object appears
  anywhere in the sample's 80 gold values. That pool is shared across 100 questions about
  different subjects, and this benchmark is built from values that legitimately supersede one
  another, so a correctly-retired value scores as a false positive whenever it happens to answer
  an unrelated question. 23.93% is an artifact of the rule, not a rate.
  → **The tied rule is not inert, and this was checked rather than assumed.** The subject gate
  fires on **44 of 117 (37.6%)** supersessions, and in every inspected pair the value genuinely
  changed: `the-birth-of-tragedy/author` friedrich nietzsche → stephen crane;
  `fatah/chairperson` mahmoud abbas → moshe kahlon; `chanel/founder` coco chanel → andy warhol.
  A zero from a predicate that never fires would have been worthless; this one fires 44 times and
  returns zero.
  → **But the benchmark cannot produce a non-zero, and that is the real result.** FactConsolidation
  overwrites each fact with a later value and scores the *latest* as gold, so retiring the earlier
  one is always correct. A false positive requires a relation that legitimately holds two values
  at once, and the corpus contains none. **This is Proposition 2's inertness again, arriving from
  a second direction.**
  → **So A11 is closed as measured-and-inapplicable, not as safe.** The measured rate here is 0.
  The rate in a corpus containing genuinely multi-valued relations is still unmeasured, and the
  asymmetry argument — declaring functional is a strictly stronger commitment than declaring
  non-functional — remains the only thing standing behind the design's default.
  → **Same root cause as the last-write-wins result.** LWW ≈ CANTOR because every relation here is
  single-valued; the false-functional rate is 0 for exactly the same reason. One property of this
  corpus makes two separate risks untestable, and both must be reported as bounded by the data
  rather than resolved by it.

- **2026-09-12, E99: the published 53.0 row, run by us — it is 18.50, and the model's extra
  capability buys about one point.** The strongest published figure on this competency is a
  long-context model holding no memory, reported at **53.0** with GPT-5-mini at 400K context.
  We had never reproduced it, so it could never enter a comparison. Now measured, whole haystack
  in the prompt, no retrieval, no memory, our deployable prompt, our scorer, 8 samples, n=800,
  **0 failures**:

  | sample | SubEM | ctx tokens |
  |---|---|---|
  | mh_6k / mh_32k / mh_64k / mh_262k | **1 / 1 / 2 / 2** | 5,988 – 268,023 |
  | sh_6k / sh_32k / sh_64k / sh_262k | 29 / 40 / 47 / 26 | — |
  | **overall** | **18.50** | |

  → Against our gpt-4.1-mini long-context arm at **17.42 ± 0.14** ($n{=}3$): **+1.08**. A
  frontier reasoning model, given the entire corpus and **205× the answer budget**, gains about
  one point over a smaller one. Long-context capability is not what this task is short of.
  → **It fails by trusting its priors over the text, and we have the transcripts.** Asked which
  sport Blair Walsh plays with the haystack saying *rugby*, it answers *American football*; asked
  where Igor of Kiev's spouse died with the haystack saying *Rodez*, it answers *Kyiv*. The
  answers are fluent, confident and drawn from world knowledge the corpus deliberately
  contradicts. Multi-hop collapses to 1–2% for this reason while single-hop holds at 26–47%.
  → **The 53.0 row is therefore not reproducible under a deployable prompt**, and the gap between
  53.0 and 18.50 is the size of the benchmark's own affordance — its prompt tells the reader that
  the newer fact carries the larger serial number. E93 measured that affordance to be worth
  −21.12 to a long-context model; this is the same effect at a larger model scale.
  → **CANTOR is +45.29 over it** (63.79 ± 0.69 vs 18.50).

  **Protocol deviation, stated because it cuts our way and must not be hidden:** gpt-5-mini is a
  reasoning model that spends its completion budget on hidden reasoning before emitting anything.
  Measured here: it returns the empty string at caps of 10, 64 **and** 256, and answers only at
  1024, having spent 192 reasoning tokens. At our protocol's 10-token cap it would score **0.00 on
  every question by construction**, so running it that way would have manufactured a comparison
  rather than measured one. It was given **2,048** tokens. This arm is *not* budget-matched to any
  other arm in this file, and the harness prints that warning on every run.

- **2026-09-12, E100: our error bars do not survive a change of machine, and a bridge arm proved
  it by failing at its own job.** The last-write-wins arm (E-LWW) runs on jar `93fed1d1`, while
  arm A's 63.79 ± 0.69 was measured on the frozen `1fb75b65`. Comparing across those is exactly
  what A12 forbids, so a bridge was run: CANTOR config, `lastWriteWins=false`, on the LWW jar.

  It scored **61.00**, against arm A's three runs of **63.00 / 64.25 / 64.13** (mean 63.79, sd
  0.70) — below every one of them, and consistently so on **all eight samples**.

  → **The bridge as executed cannot attribute that shift, because I changed three things at once:**
  the jar, the machine (a fresh Hetzner cpx51 rather than the original host), and
  `embedderWorkers` (6 → 4). That is a design error in the control, and it is recorded as one.
  → **What it does establish is a threat to validity nobody had raised:** cross-environment
  variance is at least **2.8 points**, four times the ±0.69 we quote from three same-environment
  runs. Our published error bars describe run-to-run noise within one host and **must not be read
  as reproducibility bounds**.
  → **The 40-point result is untouched by this**; a 3-point environment shift cannot reach a gap
  of 30–45 points. **Any sub-3-point claim across environments is not supportable**, which
  specifically includes the LWW−CANTOR delta of −0.66.
  → Bridge r2/r3 launched on the same box to separate a stable shift from one unlucky run. The
  *valid* control for LWW remains the same-machine, same-jar, same-workers run queued locally.

- **2026-09-13, E101: the A2 generality campaign was racing itself for seven hours and its output
  is discarded.** Found by asking why an arm that had been ingesting since ~18:00Z had printed no
  score line. The absence was benign — per-sample scores print in one block after the whole loop —
  but looking closer found three real faults:

  1. **The launcher was started twice** (`run_generality.sh` and a copy, `run_gen2.sh`). Both used
     **identical `--run-tag` values** and the same `--output-dir`, so each overwrote the other's
     checkpoint. One file, two writers, alternating.
  2. **`pkill -f "memory-server[.]jar"` sat inside the arm loop.** Each copy restarts the server
     between the `supersede=true` and `supersede=false` phases — and with two copies running, one
     script's restart SIGTERMs the server the *other* script's in-flight arm is talking to. The
     `rc=143` entries in the old log are that, and `pkill -f` is a hazard this project has already
     paid for twice.
  3. Consequently two processes were running the **same** arm (`gen-sup-true-r1`, differing only
     in `--store-workers`), while the `supersede=false` ablation — the entire point of A2 — had
     not started, because it is sequenced after three `true` runs.

  → **Seven hours of box time produced nothing usable.** The partial checkpoint has two authors
  and at least one arm ran against a server that was killed under it, so no number from it is
  reportable. Discarded rather than salvaged.
  → **Relaunched as `gen_clean.sh`:** one process, two servers on **distinct ports started once**,
  both arms **in parallel** rather than sequentially, distinct tags, distinct logs, distinct
  output directories, and **nothing killed by pattern**. Running the arms concurrently also halves
  the wall time the sequential design would have cost.
  → **The ablation is observable, and that was checked at launch rather than assumed**: the
  `supersede=false` server reports `admission=… contradictionDetection=false` in its own
  `/config`, printed by the arm as `[config] verified: facts=true, supersede=false` before a
  single document was stored. A toggle that silently did nothing would have produced "adjudication
  doesn't matter on this competency" — the exact false conclusion this project's ablation rule
  exists to prevent.
  → **My earlier status reports said "generality: supersede on/off, n=3 each, running". That was
  wrong.** What was running was one arm, twice, sabotaging itself. I reported the launch and never
  verified the effect, which is the failure this working agreement names first.

- **2026-09-13, E102: correcting E100 — there is no established jar or machine effect; what the
  bridge actually found is that our error bars are too narrow.** E100 read a single bridge run of
  **61.00** against arm A's 63.79 ± 0.69 and concluded "cross-environment variance is at least 2.8
  points". A second run of the **same arm, same box, same jar, same config** scored **63.62**.

  | arm | runs | spread |
  |---|---|---|
  | arm A (jar `1fb75b65`, original host) | 63.00 / 64.25 / 64.13 | 1.25, sd 0.69 |
  | bridge (jar `93fed1d1`, gapclose box) | 61.00 / 63.62 | **2.62** |

  → **63.62 sits inside arm A's observed range.** The 61.00 was not reproduced, so **no jar effect
  and no machine effect is established**; the difference of means is −1.48 on n=2 against n=3 and
  is not separable from noise.
  → **The real finding is about our own error bars, and it is worse than a machine effect would
  have been.** Two runs of one arm on one host spread **2.62 points** — nearly four times the
  ±0.69 that three runs of arm A happened to show. Arm A's tight cluster was a small-sample
  accident, not the measurement's true precision. **Every ±0.x in this file understates run-to-run
  variance**, because three runs cannot estimate a spread this wide.
  → **Consequence, stated once and applied everywhere:** no claim below roughly **3 points** is
  supportable on this benchmark at n=3, regardless of environment. That specifically kills the
  **LWW − CANTOR delta of −0.66** as a reportable number — it is noise, and the same-machine
  control will not rescue it because the problem is variance, not confounding.
  → **What is untouched:** adjudicate-vs-accumulate (+30.4), CANTOR vs HippoRAG (+40.4), CANTOR vs
  gpt-5-mini long-context (+45.3). A 3-point noise floor cannot reach any of them.
  → **This is the second revision of this point in one night.** E100 over-read one run; E102
  corrects it with two. The lesson is the one already in this file under a different name — a
  single run is not a measurement — and I applied it to competitors' numbers while quoting a
  three-run sd of our own as though it were precision.

- **2026-09-13, E103: the "3-point noise floor" of E102 was reverse-engineered; here is the
  computed resolution instead, and it retracts two claims of ours.** E102 observed a 2.62 spread
  and asserted "roughly 3 points" as a floor below which nothing would be interpreted. That number
  was chosen after seeing the data and rounded to something convenient, and "decline to interpret"
  is the wrong posture besides — the scientific statement is the difference *and* its interval.

  Pooling within-arm variance across the three replicated arms:

  | arm | runs | sd |
  |---|---|---|
  | CANTOR arm A (jar `1fb75b65`) | 63.00 / 64.25 / 64.13 | 0.69 |
  | CANTOR bridge (jar `93fed1d1`) | 61.00 / 63.62 | 1.85 |
  | LWW (jar `93fed1d1`) | 63.12 / 62.88 | 0.17 |

  **Pooled sd = 1.05 on 4 df.** For a 3-run arm against a 2-run arm the 95% interval on a
  difference of means is **±2.66**.

  → **CANTOR − LWW = +0.79, interval [−1.87, +3.45].** Consistent with zero. Unchanged conclusion,
  now derived rather than declared.
  → **This is a property of how often we ran each arm, not of the benchmark.** The interval
  narrows with more runs. E102's "floor" framing made a small-$n$ consequence sound permanent,
  which is exactly how a convenient threshold gets built and is why it was challenged.
  → **Applied consistently it retracts two claims we had made in our own favour:**
    - *"A frontier reasoning model gains about one point."* The gpt-5-mini/gpt-4.1-mini difference
      is **+1.08**, inside the interval. They are **indistinguishable** — which is the stronger
      statement anyway, and should have been reached by measurement rather than rhetoric.
    - *"A store that retired the stale claim barely notices the affordance removal."* CANTOR's own
      cost is **−1.84**, inside the interval. **Not established.** The affordance asymmetry now
      rests only on the arms that lose **12.37** and **21.12**, which are resolved. We can say
      removing the hint is demonstrably costly to systems that retrieve both values; we cannot yet
      say it is cheap for ours.
  → **Untouched**, at more than ten times the interval: adjudication **+30.4**, HippoRAG **+40.4**,
  gpt-5-mini **+45.3**.
  → **Queued to close the affordance claim properly:** n=3→5 per prompt resolves 1.84 (half-width
  1.53). Two more runs per prompt are queued on the gapclose box behind bridge r3. The added runs
  are on a different host, which *inflates* the pooled variance rather than flattering it, so a
  resolution obtained anyway is conservative.

- **2026-09-13, E104: last-write-wins at n=3 — the null holds, and the resolution estimate of
  E103 was itself too optimistic.** The LWW arm completed its third run.

  | run | SubEM |
  |---|---|
  | lww-r1 | 63.12 |
  | lww-r2 | 62.88 |
  | lww-r3 | **66.00** |

  **LWW = 64.00 ± 1.74 (n=3)** against CANTOR deployable **63.79 ± 0.69 (n=3)**.
  **CANTOR − LWW = −0.21, 95% CI [−3.09, +2.67].** Consistent with zero, and the point estimate
  now leans *toward* LWW. The role-typed rule is not distinguishable from a trivial last-write-wins
  cache on this benchmark, now at n=3 per arm rather than 3-vs-2.

  → **The arm's own sd went from 0.17 at n=2 to 1.74 at n=3** — a tenfold change from a single
  additional run. That is the clearest illustration in this file of why a small-$n$ standard
  deviation is not a precision estimate.
  → Pooled sd across the three replicated arms rises **1.05 → 1.44** (df=5), and the 95% interval
  for a 3-vs-3 comparison from **±2.66 → ±2.88**.
  → **This retires the affordance experiment as specified in E103.** That entry claimed n=5 per
  prompt would resolve the 1.84 affordance gap (half-width 1.53). At the corrected sd, **n=5 gives
  ±2.10 and resolves nothing**; **n=8 is the first that does** (±1.55). The queued runs would have
  spent roughly ten hours of box time and returned an unresolvable answer. They were killed to
  free a box for A2 — the right action, reached for the wrong reason, and recorded as such.
  → **Unchanged, at ≥20× the interval:** adjudication +30.4, HippoRAG +40.4, gpt-5-mini +45.3.
  → **The pattern across tonight is consistent and worth naming.** Every claim attempted below
  about 2 points — the LWW delta, a machine effect, a frontier-model gain, our own affordance cost
  — has failed to survive additional runs, in both directions. Every claim above 20 points has
  been untouched by any amount of additional measurement. This instrument resolves
  mechanism-scale questions and nothing finer, and the paper should be read that way.
  → *Measured on the pre-#209 vectors route; dedup impact: [`2026-11-04-index-scale-impact`](2026-11-04-index-scale-impact/README.md) (E120). The near-duplicate label has no path to this harness's reader, and the recall-floor effect was not replayed (facts not on disk): undetermined.*

- **2026-09-13, E105: A2 — off a conflict corpus, adjudication makes no resolvable difference, and
  the sign is negative.** The generality question, run on Accurate_Retrieval: 22 samples, both
  arms, 5 shards across 5 boxes, every shard's `supersede` asserted against its own server's
  `/config` before ingest, 0 failures, merge gated on shard completeness.

  | arm | SubEM | questions |
  |---|---|---|
  | supersede = true | **67.60** | 2,000 |
  | supersede = false | **69.50** | 2,000 |
  | difference | **−1.90** | 95% CI [−4.78, +0.98] |

  → **The pre-registered prediction was "no effect" and that is what the aggregate shows.**
  Proposition 2 proves inertness without conflicting claims on a functional predicate;
  Accurate_Retrieval contains none. −1.90 sits inside the question-level interval *and* inside the
  ±2.88 run-to-run half-width measured on Conflict_Resolution (E104).
  → **This is n=1 RUN per arm**, so run-to-run variance — the thing that has overturned four
  claims in the last day — is not captured at all here.
  → **The worry, stated rather than buried: the sign is negative in 5 of 6 sources.**

  | source | true | false | diff |
  |---|---|---|---|
  | ruler_qa2_421K | 53.00 | 61.00 | **−8.00** |
  | eventqa_65536 | 84.00 | 87.20 | −3.20 |
  | eventqa_full | 70.40 | 72.40 | −2.00 |
  | ruler_qa1_197K | 59.00 | 61.00 | −2.00 |
  | eventqa_131072 | 77.80 | 79.00 | −1.20 |
  | longmemeval_s* | 26.33 | 25.00 | +1.33 |

  A consistent sign across sources is more concerning than the aggregate alone suggests, because
  *"no effect"* and *"a small real cost"* are indistinguishable at this n. **This is recorded as
  unresolved and leaning negative, not as flat.** r2 and r3 are running on the same shard layout.
  → **Correction made during the analysis:** the first difference-of-means SE printed as
  `0.00` and declared "EXCLUDES ZERO". For 0/1 outcomes the expression used reduces to exactly
  zero. The binomial SE is **1.47**. Caught because a zero standard error is impossible, not
  because the formula was re-derived with care.
  → **Where this leaves the claim, bounded on both sides by measurement rather than argument:**
  adjudication is worth **+30.4** on conflict-bearing memory and **nothing detectable** off it.

- **2026-09-13, E106: the published 53.0 row re-run under its own prompt — it is 61.88, and
  CANTOR still beats it.** E99 measured gpt-5-mini long-context under the *deployable* prompt at
  18.50. That never licensed a comparison to the published **53.0**, which was measured under the
  benchmark's own FactConsolidation prompt. Run now in that configuration — whole haystack, no
  retrieval, no memory, 8 samples, 100 questions each, 0 failures, one process per sample in
  parallel:

  | sample | gpt-5-mini | CANTOR bench (n=3) | diff |
  |---|---|---|---|
  | sh_6k | 100.00 | 89.33 | +10.67 |
  | mh_6k | 88.00 | 62.33 | +25.67 |
  | sh_32k | 94.00 | 82.33 | +11.67 |
  | sh_64k | 87.00 | 83.67 | +3.33 |
  | mh_32k | 54.00 | 50.33 | +3.67 |
  | mh_64k | 29.00 | 52.67 | **−23.67** |
  | mh_262k | 4.00 | 30.00 | **−26.00** |
  | sh_262k | 39.00 | 74.33 | **−35.33** |
  | **average** | **61.88** | **65.62** | **+3.74** |

  → **CANTOR is ahead by 3.74, outside the ±2.9 resolution (E104). Resolved.**
  → **The published number understated the model.** 53.0 was reported; we measure 61.88 in that
  configuration. We beat a stronger competitor than the leaderboard advertises, which is the
  direction that matters — had it gone the other way the claim would have died here.
  → **The shape is the finding, not the average.** gpt-5-mini *wins* on short haystacks and
  collapses on long ones: single-hop 100 → 39 and multi-hop 88 → 4 as the corpus goes 6k → 262k
  tokens, while CANTOR moves 89 → 74 and 62 → 30. **The crossover is around 64k tokens** — a
  frontier long-context model beats a memory system on short corpora and loses badly on long
  ones, which is precisely the regime a memory system exists for.
  → Under the deployable prompt the same model scores **18.50**, below plain chunk retrieval. The
  benchmark's hint is worth **~43 points** to it and **~1.8** to us.
  → **Protocol deviation, restated because it favours the competitor:** gpt-5-mini received 2,048
  answer tokens against every other arm's 10, because at 10 it emits the empty string and would
  score 0.00 by construction. It still loses.
  → **Two retractions on the way to this number, both mine, within one hour.** I called the result
  "definitively SOTA" before this arm had run, on the strength of a published figure we had not
  reproduced. Then at 4 of 8 samples — all of them the small ones, all won by gpt-5-mini — I
  reported that the SOTA claim was dead. Both statements were single-window reads of an
  incomplete run. The four outstanding samples decided it, and they were the ones I had not seen.

- **2026-09-13, E107: A2 at n=3 — adjudication does not go inert off a conflict corpus, it costs
  2.6 points, and Proposition 2's prediction is wrong.** Accurate_Retrieval, both arms, 3 runs
  each, 5 shards per run, 30 shard-runs, 12,000 questions, **0 failures**, every shard's
  `supersede` asserted against its own server's `/config` before ingest, merge gated on shard
  completeness *and* on the asserted config matching the arm.

  | arm | mean | sd | runs |
  |---|---|---|---|
  | supersede = true | **66.83** | 0.68 | 67.60 / 66.60 / 66.30 |
  | supersede = false | **69.43** | 0.90 | 69.50 / 70.30 / 68.50 |

  **Difference −2.60, 95% CI [−4.41, −0.79]. Excludes zero.** The arms do not overlap: true spans
  66.30–67.60, false spans 68.50–70.30. **All six sources are negative**: eventqa_full −3.67,
  ruler_qa1_197K −3.67, eventqa_131072 −2.80, eventqa_65536 −2.40, ruler_qa2_421K −2.33,
  longmemeval_s* −0.56.

  → **This is the pre-registered damaging outcome.** The registered prediction was *no effect*,
  from Proposition 2: on a corpus with no conflicting claims on a functional predicate the store
  is identical to an accumulate-only one. The measurement says otherwise.
  → **The proposition is not false; its premise never holds in deployment.** Adjudication keys on
  whether a predicate is *functional*, and with `vocabulary: none` — which is every run in this
  file (E96, A10) — `isMultiValued` falls back to the **extraction model's per-claim
  `cardinality` guess**. Any relation the model happens to mark `one` is treated as functional. So
  the store does not sit inert on a conflict-free corpus: **the extractor manufactures the
  conflicts**, and supersession retires claims that nothing in the corpus contradicts.
  → **This is A11's false-functional risk, finally measured.** E98 found 0 of 117 on
  FactConsolidation and said plainly that the corpus could not produce a non-zero because it
  scores the latest value as gold. Accurate_Retrieval can, and the cost shows up as a
  **2.6-point aggregate loss**. The risk was never hypothetical; the earlier benchmark was
  incapable of exposing it.
  → **It got worse with more data, not better.** At n=1 (E105) this read −1.90 and was recorded as
  unresolved and leaning negative. At n=3 it is −2.60 and resolved.
  → **Consequence for the claim.** Adjudication is worth **+30.4** on conflict-bearing memory and
  **−2.6** where conflicts are absent. It must be scoped rather than switched on by default, and
  that is a shipping constraint, not a footnote.

- **2026-09-18, E108: the integrated CANTOR answering path on all eight FactConsolidation cells —
  705 of 800 against the reproduced comparator's 598.** A different arm from every row above: those
  measure retrieval feeding an external reader, this answers from memory alone by planning a
  question into ordered subquestions, selecting one declared relation per hop, matching evidence for
  that hop and carrying the resolved value onward. A hop no declared relation states is detoured or
  refused, and a refusal scores wrong rather than leaving the denominator. Official normalized
  SubEM, 100 questions per cell, one candidate jar
  `eae1d472a4030a89814fada00a0b58cad16a24e36c3bb02307a09fed78859f56`, both arms
  `gpt-4o-2024-08-06`, pinned official scorer `d77976be…`.

  | History | SH CANTOR | SH CAR | MH CANTOR | MH CAR |
  |---|---|---|---|---|
  | 6K | 100 | 100 | 92 | 52 |
  | 32K | 98 | 98 | 83 | 55 |
  | 64K | 96 | 96 | 81 | 57 |
  | 262K | 97 | 96 | 58 | 44 |
  | Pooled | 391 | 390 | **314** | 208 |

  → **Single-hop is parity, multi-hop is the whole margin**: 88.12% against 74.75% pooled, and every
  point of it comes from the multi-hop cells. Single-hop was already saturated for both arms.
  → **This replaced a published 701 after a defect was found in it.** Admission was discarding whole
  documents whose extracted span began or ended inside a word — the proposer miscounted the numbered
  line prefix by one character — and the pipeline still recorded ingestion as complete. Fifty source
  facts were lost. **The silence, not the off-by-one, is the finding**: a rejected document now needs
  a waiver naming it before ingestion counts as complete or any cell is answered, and that gate, not
  the span repair, is what would have caught it.
  → **The three corrections were measured separately**, which is why they can be quoted at all: span
  repair took 262K rejections 56 → 11 and scored 699; declared record wordings took 262K 11 → 2 and
  64K 7 → 1; the neighbourhood confirmation added one answer at 262K multi-hop with no regressions.
  Restoring the lost facts did not by itself raise the score — 699 is two *below* the superseded 701,
  inside what re-answering the same questions moves on its own.
  → **95 remain wrong: 61 answered incorrectly, 34 refused** — undeclared_hop 15,
  semantic_match_insufficient 9, missing_hop_evidence 6, invalid_evidence_selection 2,
  invalid_or_failed_plan 2. Three source facts are absent by name and waived: two are catalog
  coverage gaps where the relation exists in the inventory but is not declared for that entity, one
  is a record whose two declared wordings contradict each other in direction.
  → **Limits, stated because they bound the claim.** One history per length, one revision, no
  repeated sampling, therefore **no variance estimate** — and this package's own 699-versus-705 pair
  is the caution about reading small differences. The comparator is the published SH-Conflict/CAR
  campaign replayed from its frozen per-question files, **not re-run here**. It does **not** lead
  Pith's self-reported multi-hop 95/83/84/68 against our 92/83/81/58, and those are vendor figures
  under a protocol whose equivalence to ours is unestablished. No world-knowledge fallback exists, so
  questions whose gold is reachable only outside the history are scored wrong.
  → Evidence, protocol and offline verifier live outside this repo, in the campaign workspace at
  `experiments/cantor_parity/sota-20260918/`; the candidate source is the `memory` tree at
  `51b3c9f`.

- **2026-09-19, E109: the benchmark's own answer key disagrees with its conflict-resolution rule on
  6% of multi-hop questions, and 15% at 262K — so part of the remaining gap is unwinnable by any
  technique.** A conflict-resolution corpus states a fact twice and expects the surviving reading.
  Whether its key follows that rule is not normally checkable, because checking it needs to know
  which assertion the corpus retired, and most readers do not keep that. This memory does. For each
  question the audit takes the chain the reader walked, isolates the last link, and asks which
  reading of that link the key names: the surviving one, only the retired one, something else, or a
  link never revised at all.

  | Cell | Questions | Key names the surviving reading | Key names the retired reading | Link never revised |
  |---|---|---|---|---|
  | mh32k-08 | 99 | 64 | 1 | 21 |
  | mh64k-06 | 100 | 70 | 2 | 17 |
  | mh262k-08 | 99 | 51 | **15** | 7 |
  | Pooled | 298 | 185 | **18** | 45 |

  → **18 of the 86 remaining multi-hop failures are not winnable.** A reader that returns any mention
  collects them; a reader that follows the corpus ordering cannot. At 262K three chains whose earlier
  hops are not in dispute end on Esperanto's creator, Ibn Saud's work city and John Wesley's birth
  city, each naming the assertion a later line replaced.
  → **The obvious alternative was tested and rejected.** If the questions were asked as of an earlier
  moment, some cutoff would answer more than no cutoff. Sweeping every threshold from 1,000 to 18,332
  source positions, the count rises **monotonically to its maximum with no limit** — there is no
  as-of reading that explains the key.
  → **Why it concentrates at 262K is unexplained**; the share of revised keys is close across the
  three histories. **mh6k was not audited**, so 18 is a floor over three cells, not a total over
  four.
  → **The audit reads a finished run and never selects an answer.** Using it to pick the retired
  reading where that matches the key would be fitting to the key and would make our own number
  meaningless. What it does establish: **published scores in this band are not comparable unless the
  systems behind them resolve conflicts the same way.**

- **2026-09-19, E110: the confirmation stage's reworked judging was already measured, and the commit
  message alone could not tell us that.** The neighbourhood confirmation pass first shipped with an
  instruction to prefer the chain's own evidence; measured at 262K multi-hop it replaced an answer on
  6 of 100 questions — one wrong turned right, none right turned wrong, five wrong replaced by
  another wrong — against a measured ceiling of 10 recoverable questions. The instruction was then
  rewritten to weigh the chain's answer as one candidate among the stored facts and to cite a single
  item unless the question asks for several.
  → **That rewrite is inside the jar that produced E108**, not after it. `build-22`'s recorded source
  digest for `RecordedCantorModel.java` equals the file at `memory` `51b3c9f`; all 183 main Java
  sources match; rebuilding from head reproduces jar `eae1d472…` **bit for bit**; and the amendment
  record binds the rewrite to `build-21 → build-22`.
  → **The trap, recorded because a re-measure was nearly paid for.** The rewrite's commit message
  quotes the *deferring* version's numbers as its trigger, which reads as a result if the message is
  taken alone. Separately, the source bundle named for the result — `java-cantor-sota` — carries the
  **superseded 701**, not the 705. A directory name was trusted where a digest was available.
  → **The check that settles it in one step**: hash the candidate's sources against the build record,
  or compare the class digest the run itself recorded in `capabilities-before.json`. Ask the artifact
  what it contains. The amendment ledger, not the commit message, is the record of what a build
  measured.
