# Defect hunt 2026-11-04, class 2: scale, unit or threshold mismatch

A score, distance, time or size compared against a threshold, or blended with a value, that
assumes a different scale. The known instance is #200 (vectors scored `(1+cos)/2` while thresholds
assumed raw cosine; fixed in PR #215).

Method: every comparison of a similarity, distance, score, probability, timestamp, duration or
token count against a constant or setting in the main sources of memory-api, memory-core,
memory-facade, memory-store-embedded, memory-store-vectors, memory-server, memory-mcp,
memory-mcp-server, memory-cli, memory-inference and memory-security was listed and read. Each
suspect got a test at the lowest layer that shows it. A suspect whose test could not be made to fail
is listed as not reproduced, with no issue.

Every "red" below was observed on this branch before the fix: the test was run against unchanged
main sources, failed with the message quoted, and was committed alone before the fix.

## Fixed (red, then green)

| Issue | Site | Red test, failure before the fix |
|---|---|---|
| #218 | `memory-store-vectors/.../MemoryFilters.java:93` (`epochMillis`), stored bounds `:117-120`, query instant `:158`, `:167` | `VectorIndexContract.search_validAtIsExactBelowAMillisecond` / `search_knownAtIsExactBelowAMillisecond` on `VectorCollectionIndexTest`: `Expecting actual: [] to contain exactly ["closed"]` (and `["old"]`); brute force passed |
| #219 | `memory-core/.../MemoryStore.java:858`; `memory-core/.../Compaction.java:137` | `SimilarityBoundaryTest.admissionReportsANeighbourExactlyAtTheNearDuplicateThreshold`: `Admitted[...]` not `NearDuplicate`; `deduplicationRetiresARestatementExactlyAtTheThreshold`: `expected: 1 but was: 0`. Premise test (score is exactly `0.9f`) passed before and after |
| #220 | `memory-core/.../Compaction.java:131-133` | `DeduplicationBudgetTest.aLiveDuplicateRankedBehindARetiredOneIsStillRetired`: `expected: 1 but was: 0` |
| #221 | `memory-core/.../MemoryStore.java:2670`, `:2679-2681` | `RerankOverFetchTest`: semantic `expected: 20 but was: 8`; hybrid `expected: 20 but was: 14` |
| #223 | `memory-api/.../temporal/HalfLifeDecay.java:44-50`, `:56-63` | `HalfLifeDecayTest.at_aSubSecondHalfLife_decaysByTheFormulaNotToZero`: `0.0` not `0.25`; `at_countsTheFractionOfASecond`: `0.5` not `0.3536`; `ofDays_aPositiveDurationShorterThanASecondIsAccepted`: `IllegalArgumentException: halfLife must be positive: PT0S` |
| #224 | `memory-core/.../codec/WorkingMemoryCodec.java:50`, `:94` | `WorkingMemoryCodecTest.aFractionalTtlRoundTripsExactly`: `expected: 1.5S but was: 1S`; `aSubSecondTtlDoesNotDecodeAsZero`: `expected: 0.5S but was: 0S` |
| #225 | `memory-api/.../model/WorkingMemory.java:201-211` vs `:224-233` | `WorkingMemoryBudgetTest`: `expected: 8000 but was: 8001` (the two estimates); `expected: true but was: false` (the two checks with a long summary) |

## Awaiting an owner decision

| Issue | Site | Why not fixed here |
|---|---|---|
| #226 | `memory-core/.../MemoryStore.java:2597`, `:2929-2940`; `memory-api/.../recency/RecencyModel.java:65-67` | The recency blend (default on, 0.80, on the default hybrid route) and the importance blend are calibrated for cosine but receive RRF scores (hybrid) or raw BM25 (lexical). `BlendScaleTest` (committed `@Disabled("#226: ...")`) shows the order flipping between hybrid and semantic recall with an empty lexical leg: `expected: ["a", "b"] but was: ["b", "a"]` for both blends. Any fix changes the default ranking, so it needs a decision and a measurement on more than one dataset. Options and a recommendation are in the issue. |

## Not reproduced

| Site | Suspicion | Why no issue |
|---|---|---|
| `memory-core/.../WorkingMemorySessions.java:157` with `InMemoryDocumentStore.java:65` / `FileDocumentStore.java:125`; `memory-facade/.../Memory.java:1290-1298`, `:1339-1342` | Session TTL on two clocks: the document stores stamp expiry with `Instant::now` while `Memory.Builder.clock` drives `WorkingMemory.isExpiredAt`. A replay or fixed clock would lose sessions after an hour of wall time. | Read in code, not made to fail: through the facade both stores use the wall clock, so a divergence needs an hour of real time or a test that builds the split itself. Recorded here; no issue filed without a failing test. Also recorded: the store expires at the boundary instant and `WorkingMemory` only strictly after it. |

