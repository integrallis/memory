# G9 (#75) — How much of a vendor's LongMemEval table is its judge

Status: gpt-4o-2024-08-06 re-judge complete (1,500 verdicts, 0 retries); gpt-5-2025-08-07 re-judge running (this record is updated when it lands). Every number here is
re-derived by `regenerate.sh` from `raw/`.

**Why.** mem0's published LongMemEval numbers (93.4 committed, 94.4 in its README) are judged by one
unified prompt for every question type that tells the judge it "has a tendency to say no too
quickly" and to "lean toward yes" when in doubt, under gpt-5 (`competitor-refresh-2026-11-02/
mem0-memory-benchmarks.md`). The benchmark's own protocol (E112) judges per question type under
`gpt-4o-2024-08-06`. A number under one judge says nothing about a number under the other until the
same answers have been judged by both. We have 3 × 500 committed answers (E112, three replicates)
and the vendor's prompt at a pinned commit; the gap between the two verdicts on identical answers is
the leniency the vendor's table carries, and it is the number every quotation of such a table must
carry beside it.

**Question.** On E112's committed hypotheses, what is Δ = (accuracy under the vendor prompt) −
(accuracy under the benchmark's judge), (a) with the same model `gpt-4o-2024-08-06` (prompt effect
alone) and (b) with `gpt-5-2025-08-07` (the vendor's judge model, dated), per question type?

**Hypothesis (believed, to be measured).** Δ is positive and of the order of several points: the
prompt's bias instruction and its superset/approximation rules accept answers the per-type judge
rejects, most on multi-session and knowledge-update where answers carry extra detail. The gpt-5
model may add or subtract; unknown.

**Decision rule, written before the run.**
- No new answers: the three committed `judged_lme-s-judged-r{1,2,3}.jsonl` are re-judged in full
  (1,500 verdicts per model), under `vendor_judge_prompts.json` built from the clone at `4b61c5d`
  and checked against it before the run; the vendor's verdict rule (last line yes/no after a
  thinking block) is applied as their code does.
- Reported: per replicate and per type, official accuracy, vendor accuracy, Δ, flips each way; the
  mean Δ over the three replicates with its spread, for each model.
- Nothing is adopted: our headline stays the benchmark's judge (E112). Δ is recorded in EVIDENCE and
  quoted beside any self-reported vendor table in #62/#63.
- Kill criterion: a `vendor_judge_prompts.json` that does not match the clone, or a model id that is
  not a dated snapshot, stops the run.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| answers | E112's `raw/r{1,2,3}-cpx62/judged_lme-s-judged-r*.jsonl` (500 each; official labels inside) | `benchmark-results/2026-11-01-w1.2-longmemeval-judged/` |
| questions and gold | `longmemeval_s_cleaned.json` (the E112 file) | HF release |
| vendor prompt | `memory-benchmarks` @ `4b61c5d`, `benchmarks/longmemeval/prompts.py` JUDGE_PROMPT, extracted by parsing (`vendor_judge.py build`), sha256 recorded | clone |
| verdict rule | `common/llm_client.py _parse_yes_no_judgment`: last non-empty line equal to yes/no after any thinking tag | clone |
| judge models | `gpt-4o-2024-08-06` (temperature 0, no cap); `gpt-5-2025-08-07` (no temperature, no cap) | this run |
| official judge | E112's labels as committed (per-type prompts, `gpt-4o-2024-08-06`) | E112 |

## Log
- 2026-11-02T06:25Z **gpt-4o-2024-08-06 re-judge complete**: 1,500 verdicts, 0 retries, every response from
  the dated model. Table below as `regenerate.sh` prints it. gpt-5-2025-08-07 re-judge in progress.

## Result (interim: gpt-4o-2024-08-06 complete, gpt-5-2025-08-07 pending)

### judge model gpt-4o-2024-08-06 (prompt 4b61c5d sha c4dc2f6e34e9; temperature 0, no completion cap (the prompt asks for a thinking block before the verdict); responses {'gpt-4o-2024-08-06': 1500}; retries 0)
| replicate | n | official (E112 judge) | vendor prompt | Δ points | flipped to yes | flipped to no |
|---|---|---|---|---|---|---|
| r1 | 500 | 68.40 | 71.20 | +2.80 | 20 | 6 |
| r2 | 500 | 67.60 | 71.20 | +3.60 | 20 | 2 |
| r3 | 500 | 68.20 | 72.00 | +3.80 | 24 | 5 |

mean Δ over 3 replicates: +3.40 points (sd 0.53, min +2.80, max +3.80)

| type | official (mean) | vendor (mean) | Δ |
|---|---|---|---|
| knowledge-update | 76.9 | 77.8 | +0.9 |
| knowledge-update_abs | 77.8 | 72.2 | -5.5 |
| multi-session | 51.0 | 51.8 | +0.8 |
| multi-session_abs | 69.5 | 69.5 | +0.0 |
| single-session-assistant | 84.5 | 85.1 | +0.6 |
| single-session-preference | 38.9 | 76.6 | +37.7 |
| single-session-user | 94.3 | 94.3 | +0.0 |
| single-session-user_abs | 100.0 | 100.0 | +0.0 |
| temporal-reasoning | 64.6 | 68.0 | +3.4 |
| temporal-reasoning_abs | 50.0 | 44.4 | -5.6 |

**Reading, as measured.** With the same model, the vendor's prompt alone raises the accuracy of
identical answers by **+3.40 points** (sd 0.53 over three replicates; 20–24 verdicts flip to yes and
2–6 to no per 500). The flip is not spread evenly: **single-session-preference goes from 38.9 to
76.6 (+37.7)**, which is the prompt's personalisation and superset rules accepting recommendations
the per-type judge rejects; temporal-reasoning gains +3.4; the other types move within a point, and
the abstention subsets of knowledge-update and temporal-reasoning lose five points (the "lean toward
yes" instruction counts a confident wrong answer as correct where the per-type abstention template
asks whether the model recognised that there was nothing to find). Δ is the leniency the vendor's
LongMemEval table carries on this judge model; the gpt-5 arm says what its judge model adds.

**What it does not say.** Nothing about the vendor's retrieval or reader: these are our answers under
both judges. The preference slice is 30 questions, so its +37.7 is eleven answers.
