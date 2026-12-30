# Mixed-source retrieval: family B of #288

Frozen before collecting retrieval outcomes. This continues the family-A result in
`2026-11-08-x1-partition-vs-global`, which passed its first gate. It is not a reproduction of
the source paper and does not transfer its scores or cost estimates.

## Question and decision

Does restricting a mixed paragraph corpus to the query's true source improve retrieval?
Compare G (one global store) with O (an oracle store per dataset). The primary channel is
hybrid; semantic-only and lexical-only are required ablations. No router is run at this gate.

The issue requires O to beat G outside a paired bootstrap interval on at least two of three
family-B sources. Apply that rule to hybrid recall@5. A lower interval endpoint strictly above
zero counts as a gain. Report significant losses as losses. If fewer than two sources improve,
the oracle gate fails and the issue's family-B kill rule applies. Record the scoped null and
do not build a router. If at least two improve, this is oracle headroom only: E/L routing and
their recovery threshold are still required before a recall feature is justified.

Before applying that decision, verify that the data exercise source mixing: for each source,
report the fraction of G's returned slots occupied by text absent from that source's corpus.
Less than one percent means that source cannot exercise the effect. Such a source is reported
as no data and cannot justify a kill or a shipping decision. No thresholds are tuned after the
run. No product defaults change from an oracle-only result.

## Inputs and identity

- Published HotpotQA, MuSiQue and 2WikiMultihopQA, the first 200 usable questions per source
  in the existing `DatasetSweep.load` file-order loaders. Require exactly that count, unique
  nonempty query IDs, and nonempty gold sets. Resolve files through `DatasetSource`, retaining
  its pinned SHA-256, provenance and loader identity. No authored quality corpus.
- Merge all those questions' candidate paragraph texts into the family-B corpus. Paragraph
  identity is the SHA-256 of the exact indexed text, including the loader's title. Identical
  text is one document globally and one per source where it occurs. Same titles with different
  text remain distinct. Gold paragraphs map through those same text IDs.
- This avoids awarding partitioning a spurious gain for returning identical evidence under a
  different source's ID. Report duplicate counts and cross-source text membership.
- Use the retained EmbeddingGemma-300M Q8 vectors, coordinate
  `org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, dimension 768,
  raw input text with no added prefix. The fresh input-preparation amendment below supersedes
  the attempted retained-cache union. Record the file digest before/after
  and require it unchanged. Retrieval reads only: no cache repair, downloads or embedding calls during retrieval.
  Missing inputs, torn records, wrong dimensions or non-finite values invalidate preflight.
- Record source commit, runtime JAR hashes, Java/OS/hardware, dataset digests, cache digest,
  protocol digest, selected question IDs and input text hashes. Keep source text outside git.

## Product route and controls

Use actual `MemoryStore` with `InMemoryDocumentStore`, `Bm25TextIndex` and
`BruteForceVectorIndex`. G and O contain identical representations and cached vectors; only
the candidate corpus differs. Disable admission transformations by using `remember`, as in
DatasetSweep. No extraction, reader, judge or reranker.

All arms return k=5 and use `RetrievalSettings.defaults()` with just the channel selection
changed. Record the complete settings. In particular use over-fetch 4, RRF smoothing 1,
recency blending 0.8, diversity off, importance weight zero, and the current fixed recency
lookahead. No dataset timestamps exist, so all documents receive the same fixed instant;
this experiment cannot measure recency. Call the production `recall(..., touch=false)` overload
so query order cannot change the index, retention strength or later ranking.

For seeds 1, 2 and 3, shuffle the canonical text-ID order into the global ingest stream. O
inherits the relative order of its subset from the same stream. Rebuild all arms per seed.
Seeds perturb insertion order, not the data or questions; if deterministic tie-breaking removes
that variation, report it instead of treating repeated outputs as independent samples.

Functional tests precede the run: namespace-safe query identity, text deduplication with changed
title bodies, gold mapping, frozen query order, no access write-back, visible G/O difference on
a small invented fixture, score calculation and all incomplete-input/output refusals. Invented
fixtures qualify harness behavior only, never retrieval quality.

## Output and statistics

Retain every returned text ID and gold ID for every source, query, arm, channel and seed.
Recompute recall@5, MRR and intrusion from those IDs in an independent Python summarizer.
Require exactly 10,800 query observations, no duplicate cells, all selected IDs present,
at most five unique returned IDs drawn from that arm's corpus, and a completion marker.

Within each dataset/channel, average each query's O-minus-G recall difference over seeds.
Sort queries by their dataset ID before resampling. Bootstrap those 200 paired query differences with 10,000 replacement samples using Python
`random.Random(288)`. Use the sorted bootstrap means at floor(0.025*N) and ceil(0.975*N)-1
as interval endpoints. Report seed means, paired intervals, MRR, intrusion and source counts;
only hybrid recall@5 enters the decision. Do not pool the sources into one accuracy score.

## Resource and limits

Local CPU, zero provisioned resources, zero hosted-model calls, zero monetary spend.
Local input preparation uses the already cached open embedding model, as recorded below. This is a
retrieval-quality experiment, not a timing run. Elapsed runtime can inform scheduling but is not
published as latency or throughput. Scope is the fixed paragraph corpus and cached model above;
there is no answer-generation, conversational-memory or coding-task claim. Retain failed attempts,
do not overwrite observations, and do not reduce denominators to hide failures.

## Input-location amendment, before retrieval

The first preflight at source commit `2fbfc397c` stopped on a missing cached vector in the
older single cache. It produced no retrieval observations; retain its log and hardware record
under `attempts/preflight-1`. Before retrying, the existing `mergeEmbeddingCaches` tool combined
that cache with the previously retained #184 HotpotQA and #226 2Wiki caches of the same coordinate,
dimension and raw-text prefix policy. No vectors were generated or edited. The tool read 23,445
records and retained 23,444, with one duplicate key whose vector was identical. All three source
files retained their original hashes. `cache-inputs.json` records each source and the union hash;
`attempts/cache-merge.log` retains the tool output. This changes only cache location and coverage,
not the cohorts, representations, outcome thresholds or analysis. Preflight still must verify
complete coverage before any retrieval is attempted.

## Fresh input-preparation amendment, before retrieval

The second preflight at `306ca6b04` also stopped before retrieval. The union covers all
2,185 distinct HotpotQA inputs and all 1,666 2Wiki inputs, but only 104 of 3,454 MuSiQue
inputs. These counts come from a separate read-only audit of the same first-200 loaders;
Java's final preflight remains authoritative. The missing key is absent from every retained
cache of this coordinate checked locally. No retrieval observations have been collected.

Generate the complete fixed cohort anew with `MixedRetrievalInputs`, in a separate process
that has no retrieval or scoring step. Do not mix old and new vectors. Use the same coordinate,
768 dimensions, raw-text prefix policy and published datasets already specified. The cached
weights must match SHA-256 `b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63`.
Use two local model instances and two vector-kernel threads; keep runtime artifact hashes and
source commit beside the cache hash. The existing `ParallelEmbedder` context-length guard is
used consistently across all sources; record how many inputs it shortens. This truncation
limits represented evidence and is not a change to indexed text or gold identity.

Write a new cache exclusively, without modifying any retained file. Require finite vectors of
the correct dimension for every input before retrieval. Keep failed preparation files/logs;
a failed preparation is not a retrieval outcome. Once complete, freeze its digest and use that
one cache for every arm, channel and seed. No cohort or analysis rule changes. No paid service,
remote machine, reader or judge is used. This supersedes only the initial cache-only input
assumption, which was disproved by preflight; it does not turn either failed preflight into data.
