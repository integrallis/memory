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
