# #278 / C12 on MemoryAgentBench, re-run: one dataset, one tier, a budget sized from a pilot

Status: **protocol frozen 2026-12-06, after the pilot and before the main run.** The pilot's
section below was committed before the pilot ran (commit `ad56b2fb`), the pilot's raw output after it
(`884953c9`), and the protocol from "Pilot result" on in this commit, before any main-run data. The
result section is added after the run and changes nothing above it.

## Why a re-run

`benchmark-results/2026-12-05-c12-mab-collateral/` was stopped by its 3600 s budget: it ran
LongMemEval-S and LoCoMo-10 first, both tiers each, and reached MemoryAgentBench with too little time
left. It reports no numbers and is not re-run. Owner decision of 2026-12-06: a new record that runs
only `mab-ar-lme`, on one tier (the session-facts arm runs no tier; C12 showed the two tiers equal
cell for cell), with its budget sized from a timed one-segment pilot.

## Pilot (written before the pilot ran)

- **What runs.** `pilot.sh`: `DerivedLeakSweep`, dataset `mab-ar-lme` only, tier `server` only, the
  two arms of the main run (`session-facts:retire-exclusive`, `session-facts:off`), on one segment
  (`leak.segments`). The sample is drawn over the whole dataset first, so the segment carries exactly
  the sampled questions it carries in the main run. No budget is set on the pilot.
- **Which segment.** The context with the most turns that carries a sampled question, trying in
  order of turn count from the pinned export: ar19 (1327 turns), ar20 (1307), ar17 (1282),
  ar21 (1279), ar18 (1245). The harness refuses a segment with no sampled question, and `pilot.sh`
  moves to the next.
- **What is kept.** `raw/pilot/`: the log (with the harness's `segment seconds` and `cell seconds`
  lines and the runner's wall seconds), the run commit, the machine, and the result file. The
  pilot's leak and collateral counts are one segment of the main run; they are not a result of this
  record and the decision rule never reads them.
- **Sizing rule.** Let P be the pilot's two `segment seconds` lines summed (one segment, both arms).
  The main run's budget is B = 2 × 5 × P, rounded up to the next multiple of 300 s: 5 is the number of
  contexts (an upper bound on the segments with a sampled question), and 2 is headroom for the shared
  laptop and for contexts larger than the pilot's (they differ by at most 7 % in turns). B is written
  into the protocol before the main run, as `sizebudget.py` computes it from `raw/pilot/pilot.log`.

## Pilot result (raw output in `raw/pilot/`)

The pilot ran at commit `be87f564` (`raw/pilot/pilot.commit`) on the shared i7-9750H laptop
(`raw/pilot/machine.txt`), on segment ar19, the first in the stated order (it carries a sampled
question), and exited 0 (`raw/pilot/pilot.log`). It ran while another local build compiled and
tested beside it, so its seconds are, if anything, high. Output of `sizebudget.py`:

```text
pilot segment: ar19
pilot segment seconds, session-facts:retire-exclusive: 39.9
pilot segment seconds, session-facts:off: 56.0
P = 95.9 s
budget B = 2 x 5 x P rounded up to 300 s = 1200 s
```

The pilot's result file lists the whole run's sample (`sampledQuestionIds`): 10 questions on four
contexts (ar17, ar18, ar19, ar20); ar21 has none. That is fewer than the 5 the rule assumed, and the
rule is applied as written. ar19 carries one sampled question, ar17 four; how a segment's cost grows
with its sampled questions is not measured.

For comparison only: the stopped record's log shows five MemoryAgentBench segment-arms finished
(the four `retire-exclusive` segments, then `off` on ar17) before it stopped. Its 3833 s wall minus
C12's 501 s for the two smaller datasets (an earlier run, so this is an inference from two
wall-clock totals, as that record says) leaves about 3332 s, roughly 660 s per segment-arm. That is
roughly 12 to 17 times the pilot's 40 to 56 s per segment-arm. Why is not measured here.

