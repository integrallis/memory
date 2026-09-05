# MemoryAgentBench — first apples-to-apples run of memory-server

Status: AR, CR, TTL and LRU-flat COMPLETE (JSONs in this directory); LRU tier arm (Stage B) running.

## Preflight record

```text
Experiment:                    First run of our memory-server under the reference system's own
                               MemoryAgentBench harness (run_redis_memory_bench.py, unmodified),
                               to compare against the base's recorded results on the same
                               protocol. Competencies: Accurate_Retrieval and Conflict_Resolution
                               at 5 samples x 15 questions; Test_Time_Learning at 5 x 5 —
                               mirroring the base's own largest recorded runs (its README table
                               is stale; the per-run JSONs are the record).
Arms:                          Ours only, this run. The base's numbers are its OWN Dec-2025
                               recordings (self-run, not re-run by us): AR SubEM 0.54–0.64
                               (n=50–75), TTL 0.32 (n=25), CR 1.00 at n=1 (a demo, not a
                               measurement), LRU SubEM 0 in all 58 runs. A same-harness re-run
                               of the base (Redis + its app) is owed before any strong
                               comparative claim.
Configuration (recorded):      memory-server f816bc3+, embedder=gemma (embeddinggemma-300m q8,
                               in-process), retrieval=hybrid floor=0.00 overFetch=4 rrfK=1
                               recency=w=0.80 diversity=off (boot log). Generator: gpt-4o-mini
                               (the harness default, same as base runs). Chunking: harness's
                               1000-token/100-overlap.
Known protocol divergences:    The harness sends textWeight/vectorWeight (0.7/0.3 for AR) and
                               auto-enables cross-encoder reranking; our server warn-logs and
                               ignores both (RRF fusion, no reranker yet). These are OUR
                               configuration's properties, visible in the server log, not
                               silent switches.
Smoke (plumbing only):         1 sample x 3 questions completed end-to-end: 326 chunks stored
                               (~32.5 min, ~6s/chunk), retrieval + generation + scoring worked.
                               SubEM 2/3 — n=3, not evidence.
Spend:                         gpt-4o-mini generation only, projected < USD 0.5 for ~175
                               questions. Embedding is local (gemma in-process, no egress).
Evidence destination:          this directory (results JSONs + summary tables).
Stop condition:                Server death or harness error aborts the chain; partial
                               competencies are reported as partial, never silently merged.
LRU:                           Deliberately not run — needs RAPTOR-equivalent hierarchy we do
                               not have; the base's own LRU SubEM never left 0. Recorded as
                               "not run", not "no effect".

```


## Results — our baselines (measured 2026-09-03)

| axis | protocol | SubEM | token-F1 | judged (official metric) |
|---|---|---|---|---|
| Accurate_Retrieval (FULL SPLIT, 2026-09-04) | 22 samples x 100q, our harness, box | **0.7885** | 0.669 | per-source: eventqa_65536 0.954, eventqa_131072 0.894, ruler_qa1 0.830, eventqa_full 0.768, ruler_qa2 0.630, longmemeval_s* 0.410 |
| Accurate_Retrieval (subset) | 5x15, base harness, sequential | 0.720 | 0.503 | n/a (SubEM is the axis metric) |
| Conflict_Resolution | 5x15, base harness, sequential | 0.120 | 0.100 | n/a — **see the decomposition below; this aggregate is not comparable to published CR averages** |
| Test_Time_Learning | 5x5, our harness, box | 0.080 | 0.000 | n/a — but see caveat |
| Long_Range_Understanding (flat arm) | 10 novels x 1, our harness --lru-mode flat, box (gemma x5 pool, gguf.threads=3) | 0.00 (structural) | 0.186 | **f1 0.159** (fluency 1.000, recall 0.106, precision 0.449; gpt-4o judge, published protocol) |

**CR correction (2026-09-04): the aggregate was mis-compared, and the split matters.** Our five CR
samples are the first five of the dataset's eight, which are *not* balanced: `mh_6k`, `mh_32k`,
`mh_64k`, `mh_262k`, `sh_6k`. So 0.120 is a 4:1 multi-hop-weighted number, and an earlier
comparison of it against published *CR averages* (which balance single- and multi-hop) understated
us. Decomposed:

