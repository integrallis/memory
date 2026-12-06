# #278 / C12 on MemoryAgentBench, re-run: one dataset, one tier, a budget sized from a pilot

Status: **pilot stage. The protocol is not frozen yet.** This commit holds only the pilot's runner
and the rule that turns the pilot's time into the main run's budget. The full protocol (hypothesis,
decision rule, kill criterion, stop rule with the budget filled in) is committed after the pilot's
raw output and before the main run, and nothing in this section changes then.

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
