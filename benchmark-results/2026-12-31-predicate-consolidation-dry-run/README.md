# Predicate consolidation dry run on FactConsolidation claims: the listing (#54)

This lists every merge the production dry run proposed over six FactConsolidation extraction
cohorts, at 21 domain-agreement thresholds, with its evidence counts. Nothing was applied. The
plans are the ones the real Memory facade returned in
[`2026-12-30-domain-agreement`](../2026-12-30-domain-agreement/README.md) (#812). That record has
already checked them against an independent oracle. This record only lists them.

- [table.md](table.md): one row per cohort and threshold. Columns: merges, claims that would move
  key, supersessions that would start and stop firing, predicates and keys before and after, and
  the safety screen's forbidden fusions and must-merge recall.
- [merges.md](merges.md): every proposed merge. Each shows its target, every member with its
  claim and subject counts and its source relation label (or `unlabelled`), the shared subjects,
  and the keys before and after.
- [listing.json](listing.json): the same counts, machine-readable.

[PROTOCOL.md](PROTOCOL.md) was committed before the listing was generated. Amendment A1 there was
added after it, and is post hoc.

## What the listing shows

The dry run does reduce fragmentation, as the plans themselves count it. At the one
threshold #812's screen passed (Gemma 3 4B, 0.10), distinct predicates go 141 -> 77 and keys
821 -> 793. 265 claims would move key, 36 supersessions would start firing and 8 would stop.

The screen's "zero forbidden fusions" covers few of those merges (A1, post hoc):

- At Gemma 0.10, 18 of the 19 proposed merges have a member the label set does not cover.
- 194 of the 265 moving claims carry such a predicate.
- The screen could not count these merges either way. Some join relations whose names say they
  differ, for example `chairperson` with `produced-by`, `head-of-state` with `university-where`,
  and `headquarters-located-in` with `died-in`, `founded-in` and `worked-in` (merges.md, Gemma
  at 0.10).
- No label was added to call them wrong, so the screen's count of zero stands as computed.
- Every threshold with zero forbidden fusions and at least one merge, in every cohort, has at
  least one merge with an unlabelled member. Even at threshold 1.00, identical object sets join
  `leadership` with `marriage` (Gemma).

This is why the screen's pass is not a recommendation. It agrees with #812, which says a passing
retrospective screen does not establish safety. It adds that most of what the passing plan would
do lies outside what the screen could see.

## What this does not show

- Nothing was applied. "After" is each plan's projection.
- No conflict-resolution accuracy after an applied pass. That is #54's benchmark goal, and it
  needs a reader run.
- One dataset: the first 20 chunks of the 32k context, extracted without known relations fed back.
- Whether any particular merge is right or wrong. The source relation labels are #812's
  template-derived ones. `unlabelled` means "not covered", not "wrong".

Regenerate without Java, inference, network or external data:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2026-12-31-predicate-consolidation-dry-run
```

`test_listing.py` checks the listing against a fixture plan set. It covers the counts carried from
a plan, the screen row placed beside it, the labelled and unlabelled members, and refusal of a
changed plans or labels file or of a missing screen row.
