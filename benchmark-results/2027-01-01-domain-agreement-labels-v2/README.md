# Object-domain agreement: labels from the published relation templates (#53)

This labels every FactConsolidation statement with its relation, taken from MQuAKE's published
prompts rather than from extractor spans. On those labels **no cohort has a threshold that passes
the screen with coverage**, under the frozen rule or under its post-hoc amendment.

The one passing screen #812 reported (Gemma 3 4B at 0.10) does not survive. At Gemma there is at
most one positive pair to recover, and 28 (frozen) or 38 (A1) of its predicates are
orientation-mixed.

[PROTOCOL.md](PROTOCOL.md) was frozen and pushed (`d37f8d432`) before any count under it. The
[generated table](table.md) has both arms and every threshold's verdict. [summary.json](summary.json)
has every predicate, pair and plan.

## The inventory and what the frozen rule did with it

`mquake-relations.json` holds 37 relations with one prompt each. It is derived by `inventory.py`
from MQuAKE-CF-3k-v2 (MIT), at the pinned commit and SHA-256.

- **Frozen rule.** It drops a statement that matches two relations' prompts. 407 of the 20 chunks'
  statements matched more than one, and seven of #812's inventory relations (`author`, `capital`,
  `ceo`, `continent`, `director`, `educated-at`, `official-language`) mapped to "ambiguous".
  - The cause is one degenerate published prompt, P1308 `The {} is` (officeholder). It matches
    every "The ... of X is Y" statement.
- **Amendment A1 (post hoc).** The match whose prompt has the most literal text wins, and a tie
  stays ambiguous. Under it all 1,454 statements get exactly one relation, and 37 relations appear.
  - It is a sensitivity arm, reported beside the frozen verdict and never replacing it.

## Result

| Cohort | Eligible predicates, frozen (#812 / v1 / v2) | A1 | Positive / negative pairs (A1) | Orientation-mixed (A1) | Screen passes (A1) | Covered passes |
|---|---:|---:|---:|---:|---|---|
| google-gemma-3-4b-it | 24 / 10 / 8 | 16 | 1 / 119 | 38 | none | none |
| smollm3-3b | 7 / 4 / 5 | 6 | 0 / 15 | 7 | none | none |
| granite-4.1-3b | 15 / 15 / 18 | 18 | 2 / 151 | 5 | 0.25 | none |
| qwen3-1.7b | 27 / 14 / 16 | 17 | 2 / 134 | 29 | none | none |
| qwen3.5-2b | 0 / 0 / 0 | 0 | 0 / 0 | 0 | none | none |
| qwen3.5-4b | 35 / 18 / 16 | 19 | 2 / 169 | 40 | none | none |

These rows are copied from [table.md](table.md).

- Granite's screen pass at 0.25 recovers 1 of 2 positive pairs. 18 of the 23 claims that plan
  would move carry an unlabelled predicate, so it fails the frozen 80% coverage condition.
- Across cohorts, the labelled predicates are nearly all distinct relations (0 to 3 positive
  pairs). So the synonym spellings domain agreement is meant to fuse barely appear among
  predicates that can be labelled. What the labels do show, in every cohort, is predicates used in
  both directions, whose object domains mix the two sides.

## Amendment A2 (from review, post hoc): symmetric relations

Spouse (P26) is symmetric: both directions of a spouse fact are the same relation, so a predicate
mixed only through it keeps one object domain. This protocol was frozen and run before that review.
The split below is a reported count, and no verdict depends on it.

| Cohort | Orientation-mixed, frozen (through an asymmetric relation) | A1 |
|---|---:|---:|
| google-gemma-3-4b-it | 28 (26) | 38 (36) |
| smollm3-3b | 7 (7) | 7 (7) |
| granite-4.1-3b | 3 (3) | 5 (5) |
| qwen3-1.7b | 19 (18) | 29 (28) |
| qwen3.5-2b | 0 (0) | 0 (0) |
| qwen3.5-4b | 24 (23) | 40 (39) |

These rows are from [table.md](table.md). The orientation-mixed figures quoted above (28, 38, 40)
include the spouse-only predicates.

## What this means for #53

The acceptance wants a threshold with zero must-not-merge fusions and a stated must-merge recall,
or the approach recorded as rejected. No cohort yields a covered threshold, and the earlier pass
rested on labels that saw one direction only.

On this dataset the screen has nothing to qualify. Whether that closes #53 as rejected, or calls
for a dataset whose extractions produce labelled synonym pairs, is the owner's decision.

The follow-up plan's next steps (a held-out extraction, then the sweep on it, then the local-reader
CR run) exist to validate a passing candidate. None exists, so none of them was started.

## What this does not show

- One dataset and one sample, the first 20 chunks of the 32k context, extracted without feedback.
- Labels come from the generator's templates, not from human judgement of what the extractor
  meant. A fact whose subject or object the extractor rewrote stays unlabelled.

Regenerate without Java, inference, network or external data:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2027-01-01-domain-agreement-labels-v2
```

`inventory.py` re-derives `mquake-relations.json` from the pinned MQuAKE download, and refuses any
other file. `test_labels_v2.py` covers:

- prompt matching, ambiguity, and the most-specific rule with a tie
- the founded-by and founded-in prompts kept apart
- forward and inverse labels, and a span that is not the entity
- eligibility, pairs and orientation mixing
- the statement census
- a predicate disqualified only by having fewer than three statements
