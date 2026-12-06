# Provenance of construction per scope (#55)

What a scope holds depends on how it was built: which model extracted its claims, under which
instruction, keyed by which vocabulary, embedded under which recipe, into which index, by which
build. None of that is visible on a record. Without it, a regression after a model upgrade cannot be
attributed, and two benchmark arms that spanned builds cannot be told apart. Each scope therefore
records the construction it was built under.

## What a construction holds

`Construction` (memory-api, `com.integrallis.memory.api.provenance`) is a value record. The memory
server assembles it in `ServerConstruction.of` (memory-server) from the installed objects, not from
the properties that configured them:

| field | flat key(s) | source |
|---|---|---|
| extractor model | `extractor.model` | `FactExtractor.modelId()` of the extractor bean the write path calls: the dated snapshot id for `LlmFactExtractor`, `none` for `FactExtractor.none()`, `unidentified` for an extractor that does not name itself |
| prompt hashes | `prompt.<stage>` | `FactExtractor.promptHashes()`. `LlmFactExtractor` reports `prompt.extractor`, the SHA-256 of its instruction followed by the known-relations clause with the list replaced by `{knownPredicates}`. The list is the scope's own data; the wording around it is configuration |
| vocabulary | `vocabulary` | SHA-256 over the vocabulary file's bytes (`memory.server.facts.vocabulary`) and the class names of every `PredicateVocabulary` on the classpath; `none` when there are neither. An edited file at the same path is a different construction |
| predicate keying | `predicateKeying` | `PredicateResolver.describe()` |
| chunking | `chunking.documents`, `chunking.longTextPolicy` | the server does not split documents, so `documents` is `client`, and the embedder's long-text policy (`Memory.longTexts()`). Chunk size and overlap are known only to the client; the harness records its own in each result file |
| embedder | `embedder.*` | the serving collection's recipe (`MemoryStore.embeddingSpace()`, #34), plus `identity` (`EmbedderIdentity.describe()` of the embedder bean, or `none`) and `dimension` |
| index | `index` | the vector index class the engine holds |
| build | `build.version`, `build.commit` | the jar's implementation version and the git commit written by memory-server's `generateBuildInfo` task into `META-INF/memory-server-build.properties`. The commit is `HEAD` at build time and does not reflect uncommitted changes; `unknown` when git was unavailable |
| schema | `schema.record`, `schema.journal`, `schema.construction` | the record codec version, the journal line format version, the construction format version |

`fingerprint()` is the SHA-256 of the canonical encoding, so two constructions are the same exactly
when their fingerprints are. `differences(other)` names the flat keys that differ. The record holds
digests and identifiers only, never prompt or vocabulary content, because it is served on an
operator endpoint and written beside benchmark results.

## Where it is stored, and when

`MemoryStore.construction(Construction)` installs the construction in force. The server does this
once at boot (the `construction` bean in `MemoryServerConfig`). Nothing is written then. At a
scope's first admission after the construction was installed, through `admit` or `remember`, the
store compares the construction in force with the scope's latest stored revision. When none is
stored, or the stored one differs, it writes a new `Construction.Revision` (a number starting at 1,
the admission instant, the construction). A store with no construction installed records nothing
and behaves as it did before #55.

A server restart with different settings is how a configuration change usually happens. The
restarted server installs the new construction and every scope it then writes to gets a revision
recording the change. Reinstalling a construction at runtime clears the per-scope check, so it is
handled the same way. A scope is checked once per installation, not on every write.

Revisions live in the document store beside the records, one key per revision
(`construction:<segment key><U+001F><revision number>`). They are never rewritten, so a scope's
history (`MemoryStore.constructionHistory(scope)`) can be answered with the journal off.
`constructionCensus()` counts segments by the fingerprint of their latest revision. Erasing a segment
leaves its revisions in place. They hold configuration, not content.

## The journal line

The trail records the history too. When a journal is installed, each new revision is a
`CONSTRUCTED` line ahead of the admission that caused it. Its `recordId` is `(construction)` and its
detail is `revision N construction <first 12 of the fingerprint>; first admission`, or `...; changed:
<keys>` naming the fields that moved. The line format stays v1: an outcome was added, no field
changed meaning (`docs/journal-format.md`).

## On `/api/v1/config`

| key | meaning |
|---|---|
| `construction` | the fingerprint of the construction in force, or `none` |
| `construction.<flat key>` | every field above |
| `constructionScopes` | `<fingerprint>=<segments>` for each construction some segment was last built under, or `none` |
| `buildCommit` | the source commit, beside the existing `build` version |
| `scopeConstruction`, `scopeConstructionRevisions`, `scopeConstruction.revision`, `scopeConstruction.since`, `scopeConstruction.<flat key>` | with `?namespace=<ns>&userId=<id>`: that scope's latest stored construction (`none` and `0` for a scope never built) |

## In benchmark result files

`run_memory_bench.py`, `run_longmemeval.py` and `run_locomo.py` write a `construction` block into
every result file through `construction_record` (run_memory_bench.py):

- `fingerprint` and `fields`: the server's `construction` and `construction.*` keys at the start.
- `client_chunking`: the chunking the client applied. For MemoryAgentBench this is `--chunker`,
  `--chunk-size` and `--chunk-overlap`. For LongMemEval it is the index unit and roles. For LoCoMo it
  is the protocol's ingest unit.
- `scopes` (run_memory_bench.py): each sample's scope and the fingerprint it reports through the
  scoped `/config` after its chunks are stored.
- `fingerprint_after` and `consistent`: the construction after the run, and whether it and every
  scope matched the start. A mismatch prints a banner.

A server that answers `/config` but reports no construction is refused before anything is stored,
the same as a missing `--require` key. A run with no memory server (a floor or an external arm)
records `status: no-server`. `check_construction.py` is the self-check.

## In the projection

A rendered projection's root `index.md` names the construction its scope was last built under, in
its front matter: `memory.construction.fingerprint` (the fingerprint, or `"none"`),
`memory.construction.revision` (`0` with `"none"`) and `memory.construction.since`. The projection a
server serves (REST and MCP) carries the same keys as the one rendered to disk. The keys are in
`docs/projection-format.md`.
When a journal is installed, the `CONSTRUCTED` lines also reach `log.md` like any other journal line.

## Not covered

- The summarizer used by consolidation and the reranker are not part of the record. The reranker is
  read-time only. The summarizer receives its instruction from the caller, and the caller does not
  report it.
