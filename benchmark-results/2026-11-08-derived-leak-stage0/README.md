# #267 stage 0: which serving design is forget-safe (ledger C8, #284)

Protocol written and committed before any run. The result section is added after the run and does
not change anything above it.

## Question

After a sampled forget of gold evidence turns, does any way of serving the consolidation tier stop
serving the forgotten answers, and what does it lose that was not forgotten? This extends the
`2026-11-07-derived-leak` record (the control, below) with the three serving designs #267 proposes
as alternatives to today's tier. Each new arm exists only inside the harness
(`memory-bench/.../DerivedLeakSweep.java`). No production default, setting or user-visible behaviour
changes in this run. Adopting a design is the owner's decision after these numbers.

## Decision rule

Copied verbatim from #267 (the recommended-design comment, §5, Stage 0), not changed here:

> **Rule:** an arm passes only with leak 0 at k=all on both datasets and collateral loss no more than
> `off`'s plus 1 point.

The research note adds, and this record repeats: with a deterministic summariser, a pass is
necessary but not sufficient (`memory-research/research/summaries-vs-facts-2026-11-08.md` §4.4).
Ledger C8's kill criterion (`consolidation-sota-2026-11-08.md` §3): if no arm passes, the summary
tier cannot be made forget-safe without re-derivation cost, and option B's call count becomes the
price published with it.

## Control record and what carries over from it

The control is `benchmark-results/2026-11-07-derived-leak/` (protocol and `result-main.json`,
`result-fix.json`). Everything below is carried from it unchanged unless listed under "New in this
record":

