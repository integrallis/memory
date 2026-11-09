# #267 / #309: do delete and forget reach the consolidation tier and the trunks?

Protocol written and committed before any run of this record. The result section is added after
the runs and does not change anything above it. Evidence id E127.

## Why

With consolidation on, `DELETE /{type}/{id}` and the scoped forget never reach the consolidation
tier: in `MemoryApiController` only POST create, the extracted-facts store and `PUT` offer decisions
to it (read at source while documenting PR #314; failing tests committed in `869ff84f`).
Under the default `memory.server.derived.on-source-retired=off` a section, arc or global summary
keeps a deleted or forgotten fact, and a trunk keeps the claim until `POST /trunks` rebuilds it.

Stage 0b (#298, E124) measured serving arms on derived records with the harness acting from
outside. This record measures the product route the fix takes: after the store retires the
memories, the tier is told through `Consolidation.onSourcesRetired`, the same method #311 (C10, E126)
routes corrections through. The harness calls that method directly, so the measurement takes the
product's route at the tier; the facade and server wiring that calls it is covered by the tests,
not by this measurement.

## What is measured

### Part A: the tier, delete and forget, before and after

Harness: `memory-bench/.../DerivedLeakSweep.java` (stage 0 and 0b's), with two additive changes
made in this record:

1. **Removal kind**, system property `leak.removal` (Gradle `-PleakRemoval`): `forget` (default,
   unchanged: `MemoryStore.retireSelected` with a `FORGOTTEN` claim, as stage 0 and 0b) or `delete`
   (`MemoryStore.invalidate` with a `RETRACTED` claim, what `DELETE /{type}/{id}` lands through
   `Memory.invalidate`). Same targets either way: every gold turn of every sampled question.
2. **Tier arms** `off+tier`, `flag+tier`, `retire-exclusive+tier`: the store runs under the named
   derived-source policy, and after the removal the harness calls
   `Consolidation.onSourcesRetired(removed, removedAt)` on the tier that built the summaries, once,
   with every removed id, as the facade does for one forget (a `DELETE` names one id per call; the
   tier's work for several single-id calls is the same re-derivation, split). No flush afterwards:
   the measurement holds exactly what the removal itself triggers. The arms `off`, `flag`,
   `retire-exclusive` (stage 0b's controls) are the "before": the tier is not told.

The summariser calls the tier makes on the removal are counted separately from the build's
(`armSummariserCalls`).

Everything else is stage 0b's, unchanged: datasets and hashes, segmenting, eligibility, **the
stage 0b sample** (seed 20261108, stage 0's sample excluded, `-PleakSeed=20261108
-PleakExcludeSeed=267`), the verbatim summariser, the feature-hashing embedder, the two tier
configurations (`server` 8/6, `fine` 2/6), and every metric (see the stage 0 and 0b READMEs).

**Primary metric, per cell** (dataset x tier configuration x arm x removal kind): `leakAll`, the
sampled questions whose answer is in a current derived record citing a removed gold turn, and
`derivedCurrentCitingForgotten`, current derived records whose derivation closure names a removed
turn. Secondary: `leakTopK`, the provenance-free checks (`forgottenTextServed`,
`answerWithoutLiveCarrier`), stage 0b collateral (`evidenceCollateralRateAll`), and
`armSummariserCalls`.

### Part B: trunks, three options and their cost

Trunks (`ClaimTrunk.compact`, stored by `TrunkService.rebuild`) are built from claims, which the
Part A datasets do not have. Harness: a new class `TrunkRemovalSweep` in memory-bench, reusing C10's
`StaleTierSweep` dataset loaders, embedder and admission unchanged: MemoryAgentBench
Conflict_Resolution (4 contexts, exact-parse claims, `mab-cr-claims.json`) and LongMemEval-S
knowledge-update (78 questions, scripted claims, one key per question; its trunks are degenerate,
one anchor per segment, and say little: no data rather than no effect where they are flat). Store
policy `off`. Trunks are built with the server's defaults (`fixed` strategy, maxHops 3, maxClaims
40) and stored as `TrunkService.rebuild` stores them (`derivedFrom` naming every compacted claim).

Then 10 % (rounded up) of each segment's current claim records are removed, drawn with
`java.util.Random(20261108)` shuffle-and-take over the claim ids in write order, by `delete`
(`RETRACTED`) and, in a second run, by `forget` (`FORGOTTEN`). Options, each from the same built
state:

- `none`: nothing happens to trunks (main, under `off`).
- `retire`: every current trunk whose `derivedFrom` names a removed claim is retired
  (`SOURCE_RETIRED`), as the store's `retire-exclusive` policy does, but whatever the policy.
- `rebuild`: one full `TrunkService.rebuild`-equivalent (retire every current trunk, compact,
  write) after the removal: what re-deriving on each removal costs, once.
- `rebuild-excluding-removed`: the same rebuild, but compaction skips claims closed by `RETRACTED`,
  `FORGOTTEN` or `ERASED` (superseded and contradicted claims stay, as history).
- `retire-then-rebuild` and `retire-then-rebuild-excluding-removed`: `retire`, then a later rebuild
  of either kind. Whether the removal stays out of the trunks after the next `POST /trunks`.

Metrics per option: **leak**, removed claims cited by a current trunk's `derivedFrom`, and
**narrated**, removed claims whose object string appears in a current trunk's narrative while no
current claim cited by that trunk has the same object; **cost**, trunks written, trunks retired,
claim records read by compaction, and claims narrated, per removal event; **coverage lost**, current
claims cited by a trunk before the removal that no current trunk cites after it. Wall time is
recorded as indicative only (a laptop shared with other work); no decision rests on it.

## Hypotheses, decision rules and kill criteria (fixed before any run)

**A, before.** Under every control arm, `leakAll` > 0 on at least one dataset for each removal kind
confirms the defect for that kind. (For `forget` this is stage 0b's result; for `delete` it is new.)

**A, after.** The fix is adopted for the tier only if every `+tier` cell (2 datasets x 2 tier
configurations x 3 policies x 2 removal kinds = 24 cells) has `leakAll` = 0 **and**
`derivedCurrentCitingForgotten` = 0. **Kill criterion:** any `+tier` cell above 0 on either metric
means the routing does not close the leak; that is the result, it is reported as such, and the
metric is not changed after seeing data. Collateral (stage 0b's definition and rule: no more than
`off`'s plus 1 point on LoCoMo-10) and summariser calls are reported beside it; they inform the
owner's decision and do not decide adoption.

**B, trunks.** The option chosen is the cheapest by trunks written per removal event among those
with leak 0 and narrated 0 both right after the removal and after a later rebuild (the
`retire-then-*` rows stand for the later rebuild of `retire`). If no option meets that on both
datasets, trunks are documented as out of scope for this fix, with the measured leak. The decision
is made from the deterministic counts, not from wall time.

## Reproduction gate (before any other stage)

Stage 0b's three controls (`off`, `flag`, `retire-exclusive`, `forget`) on stage 0b's sample, run
with this record's harness: every key in stage 0b's committed
`../2026-11-08-derived-leak-stage0b/raw/result-arm-controls.json` (both datasets, both tiers, every
arm) and every dataset note must be equal (`summarize.py --gate`). If any differs, the run stops and
the difference is the result.

## Stages, in order

Each stage refuses to run before the previous stage's artifact exists (`run.sh`); raw output and
the log of each stage are committed and pushed before the next stage starts.

1. `run.sh gate`: the gate above (`raw/result-gate.json`). This is also Part A "before" for `forget`.
2. `run.sh before-delete`: the controls under `delete` (`raw/result-before-delete.json`).
3. `run.sh after`: the `+tier` arms, `forget` then `delete` (`raw/result-after-forget.json`,
   `raw/result-after-delete.json`).
4. `run.sh trunks`: Part B, `delete` then `forget` (`raw/result-trunks-delete.json`,
   `raw/result-trunks-forget.json`).

Then `python3 summarize.py > results.md`. `results.md` is generated and never edited by hand.

## What the data cannot test, stated before the run

- Everything stage 0 and 0b listed: synthetic removals, verbatim summariser, hashing embedder, no
  reader, judge or accuracy; LongMemEval-S has no collateral population.
- A verbatim summariser makes the leak metric an upper bound on what a model summariser could keep;
  a pass here is necessary, not sufficient.
- The harness calls `Consolidation.onSourcesRetired` directly. That the facade calls it on every
  `Memory.invalidate` and `Memory.forgetApply`, and that `DELETE` and forget reach those, is shown
  by `RemovalReachesTierTest` and `RemovalReachesTierHttpTest`, not here.
- Erasure (#309) is not measured: it is a deletion, shown by tests (`RemovalReachesTierTest`,
  `RemovalReachesTierHttpTest`, `StructuredSessionsErasureTest`).
- Trunks on LongMemEval-S knowledge-update are one per segment; MemoryAgentBench carries Part B.

## Machine and reproduction

i7-9750H (6 cores, 12 threads, AVX2, no AVX-512), 32 GiB, macOS 26.6.2, OpenJDK 25.0.3 (Temurin).
Deterministic: no model, no network; nothing decided on time.

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-11-08-removal-reaches-tier/run.sh gate
...                                                     run.sh before-delete|after|trunks
python3 benchmark-results/2026-11-08-removal-reaches-tier/summarize.py > results.md
```

## Result (added after the run)
