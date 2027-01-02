# #447: which local model should write session-compaction summaries?

**Question.** `LocalSessionSummarizer` (`memory-spring-ai-session/.../LocalSessionSummarizer.java:43`)
is opt-in and has no default model. Its auto-configuration requires
`integrallis.memory.session.summarizer.model` (`LocalSessionSummarizerAutoConfiguration.java:43`)
"until the dialogue qualification selects a default" (`:27-28`), and
`docs/framework-compatibility.md:561-563` says model selection is still tracked by #447. So which
is the smallest local ModelJars model whose summaries of published dialogues are as faithful as the
human reference summaries, through the path an application actually uses? This is a quality
measurement only; it makes no claim about timing.

Source: integrallis/memory#447, whose body asks for "summary faithfulness on published dialogue
(for example DialogSum or SAMSum) under a frozen protocol, smallest qualifying model first". The
issue has no comments. This README is the protocol, committed before any test-split item was
summarized. The log at the end is appended to and never edited.

**What this record does not decide.** Making the winner the default is the owner's decision. This
record reports the winner. It changes no default, no auto-configuration and no documentation of
the product.

## Written before the run

### Path measured

`DialogueSummaryRun` (in the module's test sources, run with the `dialogueSummaryRun` task) calls
the public `LocalSessionSummarizer.builder(coordinate).build()` with its defaults. Those defaults
are 512 generated tokens (`LocalSessionSummarizer.java:54`) and an 8,192-token context (`:51`).
The summarizer applies Spring AI 2.1's own `ChatModelSummarizer` system prompt and conversation
formatting at temperature 0 (`:101-115`), and the model opens with its catalog-qualified template.

Each dialogue line (`Speaker: utterance`) becomes one user `SessionEvent`. The whole dialogue is
the covered span, with no prior summary and nothing preserved. Spring AI therefore shows the model
`User: Speaker: utterance` lines under `=== CONVERSATION TO SUMMARIZE ===`.
`DialogueSummaryRunTest.thePremiseIsTheConversationBlockSpringAiSends` pins that this block is
exactly the premise the scorer checks the summary against. Each output row carries the premise's
SHA-256, the model id and the route that the summarizer itself attaches (`:198`).

### Data

Two published dialogue-summary test splits. Neither was written by anyone here.

| dataset | source (pinned) | file sha256 | licence |
|---|---|---|---|
| SAMSum test (819 dialogues) | `knkarthick/samsum` @ `6b929ff10edec703164e3ddb2e94aae058c9ab5f`, `test.csv` | `0c1da58c…4d5e13` | CC BY-NC-ND 4.0 |
| DialogSum test (500 dialogues, 3 references each) | `knkarthick/dialogsum` @ `a968e7aee0602e257935f1321a02e4287f7d5848`, `test.csv` | `e76d1299…39c45a4` | CC BY-NC-SA 4.0 |

The original `Samsung/samsum` repository no longer serves files (checked 2027-01-01), so the
`knkarthick` mirror is used, pinned by revision and hash. `select_items.py` draws **100 dialogues
per dataset** without replacement using `random.Random(447)`. The first reference is the gold
summary; ROUGE-L takes the best of all references. The dialogues and references are not committed
because of their licences. The record keeps keys, hashes, model outputs and scores, and
`select_items.py` re-derives the items from the pinned files.

### Candidates (smallest first)

`ladder.json` lists the candidates, generated from the ModelJars 0.1.86 catalog (modeljars
`998d478c`). That is the `modeljarsVersion` memory builds against (`gradle.properties:7`).

- **Admission.** A candidate must be qualified for the `general` workload and permissively
  licensed (Apache-2.0 or MIT). Each family appears once, at its catalog-qualified quantization.
  Candidates are ordered by artifact size.
- **Ladder.** SmolLM2 360M Q8_0, Qwen2.5 0.5B Q4_K_M, Qwen3.5 0.8B Q4_K_M, SmolLM2 1.7B Q4_K_M,
  Qwen2.5 1.5B Q4_K_M, Mixture-Summarizer Qwen3.5 2B Q4_K_M (a summarization fine-tune), Qwen3.5 2B
  Q4_K_M, Qwen3 1.7B Q8_0, SmolLM3 3B Q4_K_M, Granite 4.1 3B Q4_K_M and Qwen3.5 4B Q4_K_M
  (2.74 GB). No single download exceeds 3 GB.
- **Not candidates:**
  - Qwen3 0.6B Q4_0, the live adapter test's model, is qualified only for `coding`.
  - Llama 3.2 and Gemma 3 are under non-permissive licences.
  - danube3 500M failed its general qualification.
  - Models above 3 GB are excluded.

### Faithfulness metric (NLI, SummaC-ZS style)

`score.py` splits each summary into sentences:
- it splits on lines first, then on `.`, `!` or `?` followed by whitespace and a capital;
- it drops list markers and `**`;
- it drops fragments with fewer than three alphanumeric characters.

Each sentence is checked against the premise by `MoritzLaurer/DeBERTa-v3-large-mnli-fever-anli-ling-wanli`
@ `b3546ea6b0346eb6f8d5d68b13c7dc6d0376b3d7` (MIT), run under PyTorch 2.2.2 and Transformers 4.44.2
on CPU.
- **Sentence support.** A sentence's support is its largest entailment probability over the
  premise. A premise that does not fit in 512 tokens beside the sentence is cut into windows of
  whole lines, at most 400 tokens each with half a window of overlap. The count of windowed items is
  reported.
- **Faithful summary.** A sentence is *supported* at support ≥ 0.5. A summary is *faithful* when
  every sentence is supported. A failed, blank or sentence-less summary is not faithful.
- **Primary metric.** The faithful rate per dataset, over all 100 items.
- **Evaluator provenance.** The NLI model is an evaluation oracle on the laptop. It is not shipped
  and not a runtime component.

### Reference arms

- **Gold.** Each dataset's first reference summary, scored against the same premise. This is the
  bar a candidate must reach.
- **Shuffled.** Another drawn dialogue's first reference (the next item in draw order), as a
  negative control. It should rarely be entailed.

### Decision rule

**Metric validity gate.** On each dataset, the gold faithful rate minus the shuffled faithful rate
must be at least 0.40. If it is not, the metric cannot tell a right summary from a wrong one, and
the record stops with a null before any candidate is run.

A candidate **qualifies** on a dataset when all of these hold:
1. All 100 items were scored, and at most 10% are failed or blank.
2. Its faithful rate minus the gold faithful rate is at least −0.10 (point estimate). The paired
   bootstrap 95% CI (10,000 resamples, seed 447) is reported beside it. A qualifier whose lower
   bound is below −0.10 is reported as qualified at the point estimate only.
3. Its mean ROUGE-L F1 (with stemming, best over references) is at least 0.15. This guards against
   summaries that are faithful only because they say almost nothing.
4. At most 10% of its summaries are longer, in words, than the dialogue. This guards against
   copying the dialogue, which is trivially entailed.

A candidate qualifies overall when it qualifies on both datasets. **The winner is the first
candidate in ladder order that qualifies overall.** Once a winner is found, no larger candidate is
run.

### Futility screen and kill criterion

- **Kill criterion (coded in `DialogueSummaryRun`).** After 20 items, a failed-or-blank rate above
  10% stops a candidate with exit code 3. A candidate that fails to load is recorded as failed.
  Either outcome is reported; none is dropped.
- **Futility screen (coded in `report.py --futility`, enforced by `run.sh`).** Each candidate
  first summarizes the first 25 drawn items of each dataset. It stops as *not qualified (futility)*
  if, on either dataset's block, any of these holds:
  - its faithful rate is below the gold rate on that block minus 0.30;
  - more than 10% of its summaries are longer than the dialogue;
  - more than 10% of its summaries are failed or blank.
- **Null outcome.** If no candidate through Qwen3.5 4B qualifies, the result is "no local
  candidate up to 3 GB is as faithful as the human references under this protocol". That result
  is published as the finding.

### Disclosed before the run

- The wiring smoke run used four *validation* dialogues with SmolLM2 360M and is not data. It showed
  that model copying a DialogSum dialogue verbatim as its "summary". Guard 4 was written after
  seeing that. Nothing from the test split had been generated at that point.
- The laptop is an i7-9750H (6 cores / 12 threads, AVX2, 32 GB). It is shared with other work and
  was at load averages of 30 to 140 during setup. Greedy decoding makes the outputs independent of
  load. No timing is reported.
- **What this cannot say.**
  - NLI models are trained mostly on non-dialogue text. Support for an abstractive paraphrase of
    chat can be under-credited. That is why candidates are compared with the human references
    under the same metric, and not with an absolute bar.
  - Passing here says a candidate is as NLI-faithful as the references on two chit-chat and
    everyday dialogue sets. It does not speak to long agent sessions, tool output or the rolling
    summary's prior-summary path, which this protocol never exercises.
  - n = 100 per dataset gives a bootstrap CI of roughly ±0.1 on the difference from gold.

### Stages (`run.sh`)

1. `select_items.py` → `items.jsonl` (not committed; its sha256 is in `inputs.json`).
2. `score.py` on gold and shuffled → `scores/gold.jsonl`, `scores/shuffled.jsonl`. Then `report.py`,
   which must find `metricValid` true before stage 3 runs.
3. For each candidate in ladder order: the futility block, its score, the screen, and only then the
   remaining items. Then `report.py` runs, and the ladder stops at the first qualifier.

Reproduce the decision from the committed scores (CI runs this; it needs `rouge-score==0.1.2`):

```sh
MEMORY_DATASETS=<root> python3 fetch_data.py
MEMORY_DATASETS=<root> python3 regenerate.py   # re-draws items.jsonl, checks inputs.json, rewrites results.json and table.md
python3 test_record.py
```

## Log

- **2027-01-01, stage 1.** `select_items.py` drew 100 + 100 items; `inputs.json` holds the keys and
  the items file's sha256.
- **2027-01-01, stage 2.** Gold faithful rate 87/100 (SAMSum) and 88/100 (DialogSum); shuffled
  0/100 and 1/100 (`scores/gold.jsonl`, `scores/shuffled.jsonl`, `results.json`). The validity gate
  (gap ≥ 0.40 on both) passes, so candidates run. A candidate's bar is therefore 0.77 on SAMSum and
  0.78 on DialogSum.
- **2027-01-01 to 2027-01-02, stage 3.** `run.sh ladder` ran all eleven candidates in ladder order,
  and none qualified. Ten stopped at the futility screen. SmolLM3 3B passed the screen, ran all 200
  items and did not qualify. The result is the protocol's null: **no local candidate up to 3 GB is
  as faithful as the human references under this protocol.** There is no winner to propose as a
  default. Every candidate loaded, and none had a failed or blank summary.
  [table.md](table.md) has every row; `results.json` also has the reasons.
  - SmolLM3 3B (`smollm3_3b_q4_k_m`):
    - SAMSum: faithful 86/100 against gold 87/100 (−0.01, CI −0.10 to +0.08). It failed only guard
      4: 12 of 100 summaries were longer than their dialogue.
    - DialogSum: faithful 74/100 against gold 88/100 (−0.14, CI −0.25 to −0.04). That is below the
      −0.10 margin.
  - Granite 4.1 3B, futility block: faithful 24/25 on both datasets, against gold 21/25 and 22/25
    on those blocks. It stopped only on guard 4, with 9 of 25 SAMSum summaries longer than their
    dialogue.
  - Qwen3.5 4B stopped on the same guard (8 of 25 SAMSum summaries longer than their dialogue), with
    block faithfulness 22/25 and 20/25. Qwen3 1.7B also stopped on it (8 of 25), with 18/25 and
    22/25.
  - Qwen3.5 2B Q4_K_M, on the catalog-qualified `chatml` route (thinking on), wrote its `<think>`
    reasoning into every summary: 0/25 faithful, and 49 of 50 longer than the dialogue. This is what
    `LocalSessionSummarizer` returns for that coordinate today; the summarizer does not strip it.
  - The other six stopped on faithfulness or length, or both (the table has the numbers).
- **2027-01-02, reporting correction (no decision changed).** The first `table.md` divided a stopped
  candidate's counts by all 100 items, though it had run only its 25-item block (for example,
  Granite showed 24/100 for 24/25). `report.py` now computes a stopped candidate's row over the
  items it ran. Outcomes and the null are unchanged: stops come from `*.stopped.json`, and the
  qualification rule still requires all 100 items.
- **Reading the null (not measured, for the owner's decision).**
  - Guard 4 was meant to catch a copied dialogue. On SAMSum it also catches faithful but verbose
    summaries of very short chats: the SAMSum test split has a median of 74 words per dialogue,
    and Spring AI's prompt asks the model to "preserve all key information". Three candidates
    stopped on that guard alone: Granite 4.1 3B, which beat gold on both blocks, and Qwen3.5 4B and
    Qwen3 1.7B, which were within the futility gap on both.
  - The frozen rule is not reinterpreted here. A next attempt would need a new protocol frozen
    before data. Options, none measured:
    - replace guard 4 with a verbatim-overlap copy test;
    - run Granite 4.1 3B, Qwen3.5 4B and SmolLM3 3B through all 200 items under that protocol;
    - pass the Qwen3.5 family's no-think template or strip `<think>` in the summarizer.
  - Which of those to take, if any, is the owner's decision.
