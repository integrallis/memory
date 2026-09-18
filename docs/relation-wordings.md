# Declared relation wordings

An extractor reading a record has to decide two things the record already states: which relation the
sentence asserts, and which side of it bears that relation. Both are free-text judgements, and both
go wrong in ways that cost you facts rather than corrupt them. The relation is named as a synonym the
catalog does not declare. The subject is truncated to a shorter name that belongs to a different
entity. The direction is inverted, so the producer becomes the product.

Admission refuses each of those, correctly, because the claim is not one the catalog declares. The
record is then lost even though the sentence says plainly what it means.

A deployment usually knows how its own records are worded. Customer notes, ticket exports, claim
forms, device logs and generated statements are written from a small set of phrasings. Declaring
those phrasings lets the sentence decide the relation and the direction, and leaves the extractor
only the job of noticing that a record carries a claim at all.

## Declaring wordings

Point the server at a JSON file mapping each canonical relation to the ways your records phrase it,
with `{subject}` for the side that bears the relation and `{value}` for the side it points at.

```json
{
  "head_of_government": ["the name of the current head of the {subject} government is {value}"],
  "producer": ["the company that produced {subject} is {value}"],
  "spoken_language": ["{subject} speaks the language of {value}"],
  "employer": ["{subject} works for {value}", "{value} employs {subject}"]
}
```

```
--memory.server.cantor.relation-templates=/etc/memory/relation-wordings.json
--memory.server.cantor.template-authority=correcting
```

A wording must name `{subject}` and `{value}` exactly once each, must keep some text of its own
besides the two slots, and must not run the two slots together. Two relations may not claim the same
wording. All of this is checked when the file is loaded, so a malformed vocabulary stops the server
at startup rather than silently failing to match later.

Matching ignores case and repeated blanks, and treats a leading record number and a trailing full
stop as optional. The second `employer` wording above shows that a phrasing may name the value
first; the slot positions decide the direction, never the word order.

## What authority the wordings carry

`--memory.server.cantor.template-authority` takes three values.

| Value | Behaviour |
| --- | --- |
| `correcting` | The default. A wording is consulted only when the extracted claim is one the catalog would refuse. An already admissible claim is never rewritten. |
| `authoritative` | A matched wording decides the relation, direction and both sides for every record it covers. Use this when your records are generated from templates and the wordings are exhaustive. |
| `off` | Wordings are loaded for the model-facing glossary but never consulted at admission. |

## How a record is resolved

Only the most specific matching wording is considered, measured by how much literal text it carries.
A shorter wording that the sentence also happens to satisfy states something else, so it is not
treated as a fallback. Within that most specific tier the catalog must declare exactly one reading.

That last rule is deliberate. If two relations word the same sentence in opposite directions, your
vocabulary contradicts itself for that record, and picking one of them is the guess this feature
exists to remove. The record is refused and the contradiction is visible in the diagnostics.

A resolved claim is still subject to every existing check. Both sides must appear verbatim in the
record, the binding must be declared for that entity, and the cardinality contract still governs
whether an assertion may add to or replace what is stored. A wording can recover a claim the
extractor mis-stated. It cannot admit one the source does not support.

## What a receipt records

Every admitted claim says where its relation came from.

```json
"grounding": {
  "source_span": {"start": 6, "end": 54, "text": "...", "boundary_repaired": false},
  "relation_source": "declared_wording",
  "relation_wording": "the name of the current head of the {subject} government is {value}"
}
```

`relation_source` is `extraction` when the extractor's own reading was admitted and
`declared_wording` when a wording resolved it. The capability report names the authority in force and
how many wordings are declared, so a run records the configuration it ingested under.

## When not to use this

Wordings suit records with recognisable phrasing. Free prose does not have that shape, and writing
enough patterns to cover it produces a vocabulary that is wrong more often than the extractor. Leave
the authority at `correcting` in that case, where a wording is only ever a second chance at a record
that was going to be refused anyway, or turn it `off`.
