# W1.3 — LoCoMo-10, scored by its own F1 and by the Mem0 paper's judge, with the no-memory floor

Status: complete. Protocol frozen before the cell ran (below, unchanged); three replicates of the k=50
arm, three of the k=10 arm and the floor measured 2026-11-01; evidence in `raw/`; every number in the
Result section is re-derived by `regenerate.sh` from those files.

**Question.** What does this library score on LoCoMo, the second conversational benchmark the leaders
quote (self-reported 92–94 under judges of their choosing), under the benchmark's own reading prompt,
with (a) the benchmark's own F1 and (b) the LLM judge the field's "J" numbers descend from — and how
much of that is memory rather than the reader? Per category, because the field's own ablations win and
lose on different ones; temporal and adversarial separately.

**Hypothesis (believed, to be measured).** Single-hop is near the ceiling and temporal is the weak
category, as it is for every system in the LoCoMo paper (read, not reproduced: "time reasoning and
open-domain knowledge questions are the most challenging"). Adversarial will be weak under LoCoMo's
rule because our reader is told to answer from the context, not to abstain.

**Decision rule, written before the run.**
- The cell is **Mem0-judge accuracy over categories 1–4** (1,540 questions) with its 95% t-interval at
  n=3 fresh-server replicates, reported beside the floor and the margin, per category. LoCoMo F1 (all
  five categories, 1,986 questions) is reported beside it as the benchmark's own metric; the two are
  never averaged or mixed.
- A category whose margin over the floor is inside the replicate interval is "no measured memory
  contribution on this category".
- Numbers are labelled by scorer and judge model wherever they appear; neither is comparable to the
  vendors' 2026 README numbers, which use a different, rule-based judge (`memory-benchmarks`, see
  `locomo_upstream/PROVENANCE.md`).

**Kill criterion.** The smoke cross-checks `locomo_scoring.py` against the clone's own
`evaluation.py` functions on every scored prediction: any difference kills the harness. A replicate
with failed questions is DAMAGED and kept out of the mean. Judge responses that are not parseable
JSON are counted WRONG and their count reported; more than 1 % of them kills the replicate.

## Protocol (frozen)

Read from the code at the commits in `memory-bench/harness/locomo_upstream/PROVENANCE.md`; the prompt
strings and rules are generated into `locomo_protocol.json` and verified by `locomo_protocol.py check`.
LoCoMo is CC BY-NC 4.0: its code and data are not in this repository.

| element | value | source |
|---|---|---|
| dataset | `locomo10.json`, sha256 `79fa87e9…`, 10 conversations, 5,882 turns, 1,986 questions: single-hop 841, multi-hop 282, temporal 321, open-domain 96, adversarial 446 | snap-research/locomo @ 3eb6f2c5 |
| memory unit | one memory per dialog turn, both speakers, `Speaker said, "text"` + ` and shared <caption>`, `occurredAt` = session date_time, fresh scope per conversation | `gpt_utils.py prepare_for_rag` (dialog database) |
| server | deployable defaults: hybrid RRF k=1, recency 0.80, over-fetch ×4, gemma-300m, `facts=false`, `graphHops=0` | arm `memory-bench/vps/arms/locomo-judged.json`; asserted on `/config` |
| retrieval | HYBRID, k=50 dialogs in rank order (secondary arm: k=10) | LoCoMo scripts run 5/10/25/50 |
| reading | `date_time: text` lines, then `QA_PROMPT` (short phrase, exact words; `QA_PROMPT_CAT_5` for adversarial); category 2 gets the temporal suffix; category 5 the (a)/(b) option form between 'Not mentioned in the conversation' and the entry's `adversarial_answer` (444 of 446 adversarial entries carry only that field; LoCoMo's script reads `answer` and would raise on this release), order seeded per question id (LoCoMo draws it unseeded), mapped back by `get_cat_5_answer`; 32 tokens, temperature 0 | `gpt_utils.py get_gpt_answers`; dataset inspection |
| reader | `gpt-4o-mini-2024-07-18` (LoCoMo used gpt-3.5-turbo; the Mem0 paper used gpt-4o-mini) | pinned |
| scorer 1 | LoCoMo F1: Porter-stemmed token F1; category 1 comma-split multi-answer; category 3 gold before `;`; category 5 = 1 if the prediction says "no information available"/"not mentioned" | `evaluation.py`, re-implemented in `locomo_scoring.py`, cross-checked |
| scorer 2 | Mem0 paper judge: `ACCURACY_PROMPT` verbatim, categories 1–4, gold unprocessed, `gpt-4o-mini-2024-07-18` (source says the alias), temperature 0, JSON label CORRECT | mem0 @ aae5989e `llm_judge.py`, `evals.py` |
| floor | our construction (LoCoMo has none): `CONV_START_PROMPT` naming the speakers, no conversation, then `QA_PROMPT`; both scorers | `--floor` |
| replicates | n=3 fresh servers, one jar; floor once; k=10 arm n=3 if the primary completes | W0.2 runner |

