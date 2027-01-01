# Object-domain agreement: labels from the published relation templates (#53)

This protocol is frozen before any count is computed under it. It is the label step of the #53/#54
follow-up and replaces the null labelling method of `2027-01-01-domain-agreement-labels`. That
method gave span-dependent templates. See its README, amendment A1.

There is no inference, no hosted call, no default change and no timing.

## Inventory

`mquake-relations.json` holds 37 Wikidata relations, each with the one cloze prompt MQuAKE-CF-3k-v2
states it with (for example `P27: {} is a citizen of`).
- `inventory.py` derives it from the pinned public file (MIT licence; commit, path and SHA-256 are
  in the script).
- The inventory was counted before freezing: 37 relations, one prompt each. Nothing about this
  record's extractions or chunks was looked at under it.
- FactConsolidation's statements are such prompts completed with a subject and an object. This is
  believed from the statement forms and from #812's 25-template census. Whether it holds is what
  the match rate below reports.

## Labels

1. **Statements.** As in the v1 record (`labels.statements`): numbered lines, one trailing period
   removed, edge lines and conflicting numbers dropped.
2. **Statement relation.** A statement matches a prompt when the whole statement equals the
   prompt, with `{}` as a non-empty subject, followed by a space and a non-empty object. Matching
   is on the raw statement text.
   - A statement that matches more than one prompt is ambiguous and dropped.
   - A statement that matches none is reported as unmatched.
   - The statement's subject and object are the captured texts, normalised as in #812 (`norm`).
3. **Support.** A fact is supported forward when its normalised subject equals the statement's
   subject and its normalised object equals the statement's object. It is supported inverse when
   the two are swapped. There is no substring or span matching: an extractor span that differs
   from the entity is unsupported, not a different relation.
4. **Label.** The relation id plus orientation, for example `P27` or `P27^-1`. A fact supported by
   statements of more than one label is ambiguous.
5. **Eligibility and pairs.** #812's rule, unchanged: one label, at least three distinct
   supporting statements, no ambiguous observation. Same label means must-merge; different labels
   mean must-not-merge.
   - A predicate observed both forward and inverse for one relation is **orientation-mixed**. It is
     ineligible under the rule, and it is reported as its own class.

## Scoring and decision rule

Unchanged from the v1 record:
- #812's six cohorts' retained plans, all 21 thresholds, #812's `oracle` and `score`
- direct and transitive forbidden fusions, and must-merge recall
- the pass condition: both label sets nonempty, zero forbidden fusions, recall at least 0.5, and
  at least 80% of the plan's moving claims carry a labelled predicate

Also reported:
- statements matched per relation, unmatched statements, and ambiguous statements
- eligible predicates under #812, v1 and v2
- orientation-mixed predicates per cohort
- each of #812's 25 inventory relations mapped to the MQuAKE relation its statements match. A
  relation mapping to more than one id, or to none, is listed.

A pass is still only a candidate for the held-out extraction. It never turns domain agreement on by
default.

## What this cannot say

- It covers one dataset and one sample, the first 20 chunks of the 32k context, extracted without
  feedback.
- The relation of each statement comes from the generator's templates, not from human
  adjudication of what the extractor meant.
- A fact whose subject or object the extractor rewrote gets no label.

## Amendment A1 (after the frozen result, so post hoc)

Under the frozen rule, 407 statements matched more than one relation and were dropped. Nearly all of
them came from one degenerate published prompt, P1308 `The {} is`, which matches every
"The ... of X is Y" statement.

A1 adds a sensitivity arm: among matching prompts, the one with the most literal text wins, and a
tie stays ambiguous. Both arms are reported. The frozen verdict is not replaced.

## Amendment A2 (from review, post hoc)

Review of the v1 record found that orientation mixing does not always mix object domains. Spouse
(P26, which Wikidata gives a symmetric constraint) is the same relation in both directions.

This protocol had already been frozen and run when that review arrived, so the split enters here
as a reported count, not a frozen rule. Each predicate is reported as orientation-mixed, and
separately as mixed through an asymmetric relation (any relation other than P26). Eligibility,
pairs, scoring and verdicts are unchanged.
