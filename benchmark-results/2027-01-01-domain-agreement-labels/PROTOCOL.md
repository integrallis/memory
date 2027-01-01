# Object-domain agreement: wider source-grounded labels (#53)

This protocol is frozen before any new label, count or score is computed. It is step 1 of the #53/#54
follow-up:

1. labels (this record)
2. a held-out extraction
3. the sweep on it
4. the local-reader CR arm

There is no new inference, no hosted call, no default change and no timing.

## Why

#812's screen (`2026-12-30-domain-agreement`) labels only 24 of Gemma 3 4B's 141 predicates. The
#54 listing (`2026-12-31-predicate-consolidation-dry-run`, amendment A1) showed that 18 of the 19
merges in the one passing plan have a member outside the label set, so "zero forbidden fusions"
says little about that plan. Reading #812's labeller (`analysis.py`, `native_statements`) shows three
causes. They were found from code and from the first chunk's opening lines, not from counts:

- Statements are cut at the first period (`[^.]*?\.`). "Scientology was founded by L. Ron
  Hubbard." and "QuickTime was developed by Apple Inc.." are lost.
- A statement yields a label only when one of 25 inventory templates matches it.
- Subject and object must match in the statement's own order, so an inverted extraction gets no
  label.

## Inputs (pinned in `inputs.json`)

- The same six S1 extraction outputs and the same source chunks as #812 (dataset revision
  `7ea066982b140a19337e17e60d45d4076e042faf`, first 20 chunks of the 32k context).
- The production plans #812 retained (`published-1/plans.json.gz`) for all 21 thresholds per
  cohort. #812's `report.py` has already checked them against its oracle. No Java is re-run.
- #812's `analysis.py` is pinned by SHA-256. Its `oracle` computes the components, and its
  `native_statements` and `labels` give the old label set for comparison.

## New labels (the only rules that change)

1. **Statements.** Each line of a chunk matching `^(\d+)\. (.+)$` is one statement, with exactly
   one trailing period removed.
   - The first line of a chunk is skipped unless it carries a number. The last line is skipped
     unless a newline follows it, because chunk edges cut lines.
   - A statement number that appears twice in one chunk with different text makes both
     ambiguous, and neither is used.
2. **Support.** A fact is supported by a statement when the normalised subject and the normalised
   object each occur exactly once in the normalised statement, as whole-token spans that do not
   overlap. Normalisation is #812's `norm`: lower case, `[\W_]+` to a space, whitespace collapsed.
3. **Relation label.** The label is the normalised statement with the subject span replaced by
   `{S}` and the object span by `{O}` (the masked template).
   - Orientation is part of the label, so `{S} was founded by {O}` and `{O} was founded by {S}` are
     different relations.
   - A fact supported by statements with more than one masked template is ambiguous.
4. **Eligibility** is #812's rule, unchanged: one label over all supported observations, at least
   three distinct supporting statements, and no ambiguous observation.
   - Must-merge means same label; must-not-merge means different labels.
   - No predicate is renamed and no label is written by hand. Predicate spelling and object-domain
     overlap never choose a label.

**Consistency check, reported and not tuned.** Every statement one of #812's 25 templates matches
must yield exactly one masked template per inventory relation. If one inventory relation yields two
masked templates, the generator has more than one phrasing for it. The record then reports that
split, because it would turn a true same-relation pair into a false must-not-merge (a conservative
error).

## Scoring

All 21 retained plans per cohort are re-scored under the new labels with #812's `oracle` and
metric: direct and transitive forbidden fusions, and must-merge recall. Also reported:

- eligible predicates and supported facts, old labels against new
- per plan, the merges with an unlabelled member and the moving claims with an unlabelled predicate
  (as in the #54 listing's A1)

## Decision rule

A threshold passes for a cohort only if all of these hold:

- both label sets are nonempty
- zero forbidden fusions, transitive included
- must-merge recall of at least 0.5
- **new:** at least 80% of the claims that plan would move carry a labelled predicate

If the coverage condition fails, the threshold is "insufficient coverage", not a pass. This is still
a retrospective screen on one dataset. A pass is only a candidate for the held-out extraction
(step 2). It never turns domain agreement on by default.

## What this cannot say

- It covers one dataset and one sample: the first 20 chunks of the 32k context, extracted without
  feedback.
- Masked templates are data-derived, not human adjudication. A generator that phrases one relation
  two ways splits it, and the consistency check reports whether the 25 inventory relations do.
- A fact whose subject or object the extractor rewrote (a paraphrase, or a dropped word) still gets
  no label.

## Amendment A1 (after the first result, so post hoc)

Under the frozen rule, eligible predicates fell in every cohort with labels (Gemma 3 4B: 24 to 10)
even as supported facts rose. Reading the observed templates of a few predicates shows why. A
masked template depends on how much text the extractor put in the object span: with object
"religion of X" the template is `{S} is affiliated with the {O}`, not
`{S} is affiliated with the religion of {O}`. It also splits on orientation when one predicate is
extracted in both directions.

So the frozen rule conflates span boundaries with relations. Its labels are reported as computed,
and its verdicts stand as a null for this labelling method.

A1 adds one descriptive count and changes no rule. For each predicate #812 found eligible, the
record reports how many templates the wider support observes for it, and whether those include
both orientations of one template (`orientationMixed`). Orientation mixing is a real defect for
domain agreement, since one predicate used in both directions has no single object domain. The
other splits are not evidence of a second relation.

A corrected labelling rule is a new protocol, frozen before it is run, and not an edit of this one.

## Correction to amendment A1 (from review)

A1 says an orientation-mixed predicate "has no single object domain". That holds only for
relations whose direction matters. Spouse (Wikidata P26, which carries a symmetric constraint,
stated `{S} is married to {O}`) is the same relation in both directions, so a predicate mixed only
through it keeps one object domain: people.

The record now reports the split. At Gemma 3 4B, 18 of the 20 orientation-mixed predicates are
mixed through an asymmetric relation; `married` and `spouse` are mixed only through spouse. The
other cohorts are in `table.md` ("A1 correction"). Any later frozen label protocol treats mixed
predicates as symmetric or asymmetric from the start.