**Why no fact extraction.** As in W1.2: one hosted call per turn is not a deployable ingestion
configuration, and it would make this an extraction arm. 5,882 turns is small enough that an extraction
arm is cheap to add later as its own cell.

**What is and is not comparable.** The LoCoMo paper's own rows (F1, gpt-3.5-turbo readers, DRAGON
retriever) were read, not reproduced. The Mem0 paper's rows (J, gpt-4o-mini judge) use the same judge
prompt and judge model family as scorer 2 but their own answerers and memories; the paper also averaged
ten judge runs. The vendors' 2026 numbers use a different judge. None of them is set beside this cell
without that provenance.

## Preflight control record — cell run

Written before the box was created, in `memory-research/research/w1.3-locomo-2026-11-01-vps-log.md`
(the operational record; this directory holds the raw evidence and the summaries). In short: one
cpx62; smoke, scorer cross-check, then `locomo-judged` ×3, `locomo-floor` ×1, `locomo-judged-k10` ×3;
EUR 1.50 and USD 10 ceilings; deletion deadline 2026-11-02T01:00Z.

## Log

- 2026-11-01T18:14–18:30Z smoke (conv-26 ×15, then all of conv-30): `check_locomo_scoring.py`
  re-scored 120 rows across categories 1–5 with the clone's own `evaluation.py`: 0 differences. Found
  that 444 of 446 adversarial entries carry only `adversarial_answer`; the harness uses it for the
  (a)/(b) option (LoCoMo's own script would raise on this release).
- 2026-11-01T18:27Z cell chain launched (harness commit 360d949). The chain's judged r1 died four
  seconds in on a single 5-second health probe sent during server warm-up (harness defect; `healthy()`
  now retries for a minute); r2 and r3, the floor and the three k=10 replicates completed; a
  replacement r1 ran last under the fixed probe and is the r1 here.
- 2026-11-01T23:36Z box and firewall deleted, inventory re-audited empty. Box time ≈ 5.4 h cpx62 ≈
  EUR 1.33 against the EUR 1.50 ceiling; OpenAI not metered here (estimate ≈ USD 5 for ~24,700 calls
  on gpt-4o-mini-2024-07-18; the key's dashboard holds the figure).

## Result

Seven runs on one jar (sha256 `e293a877…`), one box type, one protocol: three replicates of the k=50
arm, three of the k=10 arm, the floor once. Two scorers on the same answers. **Read every judged
number with its floor: the reader alone, under the start prompt and no conversation, is judged
correct on 25.78 of the 1,540 category 1–4 questions** — the Mem0 judge is instructed to be generous,
and a short plausible phrase about a named speaker is often enough.

| | Mem0-judge accuracy (cats 1–4, 1,540 q) | task-averaged | LoCoMo F1 (all 5 cats, 1,986 q) |
|---|---|---|---|
| judged k=50, r1 / r2 / r3 | 75.00 / 74.48 / 75.13 | 66.99 / 65.27 / 66.85 | 46.40 / 46.16 / 45.90 |
| **judged k=50, n=3** | **74.87 ± 0.34**, 95% t-interval [74.02, 75.72] | 66.37 ± 0.96 | **46.15 ± 0.25** |
| judged k=10, n=3 | 66.90 ± 0.48 | 57.98 ± 0.58 | 48.33 ± 0.05 |
| floor, n=1 | 25.78 | 24.98 | 19.21 |
| margin, k=50 over floor | **+49.1** | +41.4 | +26.9 |

Per category (means over the three replicates with sample sd; floor from one run; the Mem0 protocol
skips the adversarial category, whose LoCoMo-rule score is in the F1 columns):

| category | n | judge k=50 | judge k=10 | judge floor | margin k=50 | F1 k=50 | F1 k=10 | F1 floor |
|---|---|---|---|---|---|---|---|---|
| single-hop | 841 | 83.83 ± 0.43 | 76.77 ± 0.30 | 31.75 | +52.1 | 50.46 ± 0.13 | 50.30 ± 0.13 | 15.91 |
| multi-hop | 282 | 67.97 ± 0.54 | 53.19 ± 0.35 | 23.40 | +44.6 | 28.76 ± 0.71 | 24.29 ± 0.38 | 12.25 |
| temporal | 321 | 65.42 ± 1.65 | 61.06 ± 1.25 | 9.35 | +56.1 | 35.05 ± 0.50 | 36.06 ± 0.25 | 5.54 |
| open-domain | 96 | 48.26 ± 2.17 | 40.28 ± 0.60 | 35.42 | +12.8 | 18.35 ± 0.81 | 14.50 ± 0.21 | 23.38 |
| adversarial | 446 | — | — | — | — | 63.00 ± 0.67 | 75.93 ± 0.13 | 38.79 |

**Decision rule applied.** Single-hop, multi-hop and temporal margins over the floor are far outside
the replicate interval (the arm's overall half-width is ±0.85). Open-domain's margin (+12.8) is also
outside its own category's interval (±5.4 at sd 2.17), so it counts as a measured contribution, but it
is the smallest by far, and under LoCoMo's F1 the retrieval arm is **below the floor** on open-domain
(18.35 vs 23.38). That is the benchmark paper's own observation about RAG ("introducing improper
context from inaccurate retrieval can lead to a decline"; read, not reproduced), measured here on our
system. Temporal is not the weak category the hypothesis predicted: at 65.42 judged it sits between
multi-hop and single-hop, and its margin over the floor is the largest.

**k=10 versus k=50.** Fewer dialogs cost 8.0 judged points overall (14.8 on multi-hop) and gained
12.9 points on adversarial under LoCoMo's rule: with less context the reader abstains more, which is
exactly what the adversarial category rewards and what the other four penalise. LoCoMo F1 is higher
at k=10 (48.33 vs 46.15) because the adversarial category is 22 % of the F1 denominator. The two
budgets are reported separately; neither is averaged into the other.

**What this number is and is not.** Scorer 2 is the Mem0 paper's judge prompt and judge model
family on our answers under LoCoMo's own reading prompt and deployable retrieval defaults with no
fact extraction. The Mem0 paper's rows used their own answerers and memories and averaged ten judge
runs; the LoCoMo paper's rows are F1 with gpt-3.5-turbo readers and a DRAGON retriever; the vendors'
2026 README numbers use a different, rule-based judge. None of them is set beside this cell. It is
also not comparable to E112 (LongMemEval judged accuracy): different benchmark, judge, floor and
reading prompt.

**Sanity, every run.** 1,986 rows, 0 failed questions, 0 transport retries, 0 unparseable judge
responses; reader served `gpt-4o-mini-2024-07-18` ×1,986 and judge ×1,540 in every run; every
question read exactly k context lines (`unmapped` 0; `mapped_by_text` ≈ 14,000 of 99,300 hits per
k=50 run — #64 bites harder on dialogue, where speaker-prefixed turns are near-duplicates of each
other); ingest 17.6–18.8 turns/s; no over-window refusals (LoCoMo's longest turn is 454 characters).

**Regenerate.** `bash regenerate.sh` rewrites `summary.md`, `summary.json`, `summary-k10/`,
`summary-floor/` and prints the two tables above from `raw/`.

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
