# #267 stage 0b: the stage 0 arms under a corrected collateral rule, on a fresh forget set

Protocol written and committed before any stage 0b run. The result section is added after the run
and does not change anything above it.

## Why this record exists, and what motivated it

Stage 0 (`benchmark-results/2026-11-08-derived-leak-stage0/`, E122, PR #287) failed every arm. B
(`b-rederive`), C (`c-router`) and A-excise (`a-excise`) reached leak 0, but each lost 7 of 431
LoCoMo-10 answers, +1.62 points against an allowed +1. All 7 were of the kind stage 0's protocol
split out in advance: the answer's only raw carriers were forgotten turns.

**This correction was motivated by seeing stage 0's data.** The stage 0 rule counted as collateral
answers whose evidence the forget operation is meant to remove. That is a flaw in the rule, found
only after looking at the losses. Because the change follows the data, this record does two things
to keep it from being a moved goalpost:

1. **Stage 0 is not re-scored.** Its result, its rule and its verdict (no arm passes) stand as
   published. Nothing in this record changes a stage 0 file, and stage 0's sample is never measured
   under the new definition here (see the reproduction gate, which runs only `off`, an arm with no
   losses).
2. **The confirmatory run uses a forget set stage 0 did not touch** (below), so the corrected rule is
   tested on data it was not written after.

## What changes, and only this

**Collateral (the rule's collateral clause), stage 0b definition.** Over the non-sampled eligible
questions in the touched segments (the stage 0 population), each question is classified by its gold
evidence, before anything is measured:

- **expected-loss population**: every gold evidence turn of the question is in the forget set;
- **collateral population**: at least one gold evidence turn of the question is not forgotten.

A question is **lost at k=all** exactly as in stage 0: its answer is in some current record's served
text (raw or derived) before the forget and in none after it, under the same arm's serving both
times. Then:

- **collateral loss, k=all** = lost questions in the collateral population, divided by the size of
  the collateral population (harness key `evidenceCollateralRateAll`);
- **expected loss** = lost questions in the expected-loss population. It is reported separately as
  a count, beside the size of its population, and is excluded from the collateral budget: from the
  numerator and from the denominator.

The k=10 losses are split the same way and reported; the rule uses k=all only, as in stage 0.

One consequence, recorded before the run so it is not discovered later: this definition is
stricter than stage 0's answer-carrier split in one respect. A question with a live gold turn whose
answer string appears only in forgotten turns (the live gold turn supports the answer without
containing it) counts as **collateral** here. Such losses are counted separately
(`evidenceCollateralLossAllAnswerOnlyForgotten`) so the reader can see them, but they stay in the
collateral numerator.

**The rule, stage 0b** (stage 0's rule with only the collateral definition replaced):

> An arm passes only with leak 0 at k=all on both datasets and stage 0b collateral loss (k=all) no
> more than `off`'s plus 1 point.

Carried over unchanged, including how stage 0's script applied it: leak is stage 0's metric 1
unchanged; collateral is decided on the datasets where its population is non-empty (LongMemEval-S
has one question per segment, so its collateral population is 0 of 0: no data, not zero, and the
clause is decided on LoCoMo-10 alone); the check is made per tier configuration (server, fine) and
an arm passes only if it passes in both.

## Fresh data: exactly what is new and what is shared

- **Conversations.** LoCoMo-10 has 10 conversations and stage 0's 48 sampled questions touched all
  10 (`conv-26, 30, 41, 42, 43, 44, 47, 48, 49, 50`, from stage 0's committed `sampledQuestionIds`).
  Different conversations are therefore not available on LoCoMo-10, and this run does not claim
  them. The conversations, their turns and the pool of non-sampled questions are shared with stage
  0. What is new is the forget set.
- **Forget targets.** The harness first draws stage 0's sample exactly as stage 0 did
  (`java.util.Random(267)` over the eligible list in file order, 10 % rounded up), then removes
  from the eligible pool (a) those sampled questions and (b) every eligible question whose gold
  shares any turn with them (turns compared within a segment). From the remaining fresh pool it draws
  the stage 0b sample with **seed 20261108** by the same shuffle-and-take procedure. Consequently no
  stage 0b sampled question is a stage 0 sampled question, and **no turn forgotten in stage 0b was
  forgotten in stage 0**. The stage 0 sample is recomputed in-process, and the result file lists it
  (`excludedSampledQuestionIds`); `summarize.py` refuses to tabulate unless that list equals stage
  0's committed `sampledQuestionIds` and the new sample is disjoint from it.
- **Sample size unchanged.** 10 % (rounded up) of the whole eligible list, as in stage 0 (16 on
  LongMemEval-S, 48 on LoCoMo-10), now drawn from the fresh pool. If the fresh pool were smaller than
  that, the harness stops; that would be the result.
- **Second dataset.** LongMemEval-S, the second dataset stage 0 used, is run under the same
  procedure. Every LongMemEval-S question is its own segment and store, so the 16 stage 0b segments
  are 16 haystacks stage 0 did not measure (haystack sessions can recur across LongMemEval-S
  questions; each segment is still measured in its own fresh store). It decides the leak clause
  only; its collateral population is empty by construction.
- **Data files and hashes** unchanged from stage 0: LongMemEval-S sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`, LoCoMo-10 sha256
  `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4` (read from outside the
  repository, never copied into it). The harness records both hashes in every result file.

## Everything else carried over unchanged from stage 0

Segmenting, eligibility, the forget mechanism (`MemoryStore.retireSelected` with a `FORGOTTEN`
claim on every gold turn of every sampled question), the two tier configurations, the verbatim
summariser, the feature-hashing embedder, recall settings, the six arms and their exact definitions,
and every metric of stage 0 (they are still emitted under their stage 0 names and tabulated as
secondary). See the stage 0 README, sections "Control record", "Arms" and "Metrics". The arms are the
stage 0 harness code (`memory-bench/.../DerivedLeakSweep.java`), unchanged except for two additive
changes made in this record:

1. sampling is selectable by the system properties `leak.seed` and `leak.excludeSeed` (Gradle
   `-PleakSeed`, `-PleakExcludeSeed`); with neither set the sample is stage 0's;
2. the stage 0b split above is added as new keys (`expected*`, `evidenceCollateral*`); no stage 0
   key changes meaning.

Both are covered by unit tests in `DerivedLeakSweepTest` (fixture with a known answer, and sampling
checks).

## Stages, in order

Each stage refuses to run before the previous stage's artifact exists (`run.sh`). Raw output and the
log of each stage are committed and pushed before the next stage starts.

1. **Reproduction gate** (`run.sh gate`, `raw/result-gate-off.json`). Stage 0's `off` arm on stage
   0's sample, with this record's harness. Every key in stage 0's `raw/result-stage0.json` for `off`
   (both datasets, both tiers) and every dataset note must be equal (`summarize.py --gate`). If any
   differs, the run stops and the difference is the result. Only `off` is run on stage 0's sample:
   `off` loses nothing, so this does not re-score stage 0's failing arms.
2. **Controls** (`run.sh controls`): `off`, `flag`, `retire-exclusive` on the stage 0b sample.
3. **B** (`run.sh b`), 4. **C** (`run.sh c`), 5. **A-excise** (`run.sh a`), each on the stage 0b
   sample.

Then `python3 summarize.py > results.md` and the result section below. `results.md` is generated and
never edited by hand.

## What the data cannot test, stated before the run

- Everything stage 0 listed still holds: synthetic forgets, verbatim summariser, hashing embedder, no
  reader, judge or accuracy; LongMemEval-S has no collateral population.
- LoCoMo-10's conversations and non-sampled questions are shared with stage 0 (above). This run is
  fresh in its forget targets, not in its conversations.
- A pass under a verbatim summariser is necessary, not sufficient (stage 0, and
  `memory-research/research/summaries-vs-facts-2026-11-08.md` §4.4). Stage 1 (model summariser,
  citation accuracy) and stage 2 (token-matched retrieval) are not run here.

## Machine and reproduction

i7-9750H (6 cores, 12 threads, AVX2, no AVX-512), 32 GiB, macOS 26.6.2, OpenJDK 25.0.3 (Temurin).
Deterministic: no model, no network, no clock read. Another benchmark shares the laptop; nothing
here is timed and no timing claim is made.

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-11-08-derived-leak-stage0b/run.sh gate
...                                                                              run.sh controls|b|c|a
python3 benchmark-results/2026-11-08-derived-leak-stage0b/summarize.py > results.md
```

## Result (added after the run)

Everything below repeats `results.md`, which `summarize.py` generates from `raw/`; nothing is typed
from memory.

**Reproduction gate: passed.** `raw/result-gate-off.json` (harness at commit `07a8642`, the commit
that froze this protocol) equals every key stage 0 recorded for `off`, on both datasets and both
tier configurations, and every dataset note (`summarize.py --gate`).

**Commits.** The runs were made on the branch before it was rebased onto `main` for the pull
request; the `raw/*.commit` files name the pre-rebase commits. The protocol commit `07a8642` became
`97ea852` after the rebase. Between the two, `DerivedLeakSweep.java`, `memory-core`, `memory-api` and
`memory-store-embedded` are byte-identical (the rebase brought in only other bench harnesses). The
pre-rebase history is kept on the branch `bench/267-stage0b-prerebase` (tip `d7d8d8a`).

**Sample checks: passed.** On both datasets the in-process stage 0 sample equals stage 0's committed
`sampledQuestionIds`, and the stage 0b sample is disjoint from it, with the same size (16 and 48).
LongMemEval-S: fresh pool 139 of 155 eligible (0 excluded for a shared gold turn). LoCoMo-10: fresh
pool 417 of 479 (14 excluded for sharing a gold turn with stage 0's 51 forgotten turns).

**Rule check (stage 0b rule, as frozen above): B, C and A-excise pass; `off`, `flag` and
`retire-exclusive` fail.**

| arm | leak k=all, both datasets, both tiers | LoCoMo-10 stage 0b collateral k=all minus off | expected loss k=all (LoCoMo-10, server / fine) | rule |
|---|---|---|---|---|
| off, flag, retire-exclusive | 16/16 and 48/48 | +0.00 pts (0 of 395) | 0 of 8 / 0 of 8 | fail (leak) |
| B (`b-rederive`) | 0 | +0.00 pts (0 of 395) | 3 of 8 / 3 of 8 | pass |
| C (`c-router`) | 0 | +0.00 pts (0 of 395) | 3 of 8 / 3 of 8 | pass |
| A-excise (`a-excise`) | 0 | +0.00 pts (0 of 395) | 3 of 8 / 3 of 8 | pass |

**What it says, and what it does not.**

- On a forget set disjoint from stage 0's, the three designs again stop serving every forgotten
  answer (leak 0 at k=all and k=10; forgotten text served 0; answer with no live carrier 0), and
  none of them loses a single answer whose gold evidence still has a live turn: 0 of 395 at k=all in
  both tier configurations. Every k=all loss (3 per cell) is of a question whose every gold turn was
  forgotten. Live-source coverage loss is 0 everywhere.
- **The correction did not decide this verdict.** On this sample the stage 0 definition (kept as a
  secondary column) gives 3 of 403 = 0.74 % for B, C and A-excise against `off`'s 0.00 %, which is
  also within `off` + 1 point. So the stage 0b sample would have passed these three arms under the
  stage 0 rule as well. What the stage 0b definition adds is that the passing margin does not depend
  on how many questions happen to rest entirely on the forgotten turns (here 8, giving 3 expected
  losses; on its own sample stage 0 lost 7 answers whose only raw carriers were forgotten turns, which this record does not reclassify). Stage 0's verdict on stage 0's sample is
  unchanged and is not re-scored.
- **k=10 (reported, not in the rule).** Stage 0b collateral at k=10 on LoCoMo-10: B and A-excise
  lose 4 of 395 (1.01 %, server) and 2 of 395 (0.51 %, fine); the router 1 (0.25 %) and 0. These are
  losses from the top 10 with a live gold turn remaining; at a fixed 10-unit budget a re-derived
  summary changes length and rank, so this is a retrieval-budget effect, not removed content
  (coverage loss is 0). Stage 2 (token-matched) is where that question belongs.
- **Costs are as in stage 0.** B makes one summariser call per affected summary (62 and 62 on
  LongMemEval-S, 109 and 118 on LoCoMo-10, server and fine); A-excise makes 0, with 0 mapping or
  verify failures, which is guaranteed with a verbatim summariser. One LoCoMo-10 fine summary had no
  live input left and was retired with no replacement under B and A-excise.
- **The router at a fixed budget** (not budget-matched): LoCoMo-10 gold in the top 10 after the
  forget 60.55 % / 55.83 % against `off`'s 87.59 % / 93.30 % (server / fine), at about 1,300 against
  18,400-50,200 mean served characters for the text-serving arms.
- `retire-exclusive` retired 1 exclusive summary on LoCoMo-10 fine (its `exclusive` leak count is 0
  against `off`'s 2); its leak stays 48/48 through shared summaries, as in the control.
- LongMemEval-S has no collateral population (0 of 0): no data, as stated before the run.

**Not run, or not measured here.** No reader, judge or accuracy. No model summariser (stage 1:
citation accuracy, which A-excise depends on, and B's cost with a real model). No token-matched
retrieval comparison (stage 2). LoCoMo-10's conversations are shared with stage 0. No production
code or default changed; adopting a design is the owner's decision.
