# W1.2 — LongMemEval-S judged accuracy, with the no-memory floor

Status: complete. Protocol frozen before the cell ran (below, unchanged); three replicates and the
floor measured 2026-11-01; evidence in `raw/`; every number in the Result section is re-derived by
`regenerate.sh` from those files.

**Question.** What does this library score on LongMemEval-S under the benchmark's own judge, and how
much of that is memory rather than the reader? The field's leader band is LLM-judged accuracy
(self-reported 94–96, `memory-research/research/sota-review-competitive-gaps-2026-10-30.md` §2); we have
only retrieval recall on this set (E5), which is a different quantity. Nothing of ours may be set
beside those numbers until this exists, and even then only with the provenance of each side stated.

**Hypothesis (believed, to be measured).** Hybrid retrieval over user turns with the step-by-step
reader lands well above the no-memory floor on every question type, and the per-type profile — not
the headline — says which stage to work on next: temporal-reasoning and multi-session are where the
benchmark's own baselines fall (read in arXiv 2410.10813), and where a walk or consolidation could
earn its place later.

**Decision rule, written before the run.**
- The cell is **judged accuracy (overall)** with its 95% t-interval at n=3 fresh-server replicates,
  reported beside the floor arm's judged accuracy and the margin over it, per type.
- A type whose margin over the floor is inside the replicate interval is reported as "no measured
  memory contribution on this type", not as a score.
- The number is labelled "judged accuracy, gpt-4o-2024-08-06 judge, LongMemEval protocol" wherever
  it appears and is never placed in a table with E5's recall@k or MRR.

**Kill criterion.** If the upstream `evaluate_qa.py`, run on our hypotheses, disagrees with our judge
labels on more than 1% of questions in the smoke (same model, same prompt, temperature 0), the harness
is wrong and the cell does not run. If a replicate records any failed question it is DAMAGED and kept
out of the mean (summariser rule); if two of three are damaged the cell is re-run, not reported.

## Protocol (frozen)

Everything the arm does is read from the benchmark's code at commit `9e0b455f` and recorded in
`memory-bench/harness/lme_protocol.json` (generated from `longmemeval_upstream/`, verified by
`lme_protocol.py check`).

