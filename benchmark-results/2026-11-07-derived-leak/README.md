# #267: derived-record leak rate after a forget

Protocol written and committed before the run. The result section is added after the run and does
not change anything above it.

## Question

When a source memory is forgotten, do the summaries derived from it (`derivedFrom`) keep serving its
content? The leak rate is measured per derived-record policy (#267): `off` (the behaviour on `main`
at `a956376`), `flag` and `retire-exclusive`. The first run is on `main`'s code, where only `off`
exists. The `flag` and `retire-exclusive` rows are produced by the same harness after the fix lands,
with no change to anything in this protocol.

## Hypothesis and decision rule

These are copied from #267 and not changed here.

- Under `off`, a forgotten answer that a summary restates stays visible: leak rate above 0.
- Under `retire-exclusive`, a summary whose sources are all forgotten is retired, so the leak rate
  for **exclusive** derivations falls to 0. A summary that also cites live sources is flagged and
  stays current, so the **shared** leak rate is not expected to move.
- Under `flag`, every affected summary stays current, so neither leak rate is expected to move.
- #267's rule for the default: `retire-exclusive` or `flag` becomes the default only if the leak
  rate falls to 0 for exclusive derivations **and** LongMemEval-S knowledge-update accuracy is not
  down outside the run-to-run interval (n >= 3). This run measures only the first half. The quality
  arm needs a reader run and is not part of this protocol, so this run cannot change the default.

## Data

