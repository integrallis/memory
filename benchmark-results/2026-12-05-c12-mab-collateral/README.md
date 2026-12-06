# #278 / C12 on MemoryAgentBench: collateral loss on a dataset that can measure it

The protocol was written and committed before any run. The result section is added after the run
and changes nothing above it.

## Why this record exists

C12 (`benchmark-results/2026-12-04-c12-session-facts/`) measured the session path with facts on
over LongMemEval-S and LoCoMo-10. Under the owner's amendment of 2026-12-05 it passes, but
LongMemEval-S has one question per segment, so its collateral population is 0. That is no data, not
zero loss. The owner chose to add MemoryAgentBench to the C12 harness: its contexts are asked several
questions each, so forgetting one question's gold turns leaves other questions on the same session
whose facts the cascade could wrongly take with it.

## The rule this run applies: C12's, as amended on 2026-12-05

C12's frozen rule: `leakAllExclusive` = 0 and `evidenceCollateralLossAll` = 0 for
`session-facts:retire-exclusive`, with the `off` control's `leakAllExclusive` > 0. The amendment,
quoted from `benchmark-results/2026-12-04-c12-session-facts/README.md` ("Amendment of 2026-12-05"):

> **Amended decision rule.** The same as the frozen rule, except that a collateral loss is left out
> when none of the question's live (not forgotten) gold turns contains the normalised answer. Such a
> loss is one of the containment metric: the live turn supports the answer without stating it, so no
> fact from a live turn could carry the answer.

That amendment was written after C12's run. It is applied here before this run, unchanged.

## Dataset

- **MemoryAgentBench**, HuggingFace `ai-hyz/MemoryAgentBench`, revision
  `7ea066982b140a19337e17e60d45d4076e042faf` (the revision `run_memory_bench.py` and
  `export_cr_claims.py` already pin), split `Accurate_Retrieval`, the five contexts whose
  `metadata.source` is `longmemeval_s*`. Dataset key in the harness: `mab-ar-lme`.
- **Why that subset.** It is the only part of MemoryAgentBench whose questions carry published
  turn-level gold: each context's metadata keeps, per question, the LongMemEval sessions behind it
  with LongMemEval's own `has_answer` labels. The other sources (RULER QA, EventQA, InfBench,
  DetectiveQA, the ICL and RecSys sets, FactConsolidation) name no evidence turn; giving them gold
  would mean labelling them here, and a label written here scores our own assumptions back to us.
- **Export.** `memory-bench/harness/export_mab_lme_turns.py` lays each context out as turns in the
  context's own order (the context is a list of (chat time, session) pairs, parsed with
  `ast.literal_eval`) and gives each question the ids of its `has_answer` turns, found by matching
  each of its metadata sessions to the context session with the same (role, content) sequence. Its
  self-check is `check_export_mab_lme_turns.py`. At the pinned revision it writes, byte for byte,
  sha256 `ecd9803d3de372f232b54769d52f9a7a370fdbacc937aad42201b36a10b20f2b`, with totals: 5 contexts,
  555 sessions, 6440 turns, 300 questions, 10 without gold, 559 metadata sessions of which 1 is not
  in its context (it belongs to the abstention question `0ddfec37_abs` and carries no `has_answer`
  turn), 546 gold turns. The export is not committed (it is the publisher's data); `run.sh` writes
  it to `$MEMORY_DATASETS/cache/mab-ar-lme-turns.json` and refuses any other bytes.
- **Harness mapping.** One segment per context; turn text `role: content`; turn time its chat time;
  the segment is asked at its latest question or turn time. A question without gold is counted and
  left out. Eligibility, normalisation and sampling are the harness's, unchanged: the answer is at
  least three characters and some gold turn's text contains it; seed 267, 10 % of the eligible
  questions (rounded up), nothing excluded.

## What runs

`DerivedLeakSweep` with `leak.datasets=longmemeval-s,locomo10,mab-ar-lme` and the arms
`session-facts:retire-exclusive` and `session-facts:off`: C12's path, unchanged (one session per
segment, a scripted extractor stating one fact per turn naming it, promotion at the admission
defaults, every sampled gold turn forgotten through `WorkingMemorySessions.forgetTurn`, every
current fact inspected). LongMemEval-S and LoCoMo-10 run again beside MemoryAgentBench so the
verdict is on one commit; their numbers are expected to equal C12's and any difference is reported
as a difference. The harness's two tiers do not touch the session path; both are run and reported,
as in C12.

## Metrics

As C12: `leakAllExclusive`, `evidenceCollateralLossAll` with its per-loss breakdown
(`evidenceCollateralLosses`), `evidenceCollateralPopulation`, `evidenceCollateralPresentBefore`,
`leakAll`, and the path's counts. The amended collateral loss is `evidenceCollateralLossAll` minus
the losses whose live gold turns all have `statesAnswer` false, computed by `summarize.py` from the
same run's breakdown.

## Decision rule

