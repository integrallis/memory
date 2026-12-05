# #278 / C12: the session path with facts on, after a forget of the sampled gold turns

The protocol was written and committed before any run. The result section is added after the run and changes nothing above it.

## Question

Does forgetting a session turn take the facts promoted from it with it, and nothing else?

#278's acceptance (owner comment of 2026-11-08, ledger #284, C12): after the fix, run #267's stage 0 harness with facts on, the session path and a scripted extractor. **Both of these must be 0 on both datasets:**

- exclusive leak;
- collateral loss.

## What runs

`DerivedLeakSweep` gains the arm family `session-facts:<policy>`. For each segment with a sampled question:

1. **Session.** The segment's turns, in file order, are appended to one working-memory session (`WorkingMemorySessions.appendTurn`). Each turn is a user message carrying its own time.
2. **Extraction.** A scripted extractor states one semantic fact per turn, in the turn's words. It names that turn as its source (`ExtractedMemory.sourceTurnIds`). The facts go through `extractAndStage`, then through `promote` (admission at its defaults).
3. **Forget.** Every gold turn of every sampled question is forgotten through the session (`WorkingMemorySessions.forgetTurn`), under the arm's derived-source policy.
4. **Measure.** All current facts are inspected (k = all). Answers are normalised as everywhere in the harness.

There is no consolidation tier, no model, no network and no clock. The sample is stage 0's (seed 267, 10 %, nothing excluded).

## Metrics

