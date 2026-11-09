# G1 (#67) — The retrieval unit: one memory per session, under E112's protocol

Status: protocol frozen; harness committed; **not measured** (the only attempt failed on 2026-11-03
and spend then stopped; see Log). This record reports no number; `regenerate.sh` re-derives the
record of the failed attempt from `raw/` (see Regeneration).

**Why.** W1.4 (E114) measured the one calibrated gap on LongMemEval-S: MemPalace raw, a 22M
MiniLM over one document per session, scores 71.60 ± 0.80 at five sessions (13,568 reader tokens)
and 70.53 ± 1.15 at ten (25,952 tokens) against our 68.07 ± 0.42 at fifty turns (25,502 tokens),
and the per-type profile put the difference in the retrieval unit: whole sessions carry the
assistant's side and the surroundings (assistant-side +10.1, preference +14.4, multi-session +7.5),
isolated turns expanded to one round do not. This arm changes exactly that one thing in our
deployable configuration: the unit is the session.

**Question.** Under E112's protocol (reader, prompt, judge, floor, gemma hybrid retrieval, no
extraction), what judged accuracy does our pipeline reach when one memory is one session (user
turns joined) and a hit is read whole, at five and at ten sessions — the two budgets W1.4 measured
the leader at?

**Hypothesis (believed, to be measured).** At k=5 sessions, within the leader's interval: the unit
was the difference, and our embedder is the stronger model. The per-type shape should follow the
leader's (assistant-side and preference up, single-session-user down from 94.8). If it does not
close the gap, the embedder's handling of long session documents is the next suspect, not the unit.

**Decision rule, written before the run.**
- Two arms, n=3 each, one jar: `lme-s-session-k5` (budget ≈ 13.6k tokens, W1.4's k=5 row) and
  `lme-s-session-k10` (≈ 26k, W1.4's k=10 row and E112's budget); cutoffs 5 and 10 read from each
  retrieval; the sufficiency judge beside the answer judge; the cost columns beside accuracy.
- Compared only with W1.4's rows at the same budget (`summarize_replicates.py --budget-matched`)
  and with E112, per type.
- **Catch up**: our interval overlaps the leader's at the same budget. **Surpass**: our lower bound
  above the leader's upper bound at ≤ 13,568 tokens (73.59 at k=5), with single-session-assistant
  ≥ 94.6, preference ≥ 53.3 and multi-session ≥ 60.2 while single-session-user stays ≥ 94.8 (the
  catch-up plan's §5 criterion).
- The deployable default changes to the session unit only on the surpass criterion at k=5, or on
  catch-up at both budgets with no type down outside its interval; otherwise the turn unit stays
  and the E-row says the answer is budget-dependent or negative.
- Kill criterion: `store_failures` above 0 (a joined session must never be refused: #65), a
  `/config` differing from the arm's `require` block, or a dataset digest mismatch.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| unit | `--index-unit session`: the session's user turns joined by newlines, one record, `sessionId` and `occurredAt` as before; a hit reads the whole session (the benchmark's flat-session branch) | `run_longmemeval.py session_text`, `history_string` |
| everything else | E112's arm (`lme-s-judged.json`): user turns, hybrid, gemma, facts off, graph hops 0, `cot` prompt, json history, reader `gpt-4o-mini-2024-07-18`, judge `gpt-4o-2024-08-06` | committed |
| budgets | k=5 and k=10 sessions; cutoffs 5,10 from one retrieval; tokens printed by the cost columns | arms |
| comparison rows | W1.4 k=5 71.60 ± 0.80 [69.61, 73.59] @ 13,568 tok; k=10 70.53 ± 1.15 [67.66, 73.40] @ 25,952 tok; E112 68.07 ± 0.42 [67.04, 69.10] @ 25,502 tok | E114, E112 |
| replicates | n=3 per arm, `replicates.sh`, one cpx62; the jar must carry #65 (long texts stored) | W0.2 |

## Log

- 2026-11-02 harness: `--index-unit turn|session` (`session_text`, a session key read whole in
  `history_string`, `hit_keys` carries it), arms `lme-s-session-k{5,10}`, `check_cutoffs.py` extended.

- 2026-11-03T00:22–00:58Z **attempt failed, not measured.** Both arms ran on the queue box on the
  integration jar (`run/67-with-65`, commit `2a37d06`, mapped in
  `docs/history/2026-11-02-rewrite-map.tsv`). The OpenAI account ran out of credits at about
  00:46Z ("You have no credits remaining", HTTP 429): k=5 r1 reached question 260 and recorded 240
  failed questions (kept out of the mean by `summarize_replicates.py` as damaged); k=5 r2–r3 and
  k=10 r1–r3 failed at their first hosted call. The summaries average over **0** valid replicates
  and no number from this attempt is quoted. Raw logs and summaries are kept in
  `raw/attempt-2026-11-03/` as the record of the failure. The owner then stopped all spend; the
  arm is not re-run. `replicates.sh` now writes `damaged (N questions failed)` into the manifest
  for such a run instead of `ok`.

## Regeneration (#303)

**Not measured.** `replicates-k5.json` and `replicates-k10.json` were never written, not lost: they
are the manifests of the n=3 runs above, and those runs never happened (the only attempt failed, see
Log; git history holds no version of either file). This record therefore reports no number, and
there is nothing for `regenerate.sh` to derive one from. When neither manifest is present,
`regenerate.sh` says so and re-derives the record of the failure instead: the attempt's summaries in
`raw/attempt-2026-11-03/k5/` and `k10/` from their own manifests (0 valid replicates in each).
Those were regenerated on 2026-11-09 for the fields `summarize_replicates.py` gained since
(`judge_protocol`, `judge_deviation`, `judge_configured`, #318); nothing else in them changed.
`benchmark-results/regenerate_records.py --check` runs this in CI and lists the record as not
measured.