## Clean (examined, no mismatch)

Verdicts from reading the code; a clean row carries no test of its own beyond the suites that
already cover it.

| Site | Why clean |
|---|---|
| Both `VectorIndex` implementations (`BruteForceVectorIndex.java:69,111,115,169-175`; `VectorCollectionIndex.java:483-530`) | Both score raw cosine of unit vectors since #200 / PR #215; `VectorIndexContract.search_scoresAreCosineSimilarity` holds both to it. |
| Similarity floor, `MemoryStore.java:2560-2563` | Cosine `hit.score()` against a float floor (0.0 by default, `RetrievalSettings.java:93`), applied before fusion, so no fused score meets it. |
| Admission near-duplicate scale, `MemoryStore.java:858`; `AdmissionSettings.java:31-33,44,72` | Cosine against cosine; the doc rejects the reference's 0.35 distance. Only the float/double edge was open (#219, fixed). |
| Compaction dedup scale, `Compaction.java:111,137`; controller default 0.95 (`MemoryApiController.java:774-776`) | Cosine against cosine (#219 and #220 aside, both fixed). |
| RRF, `ReciprocalRankFusion.java:91`, smoothing 1 (`MemoryStore.java:213`) | Reads positions only; its output is compared to no constant (only blended, #226). |
| MMR, `MaximalMarginalRelevance.java:97,115-139` | Relevance from position in [0,1]; the penalty is a dot product of unit vectors. Same scale. |
| Over-fetch saturation, `MemoryStore.java:2670` | Counts, saturating to `Integer.MAX_VALUE` (#221 aside, fixed). |
| Rerankers, `Reranker.java:37`, `LocalReranker.java:56-58`, `OpenAiReranker` | Return an order; no logit or probability is compared to a threshold. |
| Forgetting, `LifecycleMaintenance.java:234,263-266` | Importance [0,1] times decay [0,1] against `minImportance` 0.1 (`TypeRegistry.java:131-139`); ported as `PORTING.md:25` records; opt-in. |
| TTL expiry, `LifecycleMaintenance.java:186,201-219` | `Instant` plus `Duration` against `Instant`, measured from valid-from as `TtlPolicy.java:30` documents. |
| Authored staleness, `LifecycleMaintenance.java:154`, `StaleAfter` | `LocalDate` at start of day UTC against `Instant`, as documented. |
| Vertical-type TTL, `VerticalTypes.java:120-138` | ISO-8601 `Duration.parse`, no unit guess. |
| Dreaming schedule, `DreamCadence.java:155-158,356-358`; `DreamTriggers.java:77` | `toNanos` with `NANOSECONDS`; `Duration` divided by `Duration`; ISO parsing. |
| Consolidate older-than, `MemoryApiController.java:792-794`; `Compaction.java:179-184` | `olderThanDays` through `Duration.ofDays`; a cutoff `Instant` against `recordedAt`. |
| Review minimum age, `ReviewController.java:120`; `Memory.java:902` | ISO `Duration`. |
| CLI instant parsing, `CliRecord.java:233-245` | ISO text, or decimal epoch seconds with a fraction, matching Jackson's `Instant` encoding; the server sets no timestamp feature that would emit millis. |
| Vectors pushdown storage unit, `MemoryFilters.java:92-101,113-117` | Both sides epoch millis; `OPEN = 4e15` exactly representable; importance a double on both sides (the sub-millisecond granularity was #218, fixed). |
| Temporal reference stack: `TemporalProvenance.java:81`; `GroundedAdmission.java:577-586`; `TemporalFields.java:105-116`; `HistoricalAliasRanking.java:30,116-133` | Epoch-days against epoch-days; caller-attested integers within one contract; RRF 60 matching the recorded `rrf_k` (`TemporalRetrieval.java:138-139`), scores only ordering within one ranking. |
| `WindowedEmbedder.java:56,119` | The character floor is a recursion stop, not a token budget; pooled norms do not matter because both indexes normalise. |
| `LocalChatModel.java:79,199,209-210`; extractor and CANTOR `max-output-tokens` | Tokens·1000/ms with ms from `toMillis`; `maxTokens` passed through as tokens. |
| Consolidation section and arc sizes, `Consolidation.java:191,196` | Counts against counts. |
| Server, MCP, CLI, facade, security modules | No score threshold (grep for `score` comparisons returned none). |
