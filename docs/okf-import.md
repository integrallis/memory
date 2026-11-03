# OKF import

`OkfImport.importBundle(store, scope, bundle, embedder, settings, now)` (memory-core,
`com.integrallis.memory.core.okf`, #19) imports an OKF v0.2 bundle into a scope. The bundle is read by
`OkfBundle`, a port of `okf-agent-memory`'s loader and concept parser at `d0139dc`, the same port
the projection's conformance tests use. Each concept becomes a candidate record admitted through
`MemoryStore.admit` with authority `IMPORT`: dedup, contradiction detection and the scope's write
policy apply as they do to any write. An import never overwrites.

## Mapping

| OKF | memory | note |
|---|---|---|
| concept id (path without `.md`) | claim subject `okf:<id>`, predicate `okf:concept` | a changed concept re-imported contradicts and supersedes its earlier reading |
| `type` | type id, lower-cased, other characters as `-` | concept skipped when empty |
| body | content | the title, else the description, when the body is empty; skipped when all three are |
| `generated.at` | `validFrom` | when the concept became true; `recordedAt` is the import, when this store learned it |
| `verified[]` | verification events at `CORROBORATED` | OKF records that someone checked, not how strongly; an entry older than `generated.at` (OKF's superseded verification) or missing `by`/`at` is not carried and is reported |
| everything else | `okf.<key>` metadata, verbatim | `title`, `description`, `resource`, `tags`, `status`, `governance`, `stale_after`, `code_refs`, `sources` (as JSON), `generated.by`, body links (`okf.links`, resolved concept ids) and unknown keys; `okf.path` records the file |

The record id is `<concept id>--<12 hex digits of the record's content hash>`, so an unchanged
concept imported again names the same record and is an `ExactDuplicate`: a second import of an
unchanged bundle writes nothing.

## What has no home, and is reported

Every key kept only as `okf.*` metadata is listed per concept in `Report.homeless()`. It is
preserved, but nothing in the store acts on it. In particular:

- `status: deprecated` does not close the record, and `stale_after` does not expire it. Both are
  authored lifecycle (`docs/proposals/okf-interop.md` 2.2) with no record field yet. #58 adds one.
- Links are kept as concept ids in `okf.links`, not as claim edges.
- `sources` and `attestation` are kept verbatim; there is no provenance or attested-computation
  model for them yet (#59).

## Fixtures

- `memory-core/src/test/resources/okf/examples/{books,coaching,software}`: the published example
  bundles of `okf-agent-memory` at `d0139dc`, copied unmodified (MIT; `NOTICE.md`). Every concept
  imports, is retrievable by id, and is recalled in the top 5 by its own title.
- `memory-core/src/test/resources/okf/edge`: authored here, because no published example uses
  `verified[]`, `stale_after`, `attestation`, unknown keys or a file without front matter.
