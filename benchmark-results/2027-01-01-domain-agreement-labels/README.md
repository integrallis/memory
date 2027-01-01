# Object-domain agreement: wider source-grounded labels (#53)

**A null for this labelling method.** [PROTOCOL.md](PROTOCOL.md) was frozen before any count. Its
rule recovers statements #812 lost and labels facts in either orientation. It supports far more
facts, but it gives *fewer* eligible predicates, and no cohort has a passing threshold:

| Cohort | Eligible predicates (#812 -> wider) | Supported facts (wider) | Positive / negative pairs | Passing thresholds |
|---|---:|---:|---:|---|
| google-gemma-3-4b-it | 24 -> 10 of 141 | 741 of 975 | 1 / 44 | none |
| smollm3-3b | 7 -> 4 of 464 | 250 of 1435 | 0 / 6 | none |
| granite-4.1-3b | 15 -> 15 of 53 | 203 of 252 | 1 / 104 | none |
| qwen3-1.7b | 27 -> 14 of 262 | 998 of 1269 | 1 / 90 | none |
| qwen3.5-2b | 0 -> 0 of 5 | 0 of 55 | 0 / 0 | none |
| qwen3.5-4b | 35 -> 18 of 81 | 1381 of 1424 | 1 / 152 | none |

These rows are copied from the generated [table.md](table.md), which also has every threshold's
verdict and the A1 counts. [summary.json](summary.json) has every predicate's observed templates,
every pair and every plan's coverage. The #812 inventory's consistency check found no relation
producing more than one masked template.

## Why the method fails (amendment A1, post hoc)

A masked template depends on where the extractor drew the object span. With object "religion of
X", the template is `{S} is affiliated with the {O}`, not
`{S} is affiliated with the religion of {O}`. So the frozen rule splits one source relation by span
boundary, and most predicates end up with more than one label. The verdicts above are computed and
stand. They say this rule cannot label the set. They do not say domain agreement can never work.

A1 also counts, for the predicates #812 found eligible, how many the wider support observes with
more than one template, and how many of those are **orientation-mixed**: the same template in
both directions.

| Cohort | #812 eligible | More than one wider template | Orientation-mixed |
|---|---:|---:|---:|
| google-gemma-3-4b-it | 24 | 23 | 20 |
| smollm3-3b | 7 | 5 | 4 |
| granite-4.1-3b | 15 | 5 | 2 |
| qwen3-1.7b | 27 | 18 | 15 |
| qwen3.5-2b | 0 | 0 | 0 |
| qwen3.5-4b | 35 | 23 | 22 |

Orientation mixing is a real defect, not an artifact. An extractor that writes both
`(person, affiliated-with, religion)` and `(religion, affiliated-with, person)` under one predicate
gives that predicate an object domain of people and religions at once.

#812's labeller matched only the forward direction, so it dropped the inverted facts as
unsupported and could not see this. At Gemma, 20 of the 24 predicates its passing screen rested on
are mixed in this way. Each predicate's domain is still the set of objects it was extracted with,
in whichever direction. So #812's overlaps are what the production signal would see, but its
labels describe only the forward half of each predicate.

## Correction to A1 (from review)

"Gives that predicate an object domain of people and religions at once" holds for relations whose
direction matters. It does not hold for spouse: `{S} is married to {O}` is symmetric (Wikidata P26
carries a symmetric constraint), so a predicate mixed only through it keeps one domain, people.

| Cohort | Orientation-mixed | Through an asymmetric relation | Only through spouse |
|---|---:|---:|---:|
| google-gemma-3-4b-it | 20 | 18 | 2 (`married`, `spouse`) |
| smollm3-3b | 4 | 4 | 0 |
| granite-4.1-3b | 2 | 2 | 0 |
| qwen3-1.7b | 15 | 14 | 1 (`married`) |
| qwen3.5-2b | 0 | 0 | 0 |
| qwen3.5-4b | 22 | 21 | 1 (`spouse`) |

These rows are from [table.md](table.md). So the Gemma figure above is 18 of the 24 predicates
behind #812's pass whose object domains mix two sides, not 20.

## What this does not show

- One dataset, one sample (the first 20 chunks of the 32k context), and extraction without
  feedback.
- Masked templates are data-derived, not human adjudication.
- A1's orientation count is descriptive. It does not test whether merging an orientation-mixed
  predicate changes an answer.

## Next

A labelling rule that does not depend on extractor spans needs each statement's relation from the
statement itself. FactConsolidation's statements come from a published knowledge-graph template
set. Taking every relation's template from that published source, rather than the 25 in #812's
inventory, would give every statement a relation independent of extraction.

That is a new protocol. It is frozen before it is run, it separates orientation, and it reports the
mixed predicates as their own class. Only then does the held-out extraction (step 2) proceed.

Regenerate without Java, inference, network or external data:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2027-01-01-domain-agreement-labels
```

`test_labels.py` checks the labeller against fixtures:

- numbered statements with inner and doubled periods
- an edge line
- a number seen twice
- whole-token spans, and a subject seen twice
- orientation in the label
- eligibility, pairs, and an ambiguous fact as the only disqualifier
- the inventory consistency check
- orientation mixing
- the coverage floor