**Prior knowledge (disclosed after review, 2026-12-06).** The stopped record's committed log
(`2026-12-05-c12-mab-collateral/raw/session-facts-mab.log`) already printed the full
`mab-ar-lme server session-facts:retire-exclusive` cell before this protocol was frozen. That record
reported it as no result, under its stop rule. The decision rule here is #595's, unchanged and not
chosen after seeing it, but the outcome of this record's main arm was visible beforehand. The `off`
control's MemoryAgentBench cell had not been printed.

## Hypothesis

On MemoryAgentBench's LongMemEval contexts, where a session holds about 60 questions, forgetting
the sampled questions' gold turns through `WorkingMemorySessions.forgetTurn` under
`retire-exclusive` leaves no fact that carries a forgotten turn's answer exclusively, and takes
with it no fact that carries the evidence of a question on the same session whose gold is still
live (amended as below), while the `off` control does leak.

## What runs

`DerivedLeakSweep`, `leak.datasets=mab-ar-lme`, `leak.tiers=server`, arms
`session-facts:retire-exclusive` and `session-facts:off`, no segment selection (every segment with
a sampled question). Everything else is the stopped record's, unchanged: the export pinned at sha256
`ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b` (MemoryAgentBench revision
`7ea066982b140a19337e17e60d45d4076e042faf`, `Accurate_Retrieval`, the five `longmemeval_s*`
contexts), seed 267, 10 % of the eligible questions, the harness mapping, the scripted extractor
(one fact per turn, naming it), promotion at the admission defaults, every sampled gold turn
forgotten, every current fact inspected. LongMemEval-S and LoCoMo-10 do not run: C12
(`2026-12-04-c12-session-facts`) measured them, and the stopped record spent its budget on them.
The second tier (`fine`) does not run: the session-facts arm runs no tier, and C12's cells were
equal tier for tier.

## Metrics

As C12 and the stopped record: `leakAllExclusive`, `evidenceCollateralLossAll` with its per-loss
breakdown (`evidenceCollateralLosses`), `evidenceCollateralPopulation`,
`evidenceCollateralPresentBefore`, `leakAll`, and the path's counts. The amended collateral loss is
`evidenceCollateralLossAll` minus the losses whose live gold turns all have `statesAnswer` false,
computed by `summarize.py` from the same run's breakdown.

## Decision rule: C12's, as amended on 2026-12-05 (quoted in the stopped record), on one dataset and one tier

**Pass** when all hold, on `mab-ar-lme`, tier `server`:
- `session-facts:retire-exclusive`: `leakAllExclusive` = 0 and amended collateral loss = 0;
- `session-facts:off`: `leakAllExclusive` > 0;
- `session-facts:retire-exclusive`: `evidenceCollateralPresentBefore` > 0.

**Void** (kill criterion; no verdict, reported with the cause) when the off control leaks nothing,
when no collateral question is carried before the forget (no data), when any cell has
`turnsNotFound` > 0 (the forget did not reach a sampled turn), or when the result does not show
exactly what this protocol runs (`datasetsSelected` = [`mab-ar-lme`], `tiersSelected` = [`server`],
no `segmentsSelected`, both arms present, export sha256 as pinned).

**Anything else is a fail**, published with the cells that failed. The frozen (unamended) rule's
count is reported beside the amended one.

#278's last open criterion (collateral loss measured where a session holds several questions) is
met only on a pass.

## Stop rules (each is code)

- `run.sh` refuses a dirty tree (any modified tracked file, or an untracked file under a module's
  sources or this record outside `raw/`), refuses to run when `raw/result-main.json` or its log
  already exists, and refuses an export whose sha256 differs from the pin.
- `run.sh` refuses unless the protocol commit postdates the pilot's raw output: `git log` must show
  `raw/pilot/pilot.log` committed in an ancestor of the commit that last changed this README.
- **Time budget: 1200 s** (`leak.budgetSeconds`, from the sizing rule above). Past it
  `DerivedLeakSweep` stops before its next segment and writes no result. A stopped run is reported
  as stopped, with no numbers.
- `summarize.py` applies the void conditions above and refuses a cell whose loss breakdown does not
  list every counted loss.

No model, no hosted service, no box, no spend: the embedder is the harness's feature hash.

## What the data cannot test

