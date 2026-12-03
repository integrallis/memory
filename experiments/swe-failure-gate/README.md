# Experiment: Failed-task memory gating on SWE-bench (#295)

**Status: not run.** No data has been fetched and no harness code exists. A first harness class
(`SweFailureGateSweep`, arms and a precision@k function with no loader, runner or Gradle task) was
removed on 2026-12-03 as a stub that nothing could execute; the harness is written with the X1 run.

## Hypothesis

Memories from failed trajectories (unresolved SWE-bench instances) mislead later
task localisation when recalled alongside successful ones, because they occupy
top-k slots with incorrect file paths and patch descriptions.

## Decision rule (X1 — retrieval-only)

Adopt outcome-gated recall (keep only resolved memories) as the swe profile
default if, on **both** tested datasets:
- Resolved-only precision@5 > all-stored precision@5 by more than the bootstrap 95% CI
- Failed memories occupy ≥ 20% of top-5 slots in the all-stored arm

Gap inside CI on either dataset → gating is not a quality default; ship as
optional with gate off.

## Data

- SWE-bench Verified per-instance resolved/unresolved results (published,
  MIT-licensed)
- Java multilingual SWE split per-instance results (if published)

## Protocol

### X1: Retrieval-only precision (local, cheap)

Arms (budget-matched record size, same embedder, same k):
1. **all-stored** — every trajectory memory admitted
2. **resolved-only** — unresolved trajectories excluded at admission
3. **all-stored + label** — all admitted, but label rendered for reader at recall
4. **all-stored + filter** — all admitted, but recall filters out unresolved at query time

Metrics per dataset:
- precision@k of recalled file lists against gold-patch files (k=1,3,5,10)
- bootstrap 95% CI (1000 resamples)
- fraction of top-5 slots occupied by failed-task memories (arm 1 only)
- tokens per arm (record size × count)

Decision: see decision rule above.

### X2: Agentic resolve-rate (only if X1 passes)

**Precondition.** X1 must pass both datasets with resolved-only beating all-stored
outside the CI.

Arms (n=3 seeds, open local models only):
- **N** — no memory (floor)
- **W** — write-all memories admitted
- **S** — write-on-success (resolved only)
- **L** — write-all with status label rendered

Pilot first: N on pytest-dev/pytest sequence (19 tasks) with largest open coder
model the box runs. If N resolves < 15/273 projected, dataset cannot test the
hypothesis → record "no data".

Decision rule:
- S becomes swe default if S − W exceeds run-to-run interval and S does not lose on forward transfer
- If L ≥ S within interval, keep failures labelled rather than discarding
- All within interval → outcome gating has hygiene value only; swe profile ships UNMEASURED

## Kill criteria

- X1: gap inside CI on either dataset
- X2: pilot resolves < 15/273 with no memory → data insufficient

## Notes

No spend. Local open models only (owner rule 2026-11-03). ModelJars where available.
Pilot at n=50 first, project full run before scaling.
