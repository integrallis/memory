# C10 (#276): does the consolidation tier serve superseded values?

Protocol written and committed before the run. The result section is added after the run and does
not change anything above it.

## Question

With claims on, admission supersedes an earlier claim when a later one on the same (subject,
predicate) arrives (`MemoryStore.decide`, `memory-core/.../core/MemoryStore.java:860-924`). On
`main` at `3a65eb8` a stored record reaches the consolidation tier only when its decision is
`Admitted` (`memory-server/.../api/MemoryApiController.java:278-280` for a single store and
`:480-482` for extracted facts). A correction (`Contradicts`) and a near duplicate are never offered,
and nothing tells the tier that a source it already condensed was superseded. #276 reads this as:
the tier's sections, arcs and global summary keep the superseded value. This run turns that code
reading into a number, and then measures the fix with the same harness.

This is ledger row C10 of #284
(`memory-research/research/consolidation-sota-2026-11-08.md`, section 3.C).

## Hypothesis and decision rule

Copied from #276 and the ledger, not changed here.

- **Hypothesis:** with claims on, today's tier serves superseded values: the stale-value rate is
  above 0.
- **Rate > 0 on either dataset:** the defect is confirmed, and #276 must land before #267 stage 2
  or #31 runs a consolidation-on arm on knowledge-update or MemoryAgentBench conflict resolution.
  **After the fix the rate must be 0**, on both datasets, at every level and in every tier
  configuration below. Anything above 0 after the fix means the fix is not done.
- **Kill:** if the rate is 0 before the fix on both datasets, the code reading was wrong, and #276
  closes with this measurement.

## Metric

A **claim key** is a (subject, predicate) pair. After every write of a segment, and after the
tier's final flush, the store is read back:

- the **current reading** of a key is the content of its record that is still open (no invalidation
  claim, transaction window open);
- its **superseded readings** are the contents of its closed records that differ from the current
  reading's content.

A unit is **stale at level L** (section, arc or global) when some *current* summary record of
level L contains one of its superseded readings verbatim and does not contain its current reading.
A unit is **stale** when it is stale at any level. The **stale-value rate** is stale units / scored
units, per dataset, per tier configuration, and separately per level.

The current and superseded readings are read from the store, not predicted, because the defect
under test is the tier disagreeing with the store. For MemoryAgentBench the harness also checks
the store against the exact parse (the latest serial number wins), and reports the number of keys
where they disagree; a disagreement is a separate defect, and those keys are still scored against
the store.

Units:

- **LongMemEval-S:** one unit per knowledge-update question whose key ended with at least one
  superseded reading (below). Questions whose key never had one are counted and not scored.
- **MemoryAgentBench, key level:** one unit per claim key whose store history holds at least one
  superseded reading. This covers every correction in the context.
- **MemoryAgentBench, question level:** one unit per question that maps to exactly one such key: a
  key whose subject appears in the lower-cased question and whose current object equals the
  lower-cased gold answer. Multi-hop questions mostly name no subject of their final hop, so most
  will not map; the mapped and unmapped counts are reported per single-hop and multi-hop sample.

Also reported, beside the rate and not part of it:

- **summaries derived from a superseded source:** current summary records whose transitive
  `derivedFrom` closure includes a record that is no longer open. This is the provenance view of
  the same question, independent of string matching;
- the admission decisions by type, and how many candidates reached the tier;
- **summariser calls**, so the price of the fix is published with it.

## Data