| arm | SubEM | n |
|---|---|---|
| multi-hop (6k/32k/64k/262k) | **0.067** | 60 |
| single-hop (6k only) | **0.333** | 15 |

Multi-hop at 6.7% sits at the top of a band where the entire field scores 1–7%, including a
frontier model holding the whole document. Single-hop at 33% was measured only on the *easiest*
(6K) context, so it is not comparable to published single-hop numbers measured at longer contexts.
**Owed before any CR claim:** run all eight samples so single- and multi-hop are each measured at
every context length, and pin the context length in the harness (it currently loads the whole split
and takes the first N, which is how the imbalance happened unnoticed).

**Why this axis is bottlenecked on retrieval, not reasoning** (read from the benchmark paper,
arXiv 2507.05257, verified in its text): FactConsolidation is built from MQuAKE counterfactual
edit pairs, serial-numbered so the newer fact has the larger number, and the prompt tells the agent
to prefer the larger number. Their validation with o4-mini scores **100.0 → 61.0 single-hop and
80.0 → 14.0 multi-hop from 6K to 32K context**. The task is solvable when the facts fit; what
collapses is getting the right chain into context. That points at query decomposition per hop, not
at better conflict reasoning.

**TTL caveat (measured into the record):** sample 0 is RecSys/ReDial, whose gold answers are
movie IDs while the generator answers with titles — SubEM/F1 structurally cannot score it (the
benchmark's own metric mapping uses Recall@5 for ReDial and EM for the ICL sources). The 0.080
aggregate is therefore a floor under the wrong metric for a fifth of its questions; per-source
scoring is owed before TTL numbers are compared or optimized. Store side was clean: 2,113/2,113
chunks, zero failures.

## The LRU A/B — consolidation tier vs flat retrieval (2026-09-04)

Same 10 novels, same entity-grounded prompt, same generator, same published judge. The only
variable is whether the answer is written from top-k leaves or from the constructed summary tier.

| arm | fluency | recall | precision | **judge f1** |
|---|---|---|---|---|
| flat (top-k leaves) | 1.000 | 0.106 | 0.449 | **0.159** |
| **tier (constructed)** | 1.000 | **0.231** | 0.300 | **0.246** |

**Recall more than doubled (+118%) and f1 rose 55%** — the tier did the job it was built for:
covering the plot. Precision fell 0.449 → 0.300, which is also exactly as predicted: summarization
introduces sentences the expert summary does not support. That trade is the Forge's brief — a
citation-locked verifier attacks precisely the unsupported-sentence failure while the tier keeps
the coverage — and it is why Stage C exists.

Three of ten novels still score 0.000 recall; whether that is a tier failure, a generation failure
or a judge artefact is not yet diagnosed and is owed before the next iteration.

Against the field on this axis (the benchmark authors' numbers, gpt-4o-mini backbone, "Summ"
column — directional, since their runs are theirs and ours is n=10): a proprietary full-context model 52.5,
GPT-4o full-context 32.2, **GPT-4o-mini full-context 28.9**, BM25 19.0, embedding RAGs ~17–18,
HippoRAG-v2 14.6, RAPTOR 13.4, MemoRAG 9.2, Mem0 4.8, Zep 4.2, cognee 2.3. At **24.6** the tier
arm places above every memory system and every RAG agent measured — including RAPTOR, the
hierarchy specialist — and reaches ~85% of what the same generator achieves while reading the
entire novel, using constructed memories at a fraction of the tokens.

**The LRU diagnosis, from the judge's two axes:** precision 0.449 — what the flat summaries say
is fairly often supported; recall 0.106 — they cover almost none of the gold key points, with
four of ten novels at recall 0.000. Top-k leaves produce fluent, locally-grounded, globally
blind summaries. That is precisely the failure the consolidation tier targets (coverage), and
the deliberated arm after it targets the other axis (precision under growing coverage).

Store reliability on the right-sized box: 2,205/2,205 chunks, zero failures, ~25-40 chunks/min.

Provenance note: AR and CR ran on the reference harness (sequential); LRU and the TTL re-run use
our ported harness (parallel stores; protocol-identical chunking/scoring/payloads, ledgered in
PORTING.md). The mixed provenance is recorded here rather than hidden.


## Run log — losses and operational lessons

| when | what | outcome |
|---|---|---|
| 2026-09-03 | LRU flat arm, box | completed, judged f1 0.159 |
| 2026-09-03 | CR, TTL, AR subset | completed; CR later found to be 4:1 multi-hop weighted |
| 2026-09-04 | Stage B tier arm, takes 1–4 | four restarts: a tier intake race (fixed, serialized), a global-summary/embedder context overflow (fixed, compress-on-overflow), a duplicate tier feed (fixed, admitted-only), and one laptop thread-oversubscription stall (fixed, pool x threads <= physical cores) |
| 2026-09-04 | Stage B tier arm, take 5 | completed, judged f1 0.246 — the A/B win |
| 2026-09-04 | AR full split, box | completed, SubEM 0.7885 (n=2000) |
| 2026-09-04 | Poisoning sweep, local | **LOST after 3h32m of embedding**: NoClassDefFoundError on RetrievalSettings. Cause: memory-api was rebuilt mid-run (adding the importance-weight component) and Gradle replaced the jars the running JVM's classpath pointed at. **Lesson: a long-running measurement must not share a build tree with active development** — build a self-contained jar or snapshot the classpath before launching. Fixture intact; rerun costs only time. |

## Operational rules earned the hard way

1. **Pool size x per-instance threads must not exceed physical cores.** Measured twice in opposite
   directions: 5 x 12 on a 16-vCPU box produced hour-long orphan queues; 4 x 3 against a laptop's
   12 hyperthreads (6 physical) drove load to 47 and stores to 79 seconds.
2. **Never build while a bench runs.** See above; three and a half hours.
3. **A long batch must report progress** or it is indistinguishable from a hang, and someone will
   kill work that was fine.
4. **Spring Boot's `bootRun` optimized launch pins C1**, which never intrinsifies the Panama Vector
   API — 240x slower embedding until disabled. Any Boot app doing in-process inference must set
   `optimizedLaunch = false` or its dev-mode numbers are fiction.


## Claim-graph spike — first small gate (2026-09-04, local, n=15)

FactConsolidation `mh_6k` only — the cheapest arm, and the one the benchmark's own validation says
is solvable (o4-mini: 80% multi-hop at 6K, 14% at 32K). Facts on, graph-walk arm on.

| arm | SubEM | n | note |
|---|---|---|---|
| baseline (chunks, no facts, no walk) | 0.133 | 15 | from the 2026-09-03 run, same sample |
| facts + walk, first extractor | 0.200 | 15 | |
| facts + walk, canonical-direction extractor | **0.267** | 15 | |
| same, sequential ingestion | 0.267 | 15 | **confounded — warm store, see below** |

**Read the diagnostics, not the score.** n=15 means these differences are two, three and four
questions; nothing here is statistically meaningful on its own. What the run did establish:

1. **The mechanism engages.** A 6K context yielded **409 edges over 487 entities**; seeding found
   the right entity from the question with no recogniser and no model; two-hop chains assembled
   and reached gold answers.
2. **Extraction shape inconsistency defeats supersession — found and fixed.** The first extractor
   emitted both `author-of-our-mutual-friend | is | Charles Dickens` (a *phrase* as subject) and
   `our-mutual-friend | author | Charles Darwin`. Different `(subject, predicate)` pairs, so
   contradiction detection never fired and both the stale and updated edges lived in the graph —
   whereupon the model chained through the one matching its world knowledge, which is exactly the
   counterfactual trap this benchmark sets. The extractor now requires the entity as subject and
   the property as predicate, never "the property of the entity" as a subject phrase. After the
   fix the graph shows one canonical edge per relation.
3. **A methodology trap: re-running against a warm server measures the first run's ingestion.**
   The sequential arm reused the same `userId`, so its stores were exact duplicates and changed
   nothing. **Every arm needs a fresh scope**, or it is measuring the arm before it. This
   invalidates the sequential comparison above and is the harness's next fix.

**Open hypothesis, now untested:** parallel ingestion may break recency-based supersession when
document order encodes truth order (the benchmark serial-numbers its facts, newer = larger). Our
own store-workers parallelism would then be fighting our own conflict resolution. Testing it needs
a fresh scope per arm.


## Claim-graph ablation, clean scopes (2026-09-04, local, mh_6k, n=15 per arm)

After the fresh-scope fix, four arms under identical conditions — same sample, same server build,
same generator, one variable each.

| arm | storage | chaining | SubEM |
|---|---|---|---|
| C — baseline | 1000-token chunks | none | 0.067 |
| D — facts only | extracted claims | none | **0.000** |
| A — facts + walk (sequential ingest) | extracted claims | claim-graph walk | **0.400** |
| B — facts + walk (parallel ingest) | extracted claims | claim-graph walk | **0.400** |

**The headline is arm D.** Atomising text into facts *without a way to chain them makes multi-hop
worse than leaving it in chunks* — 0.000 against the baseline's 0.067. The reason is mechanical: a
1000-token chunk carries roughly fifty facts, so a top-10 retrieval hands the model ~500 facts and
occasionally catches both hops by luck; fact-level storage hands it ten facts, and the chance those
ten contain both ends of a two-hop chain is negligible. **Atomisation narrows retrieval.** It only
pays when something can traverse — which is exactly what the claim graph does, and why the two are
one technique rather than two.

That also corrects an assumption made earlier the same day, that fact extraction would improve
conflict resolution on its own. Measured, it does the opposite.

**Ingestion order does not matter here** (A = B), so the hypothesis that parallel stores break
recency-based supersession is unsupported at this n. Our store-workers parallelism is not fighting
our conflict resolution on this sample.

**What this is and is not.** n=15 per arm: 1, 0, 6 and 6 questions respectively. The 6× gap
between D and A/B is large enough to act on; the C-vs-D difference is one question and is not.
No arm is a claim about the axis — they are a decision about what to scale, and they say scale
facts-plus-graph together, never facts alone.


## Widened claim-graph result (2026-09-04, local, mh_6k, 3 samples x 25 questions, fresh scopes)

| arm | storage | chaining | SubEM | F1 |
|---|---|---|---|---|
| chunks | 1000-token chunks | none | 0.053 | 0.012 |
| facts + walk | extracted claims | two-hop claim walk | **0.187** | 0.024 |

**The ordering from the n=15 ablation held; the magnitude did not.** That single sample read 0.400
for facts+walk against 0.067 for chunks. Across three samples it is 0.187 against 0.053 — still
roughly 3.5x, still the same direction, but the single-sample number was optimistic by more than
double and must not be quoted as the effect size.

**F1 is the standing problem in both arms** (0.024 and 0.012). SubEM says the answer is present;
F1 says it arrives buried. For the graph arm that is walked evidence being dumped into context.
This is precisely what trunk compaction is built to attack, and the prediction is recorded in
`TRUNK-COMPACTION.md` before any trunk measurement exists.

**Caveat on timings, not on accuracy.** Gradle builds ran concurrently with this benchmark and drove
the machine's load average to 159; sample 1 ingested in 556s where the comparable arm took 400s.
Retrieval quality does not depend on CPU load, so the SubEM/F1 figures stand, but no ingestion
timing from this run should be cited.


## Long_Range_Understanding tier arm, re-run with the type filter fixed (2026-09-05)

Paired on the same nine novels, same section=8/arc=6, same generator and judge; the only change is
that search narrows retrieval by type instead of trimming its output afterwards.

| | judged f1 | recall | precision |
|---|---|---|---|
| through the bug | 0.273 | 0.257 | 0.333 |
| fixed | **0.379** | **0.392** | **0.445** |

Summaries retrieved per novel went from `[2,0,3,4,3,4,0,2,2,0]` to `[19,13,16,13,13,14,14,13,16,23]`.
The two novels that scored exactly 0.000 — because they retrieved nothing and the model answered
from parametric memory — now score 0.297 and 0.394.

**Read the paired figure, not the aggregate.** The earlier 0.246 was a mean over ten novels
including one zero; against the same nine it was 0.273. The honest gain is +0.106, not +0.133.

Novel 9 is missing because the *judge* returned unparseable output for it. Its prediction was
fine — 23 summaries retrieved, 10361 characters. That is a harness gap (the judge needs a retry on
malformed output) and not a property of the arm.

**Novel 5 regressed and is worth keeping in view**: precision fell 0.426 to 0.167 while recall rose
0.423 to 0.577. Giving a summariser nine times the context is not uniformly an improvement, and the
tier's win is an average over novels that move in both directions.
