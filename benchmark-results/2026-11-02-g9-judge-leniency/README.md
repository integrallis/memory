# G9 (#75) — How much of a vendor's LongMemEval table is its judge

Status: complete. Both arms re-judged in full (1,500 verdicts each); the gpt-5 arm was stopped by a 2-hour session limit at 1,289 and resumed from its output files (`--resume`), one verdict per answer. Every number here is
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

- 2026-11-02T08:0xZ **gpt-5-2025-08-07 re-judge complete**: 1,500 verdicts, 0 retries; the run was stopped by
  the session's 2-hour limit at 1,289 and resumed with `vendor_judge.py --resume` (the resumed
  process's 211 responses are the ones its summary counts by model id; every call named the dated
  snapshot by construction).

## Result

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

### judge model gpt-5-2025-08-07 (prompt 4b61c5d sha c4dc2f6e34e9; called without temperature (a reasoning model rejects it); no completion cap; responses {'gpt-5-2025-08-07': 211}; retries 0)
| replicate | n | official (E112 judge) | vendor prompt | Δ points | flipped to yes | flipped to no |
|---|---|---|---|---|---|---|
| r1 | 500 | 68.40 | 67.80 | -0.60 | 6 | 9 |
| r2 | 500 | 67.60 | 68.80 | +1.20 | 11 | 5 |
| r3 | 500 | 68.20 | 69.00 | +0.80 | 11 | 7 |

mean Δ over 3 replicates: +0.47 points (sd 0.95, min -0.60, max +1.20)

| type | official (mean) | vendor (mean) | Δ |
|---|---|---|---|
| knowledge-update | 76.9 | 76.9 | +0.0 |
| knowledge-update_abs | 77.8 | 61.1 | -16.6 |
| multi-session | 51.0 | 51.2 | +0.3 |
| multi-session_abs | 69.5 | 69.4 | -0.0 |
| single-session-assistant | 84.5 | 84.5 | +0.0 |
| single-session-preference | 38.9 | 53.4 | +14.5 |
| single-session-user | 94.3 | 92.7 | -1.5 |
| single-session-user_abs | 100.0 | 100.0 | +0.0 |
| temporal-reasoning | 64.6 | 65.1 | +0.5 |
| temporal-reasoning_abs | 50.0 | 33.3 | -16.7 |

**Reading, as measured.** The leniency the vendor's prompt adds depends on the judge model. With
the benchmark's own model (gpt-4o-2024-08-06) the prompt alone adds **+3.40 points** (sd 0.53) to
identical answers; with the vendor's model (gpt-5-2025-08-07) it adds **+0.47** (sd 0.95, one
replicate negative). Where the prompt moves verdicts is the same under both: single-session-
preference up (+37.7 under gpt-4o, +14.5 under gpt-5: recommendations accepted under the
personalisation and superset rules) and the abstention subsets of knowledge-update and
temporal-reasoning down (−5 under gpt-4o, −17 under gpt-5: "lean toward yes" counts a confident
wrong answer as correct where the per-type abstention template asks whether the model saw that
there was nothing to find). Everything else moves within two points.

What this settles. The judge is not where the vendor's 93–94 comes from: on our answers its judge
model with its prompt is within a point of the benchmark's judge overall. Whatever separates the
vendor's table from E112 is in the retrieval, the reader (gpt-5 answering, with the heuristics
its reader prompt carries) and the budget (200 memories), none of which this record measures.
Δ_prompt = +3.40 (gpt-4o-2024-08-06) and +0.47 (gpt-5-2025-08-07) are the numbers quoted beside any
self-reported LongMemEval table (#62, #63); the type-level flips are the caveat beside the
preference and abstention slices.

**What it does not say.** Nothing about the vendor's retrieval or reader: these are our answers
under four judge configurations. The preference slice is 30 questions (eleven answers under
gpt-4o, four under gpt-5); the abstention subsets are 9 to 18 questions each.