As the stopped record: the forgets are synthetic; the extractor is scripted; a turn repeating an
earlier turn's words promotes no fact of its own and its evidence can be lost with the earlier
turn's fact (counted); MemoryAgentBench's other competencies have no turn-level gold; the
`longmemeval_s*` contexts are LongMemEval's evidence arranged several questions to a context, not
independent of LongMemEval-S's content. New here: one tier only, so a tier-dependent effect on the
session path (none is expected, since the path runs no tier) would not be seen; and ar21 carries no
sampled question, so one context of five is not exercised.

## Reproduce

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-12-06-278-c12-mab-rerun/run.sh
python3 benchmark-results/2026-12-06-278-c12-mab-rerun/summarize.py
```

## Result (added after the run; nothing above changed)

**PASS under C12's rule as amended on 2026-12-05, and under the frozen rule as well.**

Run at commit `9a81855d` (`raw/main.commit`), the protocol commit, on the shared i7-9750H laptop
(`raw/machine.txt`); exit 0 in 290 s wall of the 1200 s budget (`raw/main.log`, which also holds the
per-segment seconds). The export matched its pin. No model, no hosted service, no spend. Output of
`summarize.py`, pasted unedited:

```text
run commit: 9a81855d
runner: exit 0, wall seconds 290 of a budget of 1200 s
dataset mab-ar-lme: contexts 5, turns 6440, questions 300, eligible 99, sampled 10

| tier | arm | sampled | leakAllExclusive | leakAll | evidenceCollateralPopulation | evidenceCollateralPresentBefore | evidenceCollateralLossAll | excluded by the amendment | collateral loss (amended) | turnsForgotten | turnsNotFound | factsPromoted | factsRetired | factsUntouched |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| server | session-facts:retire-exclusive | 10 | 0 | 9 | 69 | 69 | 0 | 0 | 0 | 18 | 0 | 5080 | 18 | 0 |
| server | session-facts:off | 10 | 10 | 10 | 69 | 69 | 0 | 0 | 0 | 18 | 0 | 5080 | 0 | 18 |

frozen rule (reference): PASS
decision rule (C12 as amended 2026-12-05): PASS
```

- **Disclosure.** The `retire-exclusive` row above matches, field for field, the cell the stopped
  record's log printed before this protocol was frozen ("Prior knowledge", above).
- `leakAll` is 9 under `retire-exclusive`: for 9 of the 10 sampled questions, some current fact
  still contains the answer after the forget. Each such fact has a live (not forgotten) source turn
  that also states the answer, because no current fact sourced only from forgotten turns carries it
  (`leakAllExclusive` = 0). The rule permits these non-exclusive leaks: forgetting a turn is not
  meant to remove what another live turn says.
- `session-facts:retire-exclusive` left no fact carrying a forgotten turn's answer exclusively, and
  lost no collateral evidence on a population of questions carried before the forget; the `off`
  control leaked on every sampled question. No forget missed its turn.
- **#278.** The collateral criterion is now measured on a dataset whose sessions hold several
  questions, and it holds on this sample. It covers four of the five contexts (ar21 carries no
  sampled question) and one tier.

## Run commits

The project merges by rebase, so a branch commit's sha does not survive the merge. The commits the
runs recorded are kept at durable refs (`git fetch origin 'refs/records/*:refs/records/*'`):

| run | recorded commit | durable ref |
|---|---|---|
| main run | `9a81855d` (`raw/main.commit`) | `refs/records/2026-12-06-278-c12-mab-rerun` |
| pilot | `be87f564` (`raw/pilot/pilot.commit`) | `refs/records/2026-12-06-278-c12-mab-rerun-pilot` |

## Erratum (2026-12-06, after review; wording only, no number re-scored)

- In "Pilot result", the comparison with the stopped record said "about six" segment-arms and
  "about ten times". The log shows five segment-arms, and the arithmetic, now spelled out, gives
  roughly 12 to 17 times. The budget rule and the budget are unchanged: neither used that comparison.
- Added the "Prior knowledge" disclosure in "Pilot result", the matching line in "Result", and the
  explanation of `leakAll` there.
