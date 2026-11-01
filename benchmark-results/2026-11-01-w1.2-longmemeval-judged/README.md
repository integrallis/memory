# W1.2 — LongMemEval-S judged accuracy, with the no-memory floor

Status: protocol frozen before the cell is run; smoke and throughput probe done (see Log). The cell
itself has not run yet; nothing below is a result.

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