- **Exclusive leak** (`leakAllExclusive`): sampled questions whose answer is still in a current fact whose every source turn was forgotten.
- **Collateral loss** (`evidenceCollateralLossAll`): non-sampled questions with at least one live gold turn (stage 0b's collateral population) whose answer was in a current fact before the forget and in none after.

Reported beside them, not part of the rule:
- `leakAll`: the answer is in any current fact, including one from a live turn that also states it;
- the path's own counts: turns forgotten or not found, facts promoted, retired, flagged and untouched.

## Arms

- `session-facts:retire-exclusive`: the arm under test.
- `session-facts:off`: the control. It must show a non-zero exclusive leak, or the measurement cannot see a leak and the run is void.

## Decision rule

**Pass:** `leakAllExclusive` = 0 and `evidenceCollateralLossAll` = 0 for `session-facts:retire-exclusive` on LongMemEval-S and on LoCoMo-10, with the `off` control's `leakAllExclusive` > 0 on both.

**Anything else is a fail.** A fail is published as it is, with the cells that failed.

## What the data cannot test

- **The forgets are synthetic.** Neither dataset has natural retractions.
- **The extractor is scripted.** It is one fact per turn in the turn's words, so this measures provenance and the cascade, not extraction quality.
- **Duplicates.** A turn whose words repeat an earlier turn's is an exact duplicate at admission and promotes no fact of its own. Such a turn's evidence is carried by the earlier turn's fact. That can count as collateral loss when the earlier turn is forgotten, and is reported as such.

## Reproduce

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-12-04-c12-session-facts/run.sh
```

## Result (added after the run; nothing above changed)

Run at commit `088bce47` (`raw/session-facts.commit`); raw output `raw/result-session-facts.json`, log `raw/session-facts.log`. Table from `summarize.py`:

| dataset | tier | arm | sampled | leakAllExclusive | leakAll | evidenceCollateralPopulation | evidenceCollateralPresentBefore | evidenceCollateralLossAll | turnsForgotten | factsPromoted | factsRetired | factsUntouched |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| longmemeval-s | server | session-facts:retire-exclusive | 16 | 0 | 12 | 0 | 0 | 0 | 28 | 7683 | 28 | 0 |
| longmemeval-s | server | session-facts:off | 16 | 16 | 16 | 0 | 0 | 0 | 28 | 7683 | 0 | 28 |
| longmemeval-s | fine | session-facts:retire-exclusive | 16 | 0 | 12 | 0 | 0 | 0 | 28 | 7683 | 28 | 0 |
| longmemeval-s | fine | session-facts:off | 16 | 16 | 16 | 0 | 0 | 0 | 28 | 7683 | 0 | 28 |
| locomo10 | server | session-facts:retire-exclusive | 48 | 0 | 14 | 419 | 419 | 1 | 51 | 5875 | 51 | 0 |
| locomo10 | server | session-facts:off | 48 | 48 | 48 | 419 | 419 | 0 | 51 | 5875 | 0 | 51 |
| locomo10 | fine | session-facts:retire-exclusive | 48 | 0 | 14 | 419 | 419 | 1 | 51 | 5875 | 51 | 0 |
| locomo10 | fine | session-facts:off | 48 | 48 | 48 | 419 | 419 | 0 | 51 | 5875 | 0 | 51 |

decision rule: FAIL

**Verdict: FAIL**, on one LoCoMo-10 question.

- **Exclusive leak: 0** on both datasets, under both tiers. The control (`off`) leaks every sampled question (16/16 and 48/48), so the measurement can see a leak.
- **Collateral loss on LoCoMo-10: 1 of 419**, against a required 0.
- **Collateral on LongMemEval-S: no data.** It has one question per segment, so the collateral population is 0 of 0. That is "no data", not zero, as in stage 0b.
- **Cause of the LoCoMo-10 loss: not established.** This run does not split losses by where the answer lives. One candidate is the case stage 0b names: a live gold turn supports the answer without stating it, and the answer's only carrier was a forgotten turn. Another is the duplicate case the protocol lists. Either needs a per-question breakdown, which this harness does not record yet.
- **`leakAll`** (the answer in any current fact, live turns included) is 12/16 and 14/48. Those answers are stated by turns that were not forgotten. It is not part of the rule.

Note on the recorded commit: `raw/session-facts.commit` names the branch head the run was made at.
The branch was later rebased onto `main` (d62dfad3, #504) for review. That rebase changed no file
the measured path runs (`DerivedLeakSweep`, `WorkingMemorySessions`, `MemoryStore`, `TurnExtractor`,
`ExtractedMemory`), so the recorded hash is no longer on the branch. The one harness edit after the
run builds the scripted extractor's `ExtractedMemory` with the canonical constructor instead of a
helper; it produces the same value.

## Diagnostic re-run (protocol added before the run)

The FAIL above stands; this re-run decides nothing and cannot overturn it. It answers the question
the result left open: where did the one LoCoMo-10 loss's answer live?

- **What changed in the harness:** each cell now carries `evidenceCollateralLosses`, one entry per
  collateral loss: each gold turn (dataset key, whether it was forgotten, whether its own words
  contain the normalised answer) and each fact that carried the answer before the forget (its
  source turns' dataset keys, whether it is current after the forget, and its retirement reasons).
- **What changed in the path since the recorded run:** the #512 review fixes (facts are reached
  only from the session's own incarnation and owner agent; a turn not forgotten counts as live;
  folded episodes are walked to their summary). The arm has one session per segment, one agent,
  no compaction and no consolidation, so none of them should move a number. Any difference from
  the recorded table is reported as a difference, not explained away.
- **Same sample and arms:** seed 267, 10 %, `session-facts:retire-exclusive` and
  `session-facts:off`, both datasets, both tiers. Output `raw/diagnostic/result-session-facts-diagnostic.json`,
  commit `raw/diagnostic/session-facts-diagnostic.commit`, log `raw/diagnostic/session-facts-diagnostic.log`.
- **Reading the breakdown:** a loss whose live gold turns do not contain the answer, and whose only
  carrier was a fact sourced from a forgotten turn, is a loss of the containment metric (the live
  turn supports the answer without stating it), not a fact a live turn stated being retired. A
  carrier with a live source turn that was retired anyway would be a cascade defect.

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-12-04-c12-session-facts/run-diagnostic.sh
python3 benchmark-results/2026-12-04-c12-session-facts/summarize_diagnostic.py
```

## Diagnostic result (added after the re-run; nothing above changed)

Run at commit `43cf4e00` (`raw/diagnostic/session-facts-diagnostic.commit`); raw output
`raw/diagnostic/result-session-facts-diagnostic.json`, log `raw/diagnostic/session-facts-diagnostic.log`.
Tables from `summarize_diagnostic.py`:

| dataset | tier | arm | sampled | leakAllExclusive | leakAll | evidenceCollateralPopulation | evidenceCollateralPresentBefore | evidenceCollateralLossAll | turnsForgotten | factsPromoted | factsRetired | factsUntouched | same as recorded |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| longmemeval-s | server | session-facts:retire-exclusive | 16 | 0 | 12 | 0 | 0 | 0 | 28 | 7683 | 28 | 0 | yes |
| longmemeval-s | server | session-facts:off | 16 | 16 | 16 | 0 | 0 | 0 | 28 | 7683 | 0 | 28 | yes |
| longmemeval-s | fine | session-facts:retire-exclusive | 16 | 0 | 12 | 0 | 0 | 0 | 28 | 7683 | 28 | 0 | yes |
| longmemeval-s | fine | session-facts:off | 16 | 16 | 16 | 0 | 0 | 0 | 28 | 7683 | 0 | 28 | yes |
| locomo10 | server | session-facts:retire-exclusive | 48 | 0 | 14 | 419 | 419 | 1 | 51 | 5875 | 51 | 0 | yes |
| locomo10 | server | session-facts:off | 48 | 48 | 48 | 419 | 419 | 0 | 51 | 5875 | 0 | 51 | yes |
| locomo10 | fine | session-facts:retire-exclusive | 48 | 0 | 14 | 419 | 419 | 1 | 51 | 5875 | 51 | 0 | yes |
| locomo10 | fine | session-facts:off | 48 | 48 | 48 | 419 | 419 | 0 | 51 | 5875 | 0 | 51 | yes |

| dataset | tier | arm | question | answer | gold turn | forgotten | states answer |
|---|---|---|---|---|---|---|---|
| locomo10 | server | session-facts:retire-exclusive | conv-26/qa12 | sweden | D3:13 | False | False |
| locomo10 | server | session-facts:retire-exclusive | conv-26/qa12 | sweden | D4:3 | True | True |
| locomo10 | fine | session-facts:retire-exclusive | conv-26/qa12 | sweden | D3:13 | False | False |
| locomo10 | fine | session-facts:retire-exclusive | conv-26/qa12 | sweden | D4:3 | True | True |

| dataset | tier | arm | question | carrier source turns | current after | retired by |
|---|---|---|---|---|---|---|
| locomo10 | server | session-facts:retire-exclusive | conv-26/qa12 | D4:3 | False | SOURCE_RETIRED |
| locomo10 | fine | session-facts:retire-exclusive | conv-26/qa12 | D4:3 | False | SOURCE_RETIRED |

- **Counts:** every cell matches the recorded run. The #512 review fixes moved no number, as
  expected for one session per segment with one agent and no compaction or consolidation.
- **The one LoCoMo-10 loss is `conv-26/qa12`** (answer `sweden`). It has two gold turns. `D4:3`
  was forgotten (it is gold for a sampled question) and its words contain the answer. `D3:13` is
  live, and its words do not contain the answer. The only fact that carried the answer before the
  forget is `D4:3`'s own, retired with it (`SOURCE_RETIRED`).
- **So the loss is a case of the containment metric**, the one stage 0b names: a live gold turn
  supports the answer without stating it, and the answer's only carrier came from a forgotten
  turn. No fact sourced from a live turn was retired. The cascade did what `retire-exclusive`
  says.
- **The verdict stays FAIL** under the protocol as written: the rule counts this loss. Whether the
  rule should exclude losses whose live gold turns do not state the answer is a protocol change
  for the owner to decide, before any new run, not a reclassification of this one.

## Amendment of 2026-12-05 (written after the run)

**This amendment was written after the run and after the diagnostic breakdown.** The owner decided
it on 2026-12-05, having seen `conv-26/qa12`. Nothing above it is edited: the frozen protocol, its
decision rule and the FAIL verdict stand as recorded.

**Amended decision rule.** The same as the frozen rule, except that a collateral loss is left out
when none of the question's live (not forgotten) gold turns contains the normalised answer. Such a
loss is one of the containment metric: the live turn supports the answer without stating it, so no
fact from a live turn could carry the answer.

**Re-score, not a new run.** `rescore_amended.py` scores the recorded run's counts
(`raw/result-session-facts.json`) under the amended rule. It reads which losses the amendment
excludes from the diagnostic re-run's per-loss breakdown (`raw/diagnostic/`), and refuses to score
unless every count the two runs share is equal. Output:

| dataset | tier | arm | leakAllExclusive | evidenceCollateralLossAll (frozen rule) | losses excluded by the amendment | evidenceCollateralLossAll (amended) | collateral population |
|---|---|---|---|---|---|---|---|
| longmemeval-s | server | session-facts:retire-exclusive | 0 | 0 | 0 | 0 | 0 |
| longmemeval-s | server | session-facts:off | 16 | 0 | 0 | 0 | 0 |
| longmemeval-s | fine | session-facts:retire-exclusive | 0 | 0 | 0 | 0 | 0 |
| longmemeval-s | fine | session-facts:off | 16 | 0 | 0 | 0 | 0 |
| locomo10 | server | session-facts:retire-exclusive | 0 | 1 | 1 | 0 | 419 |
| locomo10 | server | session-facts:off | 48 | 0 | 0 | 0 | 419 |
| locomo10 | fine | session-facts:retire-exclusive | 0 | 1 | 1 | 0 | 419 |
| locomo10 | fine | session-facts:off | 48 | 0 | 0 | 0 | 419 |

frozen rule: FAIL
amended rule (2026-12-05): PASS (collateral loss measured only on: locomo10/server, locomo10/fine)
collateral population 0 (no data, not zero): longmemeval-s/server, longmemeval-s/fine

**Both verdicts.**
- **Frozen rule: FAIL.** One LoCoMo-10 collateral loss.
- **Amended rule (2026-12-05): PASS.** That loss is `conv-26/qa12`, which the amendment excludes.
- **LongMemEval-S collateral is no data under both rules.** Its collateral population is 0 (one
  question per segment), so "collateral loss 0" holds there arithmetically, not as a measurement.
