# G9 (#75) — How much of a vendor's LongMemEval table is its judge

Status: protocol frozen; runs pending (this record is updated when they land). Every number here is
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
