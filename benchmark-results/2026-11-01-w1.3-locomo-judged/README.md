# W1.3 — LoCoMo-10, scored by its own F1 and by the Mem0 paper's judge, with the no-memory floor

Status: protocol frozen before the cell runs (this section is written before any number exists).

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

(written before the box is created; see the Log)

## Log