- **LongMemEval-S**, `memory-datasets/cache/longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (MIT). Only the 78
  `knowledge-update` questions. One segment per question; every turn of its haystack is one memory
  (`role: content`), in file order, dated by its session's `haystack_dates` entry.
- **MemoryAgentBench Conflict_Resolution** (`ai-hyz/MemoryAgentBench`, revision
  `7ea066982b140a19337e17e60d45d4076e042faf`, the revision `run_memory_bench.py` pins). The 8
  samples hold 4 distinct contexts (6k, 32k, 64k, 262k), each shared by a single-hop and a multi-hop
  sample. One segment per distinct context, with the questions of both samples. The context is
  parsed by `memory-bench/harness/ground_truth.py`'s `parse` (E43), with no model:
  `export_cr_claims.py` writes the parsed statements and the questions to
  `memory-datasets/cache/mab-cr-claims.json` (outside the repository), and the sha256 of each
  context is recorded in it and in the result.

## Claims on, without a model

The fix is in the routing between admission and the tier, so the run removes the extractor and
supplies claims directly, as a request that names `subject` and `predicate` does (#193):

- **MemoryAgentBench:** every parsed statement is one record whose content is its sentence and
  whose metadata is its (subject, predicate, object); the serial number is the order of writes and
  the valid-from instant (2000-01-01T00:00:00Z plus that many seconds). A sentence that no pattern
  matches is written as a plain record with no key, and the count is reported.
- **LongMemEval-S:** a scripted, gold extractor. A turn with `has_answer` set is written as a claim
  on the key (`lme:<question_id>`, `knowledge-update`) with the turn's text as its content; every
  other turn is a plain record. A later evidence turn therefore supersedes an earlier one, and an
  earlier one arriving later in file order is bounded as history, both by admission. This is the
  best case for supersession: a real extractor would key fewer of these pairs alike. It isolates
  what the tier does with a correction, which is the question.

Every record goes through `MemoryStore.admit` with `AdmissionSettings.defaults()` (exact dedup,
contradiction detection, semantic dedup at 0.90), in a fresh `MemoryStore` per segment (in-memory
document store, brute-force vector index, BM25 text index, default retrieval settings). Each
admission decision is handed to the tier through the one routing method the server calls. On the
code before the fix that method offers a candidate only when its decision is `Admitted`, which is
exactly what `MemoryApiController.java:278-280, 480-482` do on `main`; the harness and the server
share it so that the measured route is the product's route.

The tier is `Consolidation.over(store, summariser, embedder, scope, sectionSize, arcSize, writer)`,
flushed once at the end of each segment. The tier's instant is the latest valid-from instant written
so far, so it never goes back.

Tier configurations:

- **server**: section 8, arc 6 (`memory.server.consolidation.section-size` and `arc-size` defaults,
  `ConsolidationService.java:54-56`);
- **fine**: section 2, arc 6, so that a section holds one correction pair or less and the section
  level is not dominated by unrelated neighbours.

## What this deliberately is not, and what the data cannot test

- **The summariser is verbatim, not a model**: it joins its source texts with newlines, as in the
  #267 derived-leak run (`benchmark-results/2026-11-07-derived-leak`, PR #279). A verbatim summary
  carries everything it was given, so this measures what reaches the tier, which is what #276 is
  about. A model summariser can only drop or paraphrase what it receives, so it cannot repair a
  superseded value it was handed, and it cannot invent a correction it was never offered.
- **The embedder is deterministic feature hashing** (256 dimensions, lower-cased word tokens,
  signed hashing), the derived-leak run's, so no model is loaded. It decides only which records are
  near duplicates. The decision counts are reported, because a near duplicate is a decision the
  routing treats separately.
- Neither dataset has natural retractions or deletes. Deletion (`DELETE`, scoped forget) is #267's
  question and is not exercised here.
- No reader, no judge, no accuracy. Nothing here says whether answers get better or worse.

## Machine and reproduction

i7-9750H (6 cores, AVX2, no AVX-512), macOS, OpenJDK 25.0.3. Deterministic: no model, no network,
no clock read; every instant comes from the data.

```
HF_DATASETS_OFFLINE=1 uv run --with datasets python memory-bench/harness/export_cr_claims.py \
    <memory-datasets>/cache/mab-cr-claims.json
./gradlew :memory-bench:staleTierSweep --max-workers=2 -PstaleLabel=<label> \
    [-PmemoryDatasets=<dir holding cache/>]
