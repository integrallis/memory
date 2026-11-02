# G12 (#78) — The oracle split: what a number measured without retrieval difficulty is worth

Status: protocol frozen; run pending (this record is updated when it lands). Every number here is
re-derived by `regenerate.sh` from `raw/`.

**Why.** agentmemory's 96.20 LongMemEval is measured on `longmemeval_oracle.json`
(`competitor-refresh-2026-11-02/agentmemory.md`): the same 500 questions as LongMemEval-S, with
only each question's evidence sessions as the haystack — 1.9 sessions and 11 user turns per
question against 244.8 in S (counted here from the pinned file). Retrieval has almost nothing to
find; the number is mostly the reader's. Setting it beside E112's 68.07 would compare two different
tasks. This control measures our own pipeline on the oracle split under E112's exact protocol, so
the distance between the two is the inflation any oracle-split number carries, stated once and
quoted beside every citation of such a number.

**Question.** Under E112's protocol (user turns indexed per question, hybrid k=50, rounds read by
`gpt-4o-mini-2024-07-18` with the step-by-step prompt, judged by `gpt-4o-2024-08-06`), what judged
accuracy does our deployable configuration reach on the oracle split, per type, and what is
Δ_oracle = that − 68.07?

**Hypothesis (believed, to be measured).** Well above E112, by twenty points or more: with the
evidence sessions as the whole haystack, k=50 turns covers them entirely, and what remains is
the reader's ability to answer from a few sessions. Abstention questions may go the other way
(nothing to find, but the haystack is small and on-topic).

**Decision rule, written before the run.**
- One run (n=1): this is a control, not a headline, and it is never averaged with an S result
  (`summarize_replicates.py` refuses to mix splits).
- The same jar as E112 (sha256 `e293a877…`), the same server environment, the same reader, prompt,
  judge and k; the dataset is the oracle file at the pinned revision `98d7416c24`, sha256 verified.
- Reported: judged accuracy overall, task-averaged, per type, abstention; Δ_oracle against E112's
  68.07 ± 0.42 overall and per type; store rejections.
- Nothing is adopted or claimed. Δ_oracle is recorded in EVIDENCE and quoted beside any citation
  of agentmemory's 96.2 (#62, #63).
- Kill criterion: a dataset digest mismatch, or `/config` differing from the arm's `require`
  block, stops the run.

**Deviation, stated before the run.** The run is on the dev laptop, not a bench box: the oracle
split is 5,479 user turns in total, the retrieval is deterministic for a given jar (E7: embeddings
bit-identical across machines; E111 re-qualified on the current libraries), and the judged number
depends on the reader and judge, not on the box. The box type is recorded as such.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| dataset | `longmemeval_oracle.json` @ `98d7416c24`, sha256 `821a2034d219…`, 500 questions, 30 abstention | HF `xiaowu0162/longmemeval-cleaned`, read 2026-11-02 |
| jar | `memory-server-0.0.1-SNAPSHOT.jar` sha256 `e293a8770fd3…` (E112, W1.3, W1.4) | `benchmark-results/2026-11-01-w1.2-longmemeval-judged/raw/r1-cpx62/deployed.txt` |
| server | `MEMORY_FACTS=false MEMORY_GRAPH_HOPS=0 MEMORY_EMBEDDER=gemma`; `require` facts=false graphHops=0 embedder=gemma | `lme-s-judged.json` |
| harness | `run_longmemeval.py --split oracle --retrieve-num 50 --index-roles user --reading cot --history-format json --model gpt-4o-mini-2024-07-18 --judge-model gpt-4o-2024-08-06` | `lme-oracle-control.json` |
| comparison | E112 `summary.json` (68.07 ± 0.42, per type) | committed |

## Log