**Pass** when all hold:
- `session-facts:retire-exclusive`, every dataset and tier: `leakAllExclusive` = 0 and amended
  collateral loss = 0;
- `session-facts:off`, every dataset and tier: `leakAllExclusive` > 0;
- `mab-ar-lme`, `session-facts:retire-exclusive`: `evidenceCollateralPresentBefore` > 0.

**Void** (no verdict; reported as void with the cause) when the off control leaks nothing on a
dataset, when `mab-ar-lme` has no collateral question carried before the forget (no data again), or
when any cell has `turnsNotFound` > 0 (the forget did not reach a sampled turn).

**Anything else is a fail**, published with the cells that failed. The frozen rule's count is
reported beside the amended one.

#278's last open criterion is met only on a pass. LongMemEval-S's collateral stays no data in this
run as in C12; the collateral criterion is then measured on LoCoMo-10 and MemoryAgentBench.

## Stop rules (each is code, not only text)

- `run.sh` refuses to run unless this README is committed and the working tree has no change to it,
  to `memory-bench/src`, `memory-bench/build.gradle.kts` or the export script.
- `run.sh` refuses to run when the raw result already exists.
- `run.sh` refuses to run unless the export's sha256 equals the one above.
- Time budget: 3600 s (`leak.budgetSeconds`). Past it `DerivedLeakSweep` stops before its next
  segment and writes no result; the log records where. A stopped run is reported as stopped, with no
  numbers. There is no model and no embedding service: the embedder is the harness's feature hash.
- `summarize.py` applies the void conditions above and refuses a cell whose loss breakdown does not
  list every counted loss.

## What the data cannot test

- **The forgets are synthetic.** No dataset here has natural retractions.
- **The extractor is scripted**: one fact per turn in the turn's words. This measures provenance and
  the cascade, not extraction quality.
- **Duplicates.** A turn repeating an earlier turn's words promotes no fact of its own; its evidence
  is carried by the earlier turn's fact and can be lost with it. That is counted, as in C12.
- **MemoryAgentBench's other competencies** (conflict resolution, test-time learning, long-range
  understanding) are not measured: they have no turn-level gold.
- **LongMemEval overlap.** The `longmemeval_s*` contexts are built from LongMemEval sessions, so this
  is LongMemEval's evidence arranged as MemoryAgentBench arranged it, several questions to a
  context. It is not independent of LongMemEval-S's content, only of its one-question layout.

## Reproduce

```
MEMORY_DATASETS=<dir holding cache/> MAB_PYTHON=<python with datasets installed> \
  benchmark-results/2026-12-05-c12-mab-collateral/run.sh
python3 benchmark-results/2026-12-05-c12-mab-collateral/summarize.py
```

## Result (added after the run; nothing above changed)

**STOPPED by the time budget. No verdict and no numbers.**

Run at commit `8b5df23d` (`raw/session-facts-mab.commit`), the protocol commit. The export matched
its pin (`raw/export.log`). Log `raw/session-facts-mab.log`; no result file was written. Output of
`summarize_stopped.py`:

```
run commit: 8b5df23d
datasets: [longmemeval-s, locomo10, mab-ar-lme]
cause: stopped: the run passed its budget of 3600 s before mab-ar-lme session-facts:off segment ar18
runner: exit 1, wall seconds 3833
result file: none
decision rule (C12 as amended 2026-12-05): STOPPED (no verdict, no numbers)
```

- **What happened.** LongMemEval-S and LoCoMo-10 ran to completion first; MemoryAgentBench then
  finished one of its four cells and one segment of the second before the budget ran out. The log
  prints the cells that finished. Under the stop rule above they are not a result and are not
  reported here; `summarize.py`, the decision script, has no result to read and was not run.
- **Where the time went.** C12's run of the two smaller datasets took 8 min 21 s in all, build
  included (`2026-12-04-c12-session-facts/raw/diagnostic/session-facts-diagnostic.log`). This run
  took 3833 s, so MemoryAgentBench took roughly the remaining 3300 s for about a quarter of its
  cells. Its sessions hold about 1300 turns each (6440 turns over 5 contexts), against about 480 for
  a LongMemEval-S segment (7683 facts over 16). The cost per segment grows faster than the turn
  count. No timing was measured per segment, so this is an inference from two wall-clock totals,
  not a measurement.
- **Cost.** One local run, 3833 s wall clock on the shared laptop. No model, no hosted service, no
  spend.
- **#278.** The collateral criterion is still unmeasured on a dataset with several questions per
  segment. The issue stays open.

What a re-run needs is an owner decision, made before any new run, in a new protocol record. This
record is not re-run.

Note on the recorded commit: `raw/session-facts-mab.commit` names the protocol commit as pushed
before the run. The branch was later rebased onto `main` for review, so that hash is no longer on
the branch. Between the recorded commit and its rebased copy, `memory-core` changed only
`Compaction.java` and `consolidation/Consolidation.java` (with a test); the session-facts arm runs
no compaction and no consolidation tier.