| element | value | source |
|---|---|---|
| dataset | `longmemeval_s_cleaned.json`, sha256 `d6f21ea9…`, 500 questions, 30 abstention | HF `xiaowu0162/longmemeval-cleaned` (the README's release) |
| memory unit | one memory per **user** turn, text = content, `sessionId` = session id, `occurredAt` = session date (+ turn index seconds), fresh scope per question | `run_retrieval.py process_item_flat_index` indexes user turns only at turn granularity |
| server | deployable retrieval defaults: hybrid RRF k=1, recency 0.80, over-fetch ×4, gemma-300m in-process embedder, `facts=false`, `graphHops=0`, index `VectorCollectionIndex` | arm `memory-bench/vps/arms/lme-s-judged.json`; asserted on `/config` before each replicate |
| retrieval | HYBRID search, k=50 turns | benchmark `topk_context` default 50 (`run_generation.sh`) |
| reading | each hit expanded to its round (turn + following turn), rounds sorted by date, `### Session i` blocks in `json` history format, truncated to 128000 − 800 − 1000 tokens (o200k_base), "con" step-by-step prompt, 800 completion tokens, temperature 0 | `run_generation.py prepare_prompt` and `main` |
| reader | `gpt-4o-mini-2024-07-18` (dated; the benchmark's own gpt-4o-mini pin) | `run_generation.sh model_zoo` |
| judge | `gpt-4o-2024-08-06`, per-type prompt (abstention prompt for `_abs`), 10 tokens, temperature 0, label = "yes" in response | `evaluate_qa.py`; `print_qa_metrics.py` asserts this model |
| metrics | per-type accuracy; task-averaged (mean of six types); overall; abstention | `print_qa_metrics.py` |
| floor | same reader, same judge, the question alone under the benchmark's no-retrieval prompt (`'{}' + 'Answer step by step.'`) | `run_generation.py` `no-retrieval` branch, `--floor` |
| replicates | n=3, fresh server process each, one jar, summarised by `summarize_replicates.py` | W0.2 runner |

**Why no fact extraction.** The headline conflict-resolution arm extracts facts with a hosted call
per document. Here a document is a user turn and there are 246,750 of them; one hosted call each is
not a configuration anyone deploys for conversational ingestion, and running it would make this an
extraction arm. Extraction on conversation is a separate, later arm with its own cost line.

**What the protocol deviates from.** The benchmark's `flat-*-turn` retrievers index turns across one
question's history exactly as we do, so the comparison to its retrieval rows is like for like. Its
reported system rows (mem0, Zep, …) are self-reported under judges and budgets of their choosing and
are not comparable to this cell by anything but name; the SOTA review says so and this README repeats
it.

**Two deviations the server imposes, found while running (measured, filed, not chosen):**

- **#64** — the near-duplicate admission path writes the candidate but answers with the neighbour's
  id. The harness maps a hit back to its turn by (session id, text) when the id is unknown and counts
  it per question (`mapped_by_text`); in r1 this fired 1,875 times over 492 questions (~7.5 % of hits)
  and every question still read exactly 50 rounds. Without the fallback those rounds would have been
  silently missing from the reader's context.
- **#65** — a text longer than the embedder's 2048-token window is refused with HTTP 400 rather than
  chunked or truncated, so it is not stored. In r1, 188 of 122,407 user turns (0.15 %) across 163
  questions were refused; the harness counts them per question (`store_failures`). Checked against the
  dataset: none of the 190 user turns over 8,000 characters is a `has_answer` evidence turn, so the
  refused turns are distractors and no question lost user-side evidence. A corpus whose long turns
  carry the facts would be hurt by this; LongMemEval-S is not.

## Preflight control record — cell run

Written before the cell's second box was created, in
`memory-research/research/w1.2-longmemeval-cell-2026-11-01-vps-log.md` (the operational record; this
directory receives the raw evidence and the summary when the cell is read). In short: cpx62 runs r1
and r2, ccx33 runs r3 and the floor; EUR 4.00 and USD 15 ceilings; deletion deadline 2026-11-01T22:00Z;
correctness gate = every replicate exits 0 with 500 judged rows and 0 failures, pinned ids served on
every call, upstream judge agrees on a 50-question sample, summary n=3 of 3.

**Measured before the cell (smoke, 3 questions, cpx62): 13.3 user turns/s ingest; the benchmark's own
`evaluate_qa.py` agreed with our judge on 6 of 6 labels.** The smoke also found a server defect — the
near-duplicate admission path writes the candidate but returns the neighbour's id (#64) — which the
harness works around by mapping a hit back by (session id, text) and counts per question
(`mapped_by_text`).

## Log

- 2026-11-01: harness written (`run_longmemeval.py`), protocol generated and checked, smoke and
  throughput probe on a cpx62: `memory-research/research/w1.2-longmemeval-smoke-2026-11-01-vps-log.md`.
  The smoke found #64 (near-duplicate admission returns the neighbour's id); the harness maps hits back
  by (session id, text) and counts it.
- 2026-11-01T07:22Z cell launched (harness commit b43531c): r1 on the cpx62; r3 tried on a ccx33 and
  stopped at question 9 under the stop condition (projected 9.1 h; 2 embedder workers on 8 cores),
  output discarded, r3 queued on the cpx62 behind r1 and r2; the floor runs on the ccx33. Operational
  record: `memory-research/research/w1.2-longmemeval-cell-2026-11-01-vps-log.md`.
- 2026-11-01T08:01Z floor complete (ccx33, 500 questions): 5.80. 50-question sample re-judged by the
  benchmark's own `evaluate_qa.py`: 50 of 50 labels agree. ccx33 deleted.
- 2026-11-01T10:49Z r1: 68.40; 50-question upstream re-judge: 50 of 50 agree (kill criterion passed).
  188 of 122,407 user turns refused with HTTP 400 (embedder window, #65; none are evidence turns).
- 2026-11-01T14:09Z r2: 67.60. 2026-11-01T17:34Z r3: 68.20. cpx62 and firewall deleted 17:36Z;
  inventory re-audited empty. Box time ≈ 10.7 h cpx62 + 1 h ccx33 ≈ EUR 2.9 against the EUR 4.00
  ceiling; OpenAI not metered here (estimate ≈ USD 10; the key's dashboard holds the figure).

## Result

Three replicates on one jar (sha256 `e293a877…`, server code of commit 8db212e), one box type, one
protocol; the floor once. Judged accuracy is the fraction of the 500 questions the benchmark's judge
(`gpt-4o-2024-08-06`) labelled correct. **Read with the floor: the reader alone, under the benchmark's
own no-retrieval prompt, scores 5.80.**

| | judged accuracy | task-averaged | abstention (30) |
|---|---|---|---|
| lme-s-judged r1 / r2 / r3 | 68.40 / 67.60 / 68.20 | 69.50 / 67.61 / 68.71 | 76.67 / 70.00 / 73.33 |
| **arm, n=3** | **68.07 ± 0.42**, 95% t-interval [67.04, 69.10] | 68.61 ± 0.95 | 73.3 |
| floor, n=1 | 5.80 | 6.71 | 10.0 |
| margin over the floor | **+62.27** | +61.90 | +63.3 |

Per question type (arm = mean of three; floor = one run; margins are differences of means and carry
no interval of their own; the arm's overall half-width is ±1.03):

| question type | n | arm | floor | margin |
|---|---|---|---|---|
| single-session-user | 70 | 94.8 | 2.9 | +91.9 |
| single-session-assistant | 56 | 84.5 | 23.2 | +61.3 |
| knowledge-update | 78 | 76.9 | 2.6 | +74.4 |
| temporal-reasoning | 133 | 63.9 | 3.0 | +60.9 |
| multi-session | 133 | 52.6 | 5.3 | +47.4 |
| single-session-preference | 30 | 38.9 | 3.3 | +35.6 |
| abstention (`_abs`, within the types above) | 30 | 73.3 | 10.0 | +63.3 |

**Decision rule applied.** Every type's margin over the floor is far outside the replicate interval,
so there is a measured memory contribution on every type; none is reported as "no measured
contribution". The profile the hypothesis asked for: single-session recall is near the ceiling
(94.8 on user turns), the two multi-evidence types are where the system falls — multi-session 52.6 and
temporal-reasoning 63.9 — and preference questions (38.9) are the weakest, which a step-by-step
reader over raw rounds is not built to answer. Those three are the stages to work on next, in that
order of question count.

**What this number is and is not.** It is judged accuracy under the LongMemEval protocol with the
benchmark's own judge and reading prompt, for this library's deployable retrieval defaults with no
fact extraction, a 300M in-process embedder and k=50. It is **not** comparable to E5's recall@k or
MRR on the same set, and not comparable to the self-reported 94–96 band the SOTA review lists for
mem0, Zep and others, whose judges, readers, budgets and retrieval units are their own; a comparison
there requires re-running them under this protocol (W1.4). The benchmark paper's own rows
(arXiv 2410.10813) are for its readers and retrievers; they were read, not reproduced, and are not
set beside this number here.

**Sanity, every replicate.** 500 judged rows, 0 failed questions, 0 transport retries; reader served
`gpt-4o-mini-2024-07-18` ×500 and judge `gpt-4o-2024-08-06` ×500 (`reader_models_resolved`,
`judge_models_resolved`); every question read exactly 50 rounds; no history truncated (mean 25.5k
tokens, max 31.5k); ingest 12.1–12.8 user turns/s; `mapped_by_text` 1,875 / 1,871 / 1,877 (#64);
188 over-window turns refused in each replicate (#65, deterministic, none evidence). The benchmark's
own `evaluate_qa.py` re-judged a deterministic 50-question sample of r1 and of the floor: 100 of 100
labels agree (`raw/*/hypotheses_sample_*.eval-results-gpt-4o`).

**Regenerate.** `bash regenerate.sh` rewrites `summary.md`, `summary.json`, `summary-floor/` and
prints the margin table from `raw/`.

**Regenerated 2026-11-09 (#303).** `summarize_replicates.py` gained per-replicate fields after
these summaries were written (`dataset_revision` in #77, `split` in #78, `judge_protocol`,
`judge_deviation` and `judge_configured` in #318), so the committed `summary*.json` no longer matched
what `regenerate.sh` writes. They were regenerated and every number in them is unchanged: the only
differences are the added fields. `split` and `dataset_revision` are `null` because this record's
results files predate them and carry neither; they name the dataset by file and SHA-256 instead
(`dataset.file`, `dataset.sha256`). `judge_protocol` is `null` because the runs predate #318, and
`judge_deviation` is `false` for that reason, not because a pin was checked. The CI check
`benchmark-results/regenerate_records.py --check` now fails if this record stops regenerating to its
committed bytes.
