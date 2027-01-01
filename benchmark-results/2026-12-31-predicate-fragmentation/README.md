# Predicate fragmentation inside and outside the fed-back top 80 (#52)

Under the rule frozen in [PROTOCOL.md](PROTOCOL.md) before any count was computed, the decision is
**do not widen the feedback beyond 80 on this evidence**. In no cohort is the tail both at least 5%
of claims and more fragmented than the head. Where the tail is large, it is mostly relations used
once, each with its own stem. It is not extra spellings of relations the head already offers.

[Generated table and every tail predicate](table.md); [all counts](summary.json).

## What was counted

Seven committed FactConsolidation claim sets, each reported on its own (pinned by SHA-256 in
[inputs.json](inputs.json)):

- `a11-mh_6k`: the 2026-09-12 Conflict Resolution run on `mh_6k`, gpt-4o-mini extraction with
  known relations fed back. This is the only cohort that ran with feedback on. Admitted claims are
  read from its recovered admission journal.
- six `s1-*` cohorts: the local S1/S1b extraction outputs on the first 20 chunks of the 32k
  context, extracted with no known relations (the same six files as
  [`2026-12-30-domain-agreement`](../2026-12-30-domain-agreement/README.md)).

"Head" is the first 80 relations in the production order: claim count descending, then name
ascending (`MemoryStore.knownPredicates`). "Tail" is the rest. The fragmentation rate of a side is
its distinct spellings divided by its distinct morphological stems. PROTOCOL.md gives the stem
rule and what it can and cannot see.

## Result

| Cohort | Claims | Predicates | Tail predicates | Tail claim share | Head spellings/stem | Tail spellings/stem |
|---|---:|---:|---:|---:|---:|---:|
| a11-mh_6k | 291 | 53 | 0 | 0.000 | 1.082 | none |
| s1-google-gemma-3-4b-it | 975 | 141 | 61 | 0.097 | 1.111 | 1.017 |
| s1-smollm3-3b | 1435 | 464 | 384 | 0.311 | 1.127 | 1.003 |
| s1-granite-4.1-3b | 252 | 53 | 0 | 0.000 | 1.152 | none |
| s1-qwen3-1.7b | 1269 | 262 | 182 | 0.160 | 1.194 | 1.000 |
| s1-qwen3.5-2b | 55 | 5 | 0 | 0.000 | 1.000 | none |
| s1-qwen3.5-4b | 1424 | 81 | 1 | 0.001 | 1.053 | 1.000 |

These rows are copied from the generated [table.md](table.md), which also has the head claim
counts and the tail spellings that share a head stem. `regenerate.py` writes that file.

- The cohort that ran with feedback (`a11-mh_6k`) has no tail: 53 relations in all, every one
  inside the 80 offered.
- The current default local extractor (Qwen3.5 4B, `s1-qwen3.5-4b`) has one tail relation with
  one claim, even without feedback.
- SmolLM3, Qwen3 1.7B and Gemma 3 4B have large tails: 31%, 16% and 10% of claims. Those tails
  are 321 of 384, 161 of 182 and 30 of 61 relations used once. Their spellings per stem (1.003,
  1.000, 1.017) are lower than their heads' (1.127, 1.194, 1.111).
- Tail spellings whose stem a head relation already has: 8 holding 14 claims (Gemma), 7 holding 8
  (SmolLM3) and 5 holding 8 (Qwen3 1.7B). These are the spellings that offering more relations
  could plausibly have absorbed. They are listed in `summary.json` under `tailWithHeadStem`.

Numbers checked against an earlier record: `s1-qwen3.5-4b`'s 1,424 claims across 81 relations
match the S1 README's own count (`2026-11-03-local-extraction-s1/README.md`, "1,424 facts ...
across 81 distinct predicates").

## What this does not show

- **Two of the eight samples.** This covers `mh_6k` and the first 20 chunks of the 32k context.
  The other six FactConsolidation samples have no committed claim set. Producing one needs an
  extraction pass (model calls), so #52's "per sample" acceptance is not met for them.
- **The share of gold answers that depend on a tail relation** (in #52's scope) is not measured.
  No committed artifact maps a question to the relation its answer rests on.
- The S1 cohorts were extracted without feedback. Their head is what feedback *would* offer at the
  end of ingest, not what the extractor saw. Whether feedback would shrink their tails is not
  tested here.
- The stem rule is morphological. It groups `founded-by` with `founded-in` (different relations)
  and cannot group `spouse` with `married`. Synonymy fragmentation is #53's object-domain
  question, not this count's.

Regenerate without Java, inference, network or external data:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2026-12-31-predicate-fragmentation
```

`test_fragmentation.py` checks the counter against a fixture with a known tail. The fixture covers
the production tie-break at place 80, the stem rule, tail spellings with a head stem, an empty
tail, the decision rule's two conditions, one count per journal record, and refusal of a changed
input.
