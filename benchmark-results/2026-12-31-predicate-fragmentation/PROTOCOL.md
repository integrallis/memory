# Predicate fragmentation inside and outside the fed-back top 80 (#52)

Frozen before any count below was computed. A retrospective count over claim sets already
committed in this repository: no inference, no hosted call, no new extraction, no default change,
no timing.

## Question

Fact extraction is offered the scope's 80 most frequent relations (`MemoryApiController.java:107`,
`KNOWN_PREDICATES = 80`, ordered by `MemoryStore.knownPredicates`, `MemoryStore.java:12385-12391`:
claim count descending, then name ascending). Relations outside that list are never offered back,
so they are where a relation can keep acquiring new spellings. Is the tail outside the top 80 more
fragmented than the head, and does it hold enough claims that widening the feedback could matter?

## Inputs

Every committed FactConsolidation claim set that records a predicate per claim. Each is a cohort,
reported separately; none is pooled.

| cohort | file | sample | extractor | feedback |
|---|---|---|---|---|
| `a11-mh_6k` | `2026-09-sota-campaign/raw/178.156.173.194/a11_journal_recovered.jsonl` | `mh_6k`, CR cell, 100 questions | gpt-4o-mini (hosted, the campaign's run of 2026-09-12) | on: the server offered known relations; the limit was 80 at the revision that committed this file (`MemoryApiController.java:96` at `460070a63`) |
| six `s1-*` cohorts | the six final S1/S1b extraction outputs listed in `../2026-12-30-domain-agreement/inputs.json` | first 20 chunks of the 32k context | six local ModelJars models | off: each chunk extracted with no known relations (`2026-11-03-local-extraction-s1/README.md`, "stateless per chunk") |

`inputs.json` pins the SHA-256 of every input. The script refuses a changed file.

Claim rows:
- a11 journal: every line with `outcome == "ADMITTED"` and a non-blank `predicate`, one per
  distinct `recordId`. Other outcomes are decisions about claims already counted.
- S1 output: every element of every chunk's `extracted` list with a non-blank `predicate`.

Predicates are taken as recorded (already through the production canonicaliser). No predicate is
renamed and no synonym is added by hand.

## Measures, per cohort

- **Head** = the first 80 predicates in the production order above, computed over the whole cohort
  (the vocabulary as it stands at the end of ingest). **Tail** = every other predicate.
- For each side: distinct predicates, claims, and claim share of the cohort.
- **Stem** of a predicate: lower-case; split on `-` and `_`; drop leading tokens in
  {is, was, were, are, be, been, being, has, had, have}; drop trailing tokens in
  {of, to, by, in, at, with, for, on, from, as, into}; join the rest with `-`; if nothing is left,
  the original predicate. This is deliberately morphological: it groups `born`/`born-in` and also
  `founded-by`/`founded-in` (different relations), and it cannot see synonymy
  (`spouse`/`married`). It is therefore neither a lower nor an upper bound on semantic
  fragmentation; it is the issue's "distinct spellings per relation stem" made mechanical.
- **Fragmentation rate** of a side = its distinct predicates / its distinct stems (1.0 = one
  spelling per stem).
- **Tail spellings with a head stem**: tail predicates whose stem is also the stem of a head
  predicate, with their claim count. These are the spellings a fed-back head relation did not
  absorb.
- The full tail is printed, predicate by predicate, with its claim count and stem.

A cohort with no tail reports an empty tail, not a rate of zero.

## Decision rule

Recommend widening the feedback beyond 80 if, in any cohort, the tail holds at least 5% of the
cohort's claims AND the tail's fragmentation rate exceeds the head's. Otherwise record "do not
widen on this evidence", with the numbers.

## What this cannot say

- It covers two of FactConsolidation's samples (`mh_6k`, and the first 20 chunks of the 32k
  context), not the eight #52 names. The other samples have no committed claim set; producing one
  needs an extraction pass (model calls).
- It does not measure the share of gold answers that depend on a tail relation: that needs each
  question mapped to the relation its answer rests on, which no committed artifact holds.
- The S1 cohorts were extracted without feedback, so their head is what feedback *would* have
  offered at the end, not what the extractor saw. Only `a11-mh_6k` ran with feedback on.
- The a11 journal is a recovered file from a box run; whether it is complete is not re-checkable
  here. It is used as committed.

A fixture with a known tail (`test_fragmentation.py`) checks the counter before any cohort is read.

## Amendment A1 (after the result was published, from review; post hoc)

The frozen claim-row rule for the a11 journal counts only `ADMITTED` lines, on the premise that
"other outcomes are decisions about claims already counted". That premise is false.
`SUPERSEDED`, `NEAR_DUPLICATE`, `SUPERSESSION_REFUSED` and `POSSIBLE_UPDATE` each store the
candidate under its own id (`AdmissionJournal.Outcome`, `AdmissionJournal.java:61-82`). In this
journal, none of the 117 `SUPERSEDED` or 70 `NEAR_DUPLICATE` record ids is also `ADMITTED`.
`EXACT_DUPLICATE` is rejected and stores nothing.

The a11 cohort is therefore reported under both readings:

- **frozen**: the rule above, unchanged
- **A1**: one claim per distinct `recordId` among lines whose outcome is one of `ADMITTED`,
  `NEAR_DUPLICATE`, `SUPERSEDED`, `SUPERSESSION_REFUSED`, `POSSIBLE_UPDATE`

The decision rule is applied under each reading. Nothing else changes: the S1 cohorts' rows,
the stem rule and the decision rule are as frozen.
