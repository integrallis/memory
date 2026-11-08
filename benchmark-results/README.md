# Benchmark results

Chronological index. Every retained result records the question and pass condition *before* tuning,
the exact setup, and what changed as a consequence — including "nothing", which is a legitimate and
common outcome.

| date | what | outcome |
|---|---|---|
| 2026-11-08 | [#267 stage 0b: corrected collateral rule, fresh forget set](2026-11-08-derived-leak-stage0b/README.md) | Collateral redefined (after seeing stage 0) as losses of questions with a live gold turn; losses whose gold was all forgotten are reported as expected loss. On a forget set disjoint from stage 0's (seed 20261108), B, C and A-excise pass: leak 0 on both datasets, 0 of 395 LoCoMo-10 collateral, 3 expected losses of 8 per cell. The stage 0 definition would also have passed them on this sample (0.74 %). Stage 0 not re-scored (E124). |
| 2026-11-08 | [#288 X1 step 1: oracle partition vs global store](2026-11-08-x1-partition-vs-global/README.md) | Family (A) passes step 1: oracle split by source beats one shared BM25 store outside the interval on 3 of 5 ICL sources at 1,000-token records (clinic150, nlu, trec-coarse); banking77 null, trec-fine bound at zero. A source filter over the shared index captures the whole effect; split IDF adds nothing. TREC gains are mostly a duplicate-text label collision. Step 2 (family B, routers) is next (E125). |
| 2026-11-08 | [C3/C5 published derivatives vs raw turns](2026-11-08-c3-c5-derivative-keys/README.md) | C3 (#281), LoCoMo-10, budget-matched: observations and summaries beside raw turns (fused, or as keys expanding to turns) beat raw turns on gold-evidence coverage at 1k and 4k (hybrid 0.653 → 0.724–0.733 at 1k, 0.788 → 0.817–0.841 at 4k); used instead of turns they do not. 5 of 7 units advance to the judged arm; kill not met. C5 (#266) pending: the LongMemEval-S fact leg was not run (20–42 h of embedding on the shared laptop). Gate reproduced #184's rows 119/119. |
| 2026-11-08 | [#276 stale values in the consolidation tier (C10)](2026-11-08-c10-stale-tier/README.md) | Before the fix the tier served superseded values on both datasets: 69 of 70 LongMemEval-S knowledge-update questions, 185 of 205 MemoryAgentBench questions, 6,122 of 7,344 corrected keys. After it, questions are 0 on both; 4 keys remain, all string collisions with another key's sentence, so the frozen rule (0) is not met on that unit as written. Summariser calls on MemoryAgentBench rise 2,472 to 26,109 (E126). |
| 2026-11-08 | [#267 stage 0: forget-safe serving (C8)](2026-11-08-derived-leak-stage0/README.md) | No arm passes the frozen rule. B (retire + re-derive), C (router) and A-excise leak 0 forgotten answers at k=all on both datasets, but each loses 7 of 431 non-sampled LoCoMo-10 answers (+1.62 points over `off`, limit +1), all 7 carried only by forgotten turns. `off`/`flag`/`retire-exclusive` reproduce 16/16 and 48/48. B costs 69-109 summariser calls per cell, A-excise 0. No default changed. |
| 2026-11-08 | [#184 4.1 default-embedder quality](2026-11-05-embedder-quality-184/README.md) | The gate reproduced gemma-300m per query on both datasets. Granite 107M Q8_0 fails the default tier on both: LongMemEval-S hybrid 0.7209 / 0.7275, HotpotQA 0.8950. MiniLM Q5_0 fails every tier, including fast (0.6681 < 0.674). EmbeddingGemma 2 is the only candidate above both HotpotQA bars (0.9375 / 0.9556; card prefixes within noise). Its LongMemEval-S, and Qwen3's, were not measured: the 8-hour rule stopped them on the shared laptop (E121). |
| 2026-11-04 | [#210 index-scale impact](2026-11-04-index-scale-impact/README.md) | The #200 bug relabelled 9.57 % of stored LongMemEval-S memories as near duplicates; before #88 the harness then read the wrong turn, and gold in context changed on 19 of 119 replayed questions (oracle split 23 of 119). The recall floor changed nothing. E112 and E115 listed for re-run; E113 and the MemoryAgentBench rows undetermined (E120). |
| 2026-11-04 | [W3.8 gold survival under each profile's decay](2026-11-04-w3.8-gold-survival/README.md) | Every profile runs the built-in lifecycle. Gold surviving at question time: episodic 36.16 % on LongMemEval-S and 5.38 % on LoCoMo-10; workflow 95.20 % and 49.51 %; the nine timeless types 100 %. Episodic and workflow are nulls; their default decay is now off, opt-in through `withReferenceDecay()` (E119). |
| 2026-11-01 | [W1.3 LoCoMo-10, two scorers](2026-11-01-w1.3-locomo-judged/README.md) | Mem0-judge accuracy 74.87 ± 0.34 on categories 1–4 (n=3) against a floor of 25.78; LoCoMo F1 46.15 ± 0.25 against 19.21; k=10 arm 66.90 / 48.33; open-domain is the weak category (F1 below the floor), adversarial 63.0 under LoCoMo's rule (E113). |
| 2026-11-01 | [W1.2 LongMemEval-S judged accuracy](2026-11-01-w1.2-longmemeval-judged/README.md) | First judged number under the benchmark's own protocol and judge: 68.07 ± 0.42 (n=3) against a no-memory floor of 5.80; per type from 94.8 (single-session-user) down to 38.9 (preference); multi-session 52.6 and temporal 63.9 are where to work (E112). Two server defects found on the way (#64, #65). |
| 2026-11-01 | [W0.1 embedder re-qualification](2026-10-31-w0.1-embedder-requal/README.md) | E8 reproduces exactly on the current libraries (semantic 0.744/0.715, lexical 0.623/0.642, hybrid 0.774/0.771); fresh gemma vectors byte-identical to September for 19,906 shared texts (E111). |
| 2026-10-31 | [W0 re-baseline on the current libraries](2026-10-31-w0-rebaseline/README.md) | Conflict-resolution headline cell on vectors 0.1.32 / models 0.5.9 / modeljars 0.1.73: 62.79 ± 2.25 (n=3) vs 63.79 ± 0.69 in September; same code old pins 64.62, frozen campaign commit today 60.75. No resolvable library effect (E110). Reader alias unpinned — open. |
| 2026-09-06 | [Small-model runtime composition](2026-09-06-runtime-composition/README.md) | Qwen alone passed 5/5 with and without constrained tool decoding. Qwen + Needle fell to 2/5; independent session metrics showed that no KV state crossed model identities. Stop before composite packaging. |
| 2026-09-02 | [LongMemEval-S full set, sharded](2026-09-02-longmemeval-full/README.md) | Hybrid confirmed on conversation (+0.047 recall); k=1 confirmed at ~500 candidates (+0.062 MRR over k=60); recency decay does nothing; over-fetch flips sign vs QA sets; embeddings bit-deterministic across machines. 4-box fleet EUR 2.35, deleted after verification. |
| 2026-09-02 | [Retrieval ablations on published datasets](2026-09-01-retrieval-ablation-vps/README.md) | **Rank-fusion k changed 60 → 1** — better or equal on both metrics on all three datasets, worse on none. Hybrid retrieval kept: MuSiQue alone said to delete it, the other two datasets said the opposite. Floor, over-fetch and diversity not decidable; unchanged. |
| 2026-09-01 | [Retrieval floor and function-word sweep](2026-09-01-retrieval-floor-sweep.md) | Similarity floor alone never prevents a false answer; combined with stop-word removal at floor ≥0.20 it reaches zero false answers at full recall. No defaults changed — corpus too small. **Superseded 2026-09-02:** that corpus was written by the same hand as the system, so its numbers are circular; it is now a smoke test only, and defaults come from published datasets. |

## What is here and what is not

These are **knob-tuning sweeps on small hand-labelled corpora**, run in-process and deterministically
so a retrieval change can be checked in seconds. They are not comparable to published numbers from
other systems and must never be presented as if they were.

Comparable results come from running MemoryAgentBench through its own harness against a server
adapter, which is a separate exercise with its own evidence.


## Lab logs

`EVIDENCE.md` is the register: one row, one claim, one provenance. `lab-logs/` is the narrative —
what was run in what order, what was predicted before the number arrived, what had to be retracted,
and which method failures were hit. A register says what we believe; a log says how we got there
and where the reasoning was weak. Start with `lab-logs/2026-09-06.md`.