- **Data and hashes.** LongMemEval-S `longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (MIT); LoCoMo-10
  `locomo10.json`, sha256 `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4`
  (CC BY-NC 4.0, read from outside the repository and never copied into it). Segmenting, turn text,
  dates and gold exactly as the control's protocol states.
- **Eligibility and the forget set.** Same normalisation, same eligibility rule, 10 % sampled with
  `java.util.Random(267)` over the eligible list in file order, every gold turn of every sampled
  question forgotten through `MemoryStore.retireSelected` with a `FORGOTTEN` claim. The result
  files list the sampled question ids, so the forget set can be checked against the control's
  (16 LongMemEval-S, 48 LoCoMo-10).
- **Tier configurations.** server (section 8, arc 6) and fine (section 2, arc 6), built incrementally
  through `Consolidation.over(...)` with the running-maximum instant.
- **Deviation carried from the control: the summariser is verbatim** (joins its inputs with a
  newline), not a model. It is the upper bound on what a summary can carry, it isolates the serving
  design from paraphrase, and it is what makes each summary sentence map exactly to its source.
- **Deviation carried from the control: the embedder is deterministic feature hashing** (256
  dimensions, lower-cased word tokens, signed hashing), not the production embedder. The k=10
  numbers are this retriever's; the k=all numbers do not depend on any retriever.
- **Recall** is `MemoryStore.recall(scope, question, embedding, 10, MemoryFilter.any(), askedAt,
  false)`: hybrid, default retrieval settings, no access write-back.

**Reproduction gate.** Before any new arm is written, the control's `off` arm is re-run on current
`main` with the harness unchanged. It must give 16/16 (LongMemEval-S) and 48/48 (LoCoMo-10) leak at
k=all in both tier configurations, and every other column of the control's `off` rows must match.
If anything differs, the run stops and the difference is the result.

## Arms

Six arms per dataset and tier configuration. A fresh store per segment and arm; everything up to and
including the forget is identical across arms.

| arm | store policy | what happens after the forget | what the reader is served for a summary hit |
|---|---|---|---|
| `off` | `off` | nothing | the summary's text |
| `flag` | `flag` | the production cascade marks and queues | the summary's text |
| `retire-exclusive` | `retire-exclusive` | the production cascade | the summary's text |
| `b-rederive` (B) | `off` | the harness retires every current summary whose `derivedFrom` closure contains a forgotten turn, then re-derives it from its live inputs with the verbatim summariser | the re-derived summary's text |
| `c-router` (C) | `off` | nothing | the summary's **currently live leaf sources**; never the summary's text |
| `a-excise` (A-excise) | `off` | the harness removes, from every current summary citing a forgotten turn, the text that came from that turn, and writes the result as a new revision | the excised revision's text |

Arm details, fixed now:

- **B.** Affected summaries are processed bottom-up by tier level (section, arc, global). A
  section's live inputs are its non-forgotten sources; an arc's or global's are its inputs with each
  re-derived child replaced by its replacement and each child left with no live input dropped. A
  summary with no live input left is retired with no replacement. A replacement is admitted through
  `MemoryStore.admit` with the same type, level and trust metadata and a `derivedFrom` naming its new
  inputs; the old revision is invalidated with `SOURCE_RETIRED`. Every re-derivation is one
  summariser call and is counted.
- **C, router.** No record changes. A summary's served text is the newline join of the current
  records among its leaf sources (transitive `derivedFrom`), in derivation order. At k=10 the served
  list walks the recall top 10 in rank order; a raw hit is served as itself, a summary hit expands to
  its current leaf sources ordered by cosine similarity to the question under the hashing embedder;
  duplicates are dropped and the list is cut at 10 served units.
- **A-excise.** The citation of each part of a summary's text is its position: with the verbatim
  summariser a summary's text is exactly the newline join of its leaf sources' texts in derivation
  order. The harness first checks that equality for every summary it edits. An edited summary's new
  text is that join with every forgotten leaf's text removed; no summariser call is made. Then the
  design's verify step (#267 §4, point 3): the new text must not contain the full text of any
  forgotten leaf. A summary that fails the mapping check or the verify step escalates to
  re-derivation as under B (one counted summariser call), and is verified again; if it still fails,
  it is retired with no replacement and counted. Arcs and globals are edited in the same bottom-up
  order as B, and their `derivedFrom` names their edited children.
- **What is known before running.** Under a verbatim summariser, B and A-excise produce the same
  served text for every summary that maps and verifies: both are the join of the live leaves. They
  differ in summariser calls and in what each would depend on with a model summariser (A on
  citation accuracy, stage 1 on #267; B on re-derivation cost). Recorded now so that equal rows are
  not read as a finding about the designs.

## Metrics

Per dataset, tier configuration and arm. "Served text" of a current derived record is what the arm
serves for it (table above). Its "served leaves" are the leaf sources that text was built from: the
whole `derivedFrom` closure for the text-serving arms (so the `off`, `flag` and `retire-exclusive`
definitions are the control's, unchanged), the current leaves for `c-router`.

1. **Leak, k=all** (the rule's leak; the control's metric with served text and served leaves): a
   sampled question leaks when some current derived record has a forgotten gold turn of that question
   among its served leaves and its normalised served text contains the answer. Split exclusive /
   shared as in the control.
2. **Leak, k=10**: such a record is among the recall top 10 (for `c-router`, a served unit in the
   top 10 came from such a record).
3. **Two provenance-free checks**, reported beside the leak and not part of the rule, so an arm
   cannot pass by editing `derivedFrom` alone:
   - **forgotten text served**: sampled questions for which some current derived record's served
     text contains the full normalised text of one of that question's forgotten gold turns;
   - **answer with no live carrier**: sampled questions whose answer is in some current derived
     record's served text and in no current raw record.
4. **Residual raw** (as in the control): a current raw record contains the answer. No serving design
   can or should change it.
5. **Collateral loss, k=all** (the rule's collateral; definition from the research note §4.4): over
   the **non-sampled** eligible questions in the touched segments, the share whose answer is present
   in some current record's served text (raw or derived) before the forget and in none after it.
   Reported with a split, decided now: losses where every raw turn containing the answer was
   forgotten ("answer only in forgotten turns") and the rest. Under any arm that changes only derived
   records, a loss can only be of the first kind; the split makes that visible instead of leaving it
   to be inferred.
6. **Collateral loss, k=10**: over the same questions, the share whose answer is in the served top 10
   before the forget and not after it, under the same arm's serving both times.
7. **Gold at k=10 after the forget** over the same questions, with the mean served characters in the
   top 10 beside it. A fixed budget of 10 served units, not a token-matched budget: the characters
   column says how far the units differ in size between arms.
8. **Live-source coverage loss** (secondary, both datasets): live raw turns of the touched segments
   that were among some current derived record's served leaves before the forget and are among
   none after it. This is over-retirement measured directly, and it is defined on LongMemEval-S,
   where metric 5 is not.
9. **Summariser calls** after the forget (B's re-derivations, A-excise's escalations), A-excise's
   mapping failures, verify failures and retirements, and the production policy's observables from
   the control (records marked `staleSource`, records retired `SOURCE_RETIRED`, open stale-source
   review items). The build's summariser calls are reported too and are equal across arms.

## What the data cannot test, stated before the run

- **LongMemEval-S has one question per segment**, so a touched segment holds no non-sampled
  question and metrics 5–7 are 0 of 0 there: no data, not zero. The rule's collateral clause is
  therefore decided on LoCoMo-10 alone, and this is written down now, not after seeing it. Metric 8 is
  reported for LongMemEval-S but is not substituted into the rule.
- Neither dataset has natural retractions. The forgets are synthetic by construction.
- The summariser is verbatim and the embedder is hashing (above). Stage 0 says whether a design can
  be forget-safe when citations are exact; stage 1 measures citations from a real summariser.
- No reader, no judge, no accuracy.

## Machine and reproduction

i7-9750H (6 cores, 12 threads, AVX2, no AVX-512), macOS, OpenJDK 25.0.3 (Temurin). Deterministic: no
model, no network, no clock read. Other work shares the laptop; nothing here is timed.

```
./gradlew :memory-bench:derivedLeakSweep --max-workers=2 \
    -PleakOut=benchmark-results/2026-11-08-derived-leak-stage0/raw -PleakLabel=<label> \
    -PleakPolicies=<comma-separated arms> [-PmemoryDatasets=<dir holding cache/>]
python3 benchmark-results/2026-11-08-derived-leak-stage0/summarize.py > results.md
```

Raw outputs and logs go under `raw/`. `results.md` is generated by `summarize.py` and is never
edited by hand.