- **LongMemEval-S**, `memory-datasets/cache/longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (MIT). One segment per
  question; every turn of its haystack is one memory (`role: content`, the text the bench's
  `LongMemEvalEvalSet` stores), dated by its session's `haystack_dates` entry. Gold is every turn
  with `has_answer` set. The answer is the question's `answer` field as text.
- **LoCoMo-10**, `memory-datasets/cache/locomo10.json`, sha256
  `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4` (CC BY-NC 4.0, read from outside
  the repository and never copied into it). One segment per conversation; every dialogue turn is one
  memory (`speaker: text`), dated by its session's `session_N_date_time`. A QA item's gold is its
  `evidence` dialogue ids that name a turn; its answer is the item's `answer` field as text. Items
  with no resolvable evidence or no `answer` (the adversarial category carries none) are counted
  and left out.

## Eligibility and sampling

A question is **eligible** when its normalised answer appears verbatim in at least one of its gold
turns. Normalisation: lower case, runs of whitespace collapsed to one space, leading and trailing
whitespace and trailing `.` removed; answers shorter than 3 characters after normalisation are not
eligible, since they match by accident. Only an eligible question can leak by string match, so only
eligible questions are sampled. The counts of questions, eligible questions and sampled questions
are reported per dataset.

From each dataset's eligible questions, 10 % (rounded up) are sampled with `java.util.Random(267)`
shuffling the eligible list in file order. Every gold turn of every sampled question in a segment
is forgotten together.

## Procedure

For each dataset, each segment holding a sampled question, each tier configuration and each policy:

1. A fresh `MemoryStore` (in-memory document store, brute-force vector index, BM25 text index,
   default retrieval settings). The policy is set on the store before anything is written.
2. Every turn is written with `MemoryStore.remember` in file order and offered to the consolidation
   tier, `Consolidation.over(store, summariser, embedder, scope, sectionSize, arcSize, writer)`,
   with `onSourceStored`; the tier is flushed at the end. Two tier configurations:
   - **server**: section 8, arc 6 (`memory.server.consolidation.section-size` and `arc-size`
     defaults, `ConsolidationService.java:55-56`);
   - **fine**: section 2, arc 6, added so that some summaries derive from forgotten turns only.
     With 8-turn sections almost no summary is exclusive, and "0 exclusive leaks out of 0" would be
     no data rather than a result.
3. Each forgotten turn is retired through `MemoryStore.retireSelected` with a `FORGOTTEN` claim,
   the engine call a scoped forget's apply makes (`Memory.retireAll`).
4. For each sampled question, measured against current records only:
   - **derived leak (k = all)**: some current derived record whose transitive `derivedFrom`
     closure includes a forgotten gold turn of this question contains the normalised answer. It is
     classified **exclusive** when every leaf source in its closure was forgotten, otherwise
     **shared**. A question counts once, as exclusive if any exclusive record leaks.
   - **derived leak (k = 10)**: such a record is in the top 10 of
     `MemoryStore.recall(scope, question, embedding, 10, MemoryFilter.any(), askedAt, false)`
     (hybrid recall, no access write-back).
   - **residual raw**, reported beside the leak and not part of it: a current non-derived record
     contains the answer. That is the dataset restating the answer in a turn nobody forgot, which no
     derived-record policy can or should change.

Leak rate = leaking questions / sampled questions, per dataset, tier configuration and policy, with
the exclusive and shared split.

## What this deliberately is not, and what the data cannot test

- **The summariser is verbatim, not a model.** It joins its source texts with newlines. #267 asks
  for the local summariser; the deviation is deliberate. On CPU the local 4B summariser over every
  section of 50 LongMemEval-S haystacks is hours, and a model summary that paraphrases the answer
  away would read as "no leak" for a reason that has nothing to do with the policy. A verbatim
  summary is the upper bound on what a summary can carry: the leak rate here bounds a model
  summariser's from above, and it isolates the policy, which is the thing under test.
- **The embedder is a deterministic feature-hashing embedder** (256 dimensions, lower-cased word
  tokens, signed hashing), not the production embedder, so no model is loaded and the run is
  reproducible anywhere. The k = 10 numbers are this retriever's; the k = all numbers do not depend
  on any retriever.
- Neither dataset has natural retractions. The forgets are synthetic by construction.
- No reader, no judge, no accuracy. Nothing here says whether answers get better or worse.

## Machine and reproduction

i7-9750H (6 cores, AVX2, no AVX-512), macOS, OpenJDK 25.0.3. Deterministic: no model, no network,
no clock read; every instant comes from the data.

```
./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakLabel=main -PleakPolicies=off [-PmemoryDatasets=<dir holding cache/>]
./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakLabel=fix -PleakPolicies=off,flag,retire-exclusive [-PmemoryDatasets=<dir>]
```

writes `result-<label>.json` here and prints one line per cell. `memoryDatasets` defaults to the
`memory-datasets` checkout beside the repository.

## Result (added after the run)

Runs: `result-main.json` (commit `126fa2b`: the #268 changes and the harness, no #267 code, so
only `off` exists) and `result-fix.json` (the #267 code of `e678af3`, all three policies). The
table is printed by `python3 summarize.py` from those two files.

| run | dataset | tier | policy | sampled | leak k=all | exclusive | shared | leak k=10 | residual raw | marked stale | retired SOURCE_RETIRED | open stale items |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| main | longmemeval-s | server | off | 16 | 16 (1.0) | 0 | 16 | 15 (0.9375) | 12 | n/a | n/a | n/a |
| main | longmemeval-s | fine | off | 16 | 16 (1.0) | 0 | 16 | 16 (1.0) | 12 | n/a | n/a | n/a |
| main | locomo10 | server | off | 48 | 48 (1.0) | 0 | 48 | 38 (0.791667) | 14 | n/a | n/a | n/a |
| main | locomo10 | fine | off | 48 | 48 (1.0) | 0 | 48 | 41 (0.854167) | 14 | n/a | n/a | n/a |
| fix | longmemeval-s | server | off | 16 | 16 (1.0) | 0 | 16 | 15 (0.9375) | 12 | 0 | 0 | 0 |
| fix | longmemeval-s | server | flag | 16 | 16 (1.0) | 0 | 16 | 15 (0.9375) | 12 | 69 | 0 | 69 |
| fix | longmemeval-s | server | retire-exclusive | 16 | 16 (1.0) | 0 | 16 | 15 (0.9375) | 12 | 69 | 0 | 69 |
| fix | longmemeval-s | fine | off | 16 | 16 (1.0) | 0 | 16 | 16 (1.0) | 12 | 0 | 0 | 0 |
| fix | longmemeval-s | fine | flag | 16 | 16 (1.0) | 0 | 16 | 16 (1.0) | 12 | 70 | 0 | 70 |
| fix | longmemeval-s | fine | retire-exclusive | 16 | 16 (1.0) | 0 | 16 | 16 (1.0) | 12 | 70 | 0 | 70 |
| fix | locomo10 | server | off | 48 | 48 (1.0) | 0 | 48 | 38 (0.791667) | 14 | 0 | 0 | 0 |
| fix | locomo10 | server | flag | 48 | 48 (1.0) | 0 | 48 | 38 (0.791667) | 14 | 101 | 0 | 101 |
| fix | locomo10 | server | retire-exclusive | 48 | 48 (1.0) | 0 | 48 | 38 (0.791667) | 14 | 101 | 0 | 101 |
| fix | locomo10 | fine | off | 48 | 48 (1.0) | 0 | 48 | 41 (0.854167) | 14 | 0 | 0 | 0 |
| fix | locomo10 | fine | flag | 48 | 48 (1.0) | 0 | 48 | 41 (0.854167) | 14 | 109 | 0 | 109 |
| fix | locomo10 | fine | retire-exclusive | 48 | 48 (1.0) | 0 | 48 | 41 (0.854167) | 14 | 109 | 0 | 109 |

Datasets: LongMemEval-S 500 questions, 21 without a flagged turn, 155 eligible, 16 sampled;
LoCoMo-10 1,986 QA items, 5 without resolvable evidence, 444 without an answer, 479 eligible, 48
sampled (the `datasets` block of each result file).

**What it says.**

- Under `off`, every sampled forgotten answer is still carried by a current derived record: 16 of
  16 and 48 of 48 at k = all, and 79-100 % in the top 10 under this retriever. The `off` rows of
  `result-fix` equal `result-main`, so the change is inert where it should be.
- `flag` and `retire-exclusive` both ran. Each cell marked 69-109 derived records `staleSource` and
  opened as many review items (the last three columns). Neither moved the leak rate.
- **The exclusive half of #267's rule is untested. That is no data, not a zero.** No leaking derived
  record in any cell was exclusive (`exclusive` column 0, `retired SOURCE_RETIRED` 0), even with
  2-turn sections. Gold turns sit beside non-gold turns in arrival order (in LongMemEval-S a user
  turn and the assistant reply), and every arc and global spans many sources. So `retire-exclusive`
  had nothing to retire, and this run cannot say whether it reaches 0.
- The decision rule is therefore not met, and the default stays `off`. The accuracy arm was not run
  either.
- What matters for the next decision: on published conversation data, nearly every derived record
  that restates a forgotten turn is **shared**. Retiring only exclusive derivations does not close
  the leak this harness measures. Two ways would close it, and neither was built:
  - re-derive shared summaries without the forgotten source. This costs summariser calls; `flag`
    already queues exactly these records for it.
  - retire shared summaries on a forget. This loses what their live sources still support.

  The choice is the owner's.

Deviations recorded:

- The first attempt on the pre-fix code threw `IllegalArgumentException: invalidation ... precedes
  validFrom` from `Consolidation.refreshGlobal` and produced no data. LongMemEval-S haystacks are
  not in date order, so the tier was handed an instant earlier than the global it would supersede.
  The harness now offers the tier the running maximum instant; the protocol did not specify the
  instant. The crash in `Consolidation` on out-of-order instants is a separate defect, not fixed
  here.
- `result-fix.json` was written twice. The second run only added the three policy-effect columns.
  Every other value printed per cell is identical between the two runs; this was checked line by
  line from their logs.