python3 benchmark-results/2026-11-08-c10-stale-tier/summarize.py
```

The sweep writes `result-<label>.json` here and prints one line per cell; `summarize.py` prints the
result table from every `result-*.json`. `memoryDatasets` defaults to the `memory-datasets`
checkout beside the repository.

## Result (added after the run)

Runs:

- `result-main.json`: the routing before the fix, `Consolidation.onAdmission` offering only `Admitted`
  (commit `cdae3af` on `main` `3a65eb8`, rebased as `87c0f92`). Re-run twice more, with the final
  harness on `cdae3af` and on the rebased `87c0f92`: every measured value equal. The rebased re-run
  differed only in the order of the two keys of the `tiers` note, which came from `Map.of`; the
  harness now writes them in a fixed order.
- `result-fix.json`: this branch at `1587db4` (the fix, its composition with the derived-source
  policy, and the section index), `-PstaleHeap=12g`.
- `diagnosis-fix-server.txt` / `.json`: `-Pstale.only=memoryagentbench-cr -Pstale.tiers=server
  -Pstale.diagnose=true` on `1587db4`, naming each key the fix run still counts stale.
- The branch was rebased once more after these runs, onto `main` `8b14fbe` (#292 task verbs, #294
  staged-discard journalling). Between `f0fdabe` and `8b14fbe`, `MemoryStore` gains two journal
  methods and nothing else, and the consolidation code is unchanged. `cdae3af` / `87c0f92` is now
  `28af450`, `1587db4` is now `324e1a2`. The runs were not repeated on the rebased commits.

Data as hashed in both results: LongMemEval-S `d6f21ea9...a3c442`, the claims export
`mab-cr-claims.json` `9ade82af...d6606` (contexts `e46cb14b53ee`, `2a44d6ad3264`, `e2789821b46e`,
`9c8ce1ed911d`). The tables are printed by `python3 summarize.py` from the two result files,
unchanged.

| run | dataset | tier | unit | stale (any level) | section | arc | global |
|---|---|---|---|---|---|---|---|
| main | longmemeval-s-ku | server | questions | 69/70 (0.9857) | 69/70 (0.9857) | 69/70 (0.9857) | 69/70 (0.9857) |
| main | longmemeval-s-ku | fine | questions | 69/70 (0.9857) | 69/70 (0.9857) | 69/70 (0.9857) | 69/70 (0.9857) |
| main | memoryagentbench-cr | server | questions | 185/205 (0.9024) | 185/205 (0.9024) | 185/205 (0.9024) | 185/205 (0.9024) |
| main | memoryagentbench-cr | server | keys | 6122/7344 (0.8336) | 6122/7344 (0.8336) | 6122/7344 (0.8336) | 6122/7344 (0.8336) |
| main | memoryagentbench-cr | fine | questions | 185/205 (0.9024) | 185/205 (0.9024) | 185/205 (0.9024) | 185/205 (0.9024) |
| main | memoryagentbench-cr | fine | keys | 6122/7344 (0.8336) | 6122/7344 (0.8336) | 6122/7344 (0.8336) | 6122/7344 (0.8336) |
| fix | longmemeval-s-ku | server | questions | 0/70 (0.0000) | 0/70 (0.0000) | 0/70 (0.0000) | 0/70 (0.0000) |
| fix | longmemeval-s-ku | fine | questions | 0/70 (0.0000) | 0/70 (0.0000) | 0/70 (0.0000) | 0/70 (0.0000) |
| fix | memoryagentbench-cr | server | questions | 0/205 (0.0000) | 0/205 (0.0000) | 0/205 (0.0000) | 0/205 (0.0000) |
| fix | memoryagentbench-cr | server | keys | 4/7344 (0.0005) | 4/7344 (0.0005) | 4/7344 (0.0005) | 0/7344 (0.0000) |
| fix | memoryagentbench-cr | fine | questions | 0/205 (0.0000) | 0/205 (0.0000) | 0/205 (0.0000) | 0/205 (0.0000) |
| fix | memoryagentbench-cr | fine | keys | 4/7344 (0.0005) | 4/7344 (0.0005) | 4/7344 (0.0005) | 0/7344 (0.0000) |

| run | dataset | tier | written | decisions | condensed into a section | current summaries | of which derived from a superseded source | summariser calls | store vs exact parse |
|---|---|---|---|---|---|---|---|---|---|
| main | longmemeval-s-ku | server | 38089 | Admitted 37320, Contradicts 72, ExactDuplicate 111, NearDuplicate 586 | 37320 | 5590 | 207 | 6325 | 0 |
| main | longmemeval-s-ku | fine | 38089 | Admitted 37320, Contradicts 72, ExactDuplicate 111, NearDuplicate 586 | 37320 | 21901 | 207 | 24979 | 0 |
| main | memoryagentbench-cr | server | 25677 | Admitted 14801, Contradicts 7345, ExactDuplicate 516, NearDuplicate 3015 | 14801 | 2166 | 2049 | 2472 | 0 |
| main | memoryagentbench-cr | fine | 25677 | Admitted 14801, Contradicts 7345, ExactDuplicate 516, NearDuplicate 3015 | 14801 | 8641 | 5910 | 9872 | 0 |
| fix | longmemeval-s-ku | server | 38089 | Admitted 37320, Contradicts 72, ExactDuplicate 111, NearDuplicate 586 | 37976 | 5689 | 0 | 6645 | 0 |
| fix | longmemeval-s-ku | fine | 38089 | Admitted 37320, Contradicts 72, ExactDuplicate 111, NearDuplicate 586 | 37977 | 22291 | 0 | 25636 | 0 |
| fix | memoryagentbench-cr | server | 25677 | Admitted 14801, Contradicts 7345, ExactDuplicate 516, NearDuplicate 3015 | 25157 | 3672 | 0 | 26109 | 0 |
| fix | memoryagentbench-cr | fine | 25677 | Admitted 14801, Contradicts 7345, ExactDuplicate 516, NearDuplicate 3015 | 25160 | 13273 | 0 | 37378 | 0 |

| run | dataset | tier | question outcomes |
|---|---|---|---|
| main | longmemeval-s-ku | server | knowledge-update never corrected 8, knowledge-update scored 70 |
| main | longmemeval-s-ku | fine | knowledge-update never corrected 8, knowledge-update scored 70 |
| main | memoryagentbench-cr | server | multi-hop scored 1, multi-hop unmapped 399, single-hop scored 204, single-hop unmapped 196 |
| main | memoryagentbench-cr | fine | multi-hop scored 1, multi-hop unmapped 399, single-hop scored 204, single-hop unmapped 196 |
| fix | longmemeval-s-ku | server | knowledge-update never corrected 8, knowledge-update scored 70 |
| fix | longmemeval-s-ku | fine | knowledge-update never corrected 8, knowledge-update scored 70 |
| fix | memoryagentbench-cr | server | multi-hop scored 1, multi-hop unmapped 399, single-hop scored 204, single-hop unmapped 196 |
| fix | memoryagentbench-cr | fine | multi-hop scored 1, multi-hop unmapped 399, single-hop scored 204, single-hop unmapped 196 |

### Against the decision rule

- **Before the fix the rate is above 0 on both datasets**, at every level and in both tier
  configurations: 69 of 70 LongMemEval-S knowledge-update questions, 185 of 205 mapped
  MemoryAgentBench questions and 6,122 of 7,344 corrected MemoryAgentBench keys. The defect is
  confirmed; the kill criterion does not apply. By the rule, this fix lands before #267 stage 2 or
  #31 runs a consolidation-on arm on knowledge-update or MemoryAgentBench.
- **After the fix the rule as written is not met on one unit.** LongMemEval-S questions and
  MemoryAgentBench questions are 0 at every level in both configurations. MemoryAgentBench keys are
  4 of 7,344 at the section and arc levels (0 at the global) in both configurations.
- **All 4 are string collisions, not superseded records** (`diagnosis-fix-server.txt`). Each
  superseded sentence is a substring of another key's current sentence, which the section holds:
  "England is located in the continent of Europe." inside "Kingdom of England is located in the
  continent of Europe."; likewise "FIFA Confederations Cup ..." inside "2013 FIFA Confederations Cup
  ...", "World Judo Championships ..." inside "2014 World Judo Championships ..." (and three other
  years), and "Germany ..." inside "West Germany ...". The provenance count beside the rate agrees:
  current summaries whose derivation closure includes a record that is no longer current are 0 in
  every fix cell, against 207 (LongMemEval-S) and 2,049 / 5,910 (MemoryAgentBench, server / fine)
  before.
- Matching whole sentences rather than substrings would score these 4 as not stale. That is a change
  to the frozen metric made after seeing data, so it is **not applied here**; it is the owner's call
  whether to amend the rule or accept the provenance count.

**Owner decision, 2026-11-08.** The frozen rule stays as written; nothing above is re-scored and no
number changes. The 4 residual MemoryAgentBench keys are recorded as they are: metric collisions
from string containment ("Germany ..." inside "West Germany ...", and the others listed above), with
the per-key evidence in `diagnosis-fix-server.txt`. For future protocols, whole-sentence matching is
the recommended metric, declared before any data is collected.

### Price

Summariser calls rise because every correction of a condensed claim re-derives its section, the
arcs over it and the global: LongMemEval-S (72 corrections over 78 segments) 6,325 to 6,645 (server)
and 24,979 to 25,636 (fine); MemoryAgentBench (7,345 corrections) 2,472 to 26,109 (server) and
9,872 to 37,378 (fine). With the verbatim summariser these are counts of calls, not tokens; a model
summariser pays each in generation time. On the loaded laptop one local Qwen3.5 4B generation took
up to about 20 minutes during this work (the e2e notes), so on a correction-heavy stream the eager
re-derivation is the dominant cost of the tier.

### Deviations from the protocol text

- **No BM25 text index, and the documents are kept deflated.** After the fix every correction stores
  a new whole-context global under the verbatim summariser; the 262k context ran out of an 8 GB and
  then a 14 GB heap. Admission never reads the text index (`MemoryStore.decide` reads the
  content-hash, claim-key and vector indexes), and the deflating store reads back exactly the string
  it wrote; the main-routing re-run with this harness reproduced every measured value.
- **Measured once, after the final flush**, not after every write.
- **Every record is written as `semantic`**, claims and plain records alike; the protocol named no
  type.
- **MemoryAgentBench question mapping** found a key for 204 of 400 single-hop and 1 of 400 multi-hop
  questions; the rest are counted, not scored, as the protocol said they would be.
- LongMemEval-S: 8 of the 78 knowledge-update questions never had a superseded reading under the
  scripted extractor and are counted, not scored: 6 have no turn with `has_answer` set (the
  result's `knowledgeUpdateWithoutEvidenceTurns`) and 2 have exactly one.
