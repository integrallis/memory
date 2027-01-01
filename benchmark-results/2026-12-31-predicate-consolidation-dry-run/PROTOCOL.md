# Predicate consolidation dry run on FactConsolidation claims: the listing (#54)

Frozen before the listing was generated. This derives a listing from plans the production dry run
already returned. It makes no new preview, no inference call, no hosted call and no default change,
and applies nothing.

## Input

`../2026-12-30-domain-agreement/published-1/plans.json.gz`: the plans the real Memory facade's
`previewPredicateConsolidationByDomainAgreement` returned for six S1 extraction cohorts (first 20
chunks of FactConsolidation's 32k context) at thresholds 0.00, 0.05, ..., 1.00. That record's
`report.py` has already checked every plan's merges, member evidence counts, key moves and totals
against an independent oracle. The listing refuses a plans file whose SHA-256 differs from that
attempt's `manifest.json`. It takes the forbidden-fusion and must-merge counts from that record's
generated `summary.json`, and recomputes none of them.

## What is listed, per cohort and threshold

- merges proposed; claims that would move key; supersessions that would newly fire and that would
  stop firing
- fragmentation as the plan's own totals state it: distinct predicates and distinct
  `(subject, predicate)` keys, before and after
- forbidden fusions and must-merge recall from the safety screen, beside the plan
- for every merge: the target, each member with its claim and subject counts, the shared subjects,
  and the keys before and after

Every threshold is listed. None is selected and none is endorsed: #812's screen passed only one
cohort at one threshold, on one dataset.

## What this cannot say

- Nothing was applied. "After" is the plan's projection, not an observed store.
- No conflict-resolution accuracy after an applied pass: that needs a reader run (#54's benchmark
  goal), which stays open.
- One dataset and one sample: the first 20 chunks of the 32k context. The extractions were
  stateless, with no known relations fed back.

## Amendment A1 (after the first generated listing, so post hoc)

The first listing showed merges at the screen's passing threshold (Gemma 3 4B, 0.10) that join
relations with different meanings. Examples are `chairperson` with `produced-by`, and
`headquarters-located-in` with `died-in` and `founded-in`. #812's label set did not cover most of
those members: 24 of Gemma's 141 predicates are eligible for a label. So the screen could not
count them as forbidden. The listing therefore also reports, from #812's own `labels.json.gz`,
with no label added or changed:

- each merge member's source relation label, or `unlabelled`
- per plan: how many merges have at least one unlabelled member, and how many claims that would
  move key carry an unlabelled predicate

This amendment was written after the listing was seen. It adds a column and does not change any
count above. It is reported as a post-hoc observation, not as a pre-registered test.
