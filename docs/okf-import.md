# OKF import and export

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
| `status` | metadata `status` (`AuthoredStatus`) | the authored lifecycle (#58), first-class under OKF's key; `draft`, `stable` or `deprecated` (any case, stored lower-case). Any other value stays `okf.status` and is reported as not carried |
| `stale_after` | metadata `stale_after` (`StaleAfter`) | first-class (#58); a `YYYY-MM-DD` date. Maintenance closes the record with a `STALE` claim from the start of that date, UTC. Any other value stays `okf.stale_after` and is reported as not carried |
| `attestation` | metadata `attestation.*` (`Attestation`) | first-class (#59): OKF's `runtime`, `computation`, `executor`, `attester`, `parameters[]` (`name`, `type`, `required`), plus this library's `inputs` (a mapping) and `output`. The memory is then attested rather than asserted (`ProvenanceKind`). A block with any other key, or one that cannot be read, stays `okf.attestation` verbatim and is reported as not carried |
| everything else | `okf.<key>` metadata, verbatim | `title`, `description`, `resource`, `tags`, `governance`, `code_refs`, `sources` (as JSON), `generated.by`, body links (`okf.links`, resolved concept ids) and unknown keys; `okf.path` records the file |

The record id is `<concept id>--<12 hex digits of the record's content hash>`, so an unchanged
concept imported again names the same record and is an `ExactDuplicate`: a second import of an
unchanged bundle writes nothing.

## What has no home, and is reported

Every key kept only as `okf.*` metadata is listed per concept in `Report.homeless()`. It is
preserved, but nothing in the store acts on it. In particular:

- `status` and `stale_after` have a home since #58 and are not listed, unless the value is one OKF
  does not define (a status other than draft, stable, deprecated; a date not `YYYY-MM-DD`). Such a
  value is kept as `okf.*` and reported as `status (not carried as lifecycle: ...)`, because acting
  on a misspelt status or a guessed date would act on something the author did not write.
- Links are kept as concept ids in `okf.links`, not as claim edges.
- `sources` is kept verbatim; there is no source-provenance model for it.
- `attestation` has a home since #59 and is not listed, unless the block has a key the reader does
  not know or cannot be read; it is then kept verbatim as `okf.attestation` and reported as
  `attestation (not carried as attestation: ...)`, because a guessed attestation would claim a
  computation the author did not describe. OKF's own reader keeps the block verbatim as an unknown
  block (`pkg/okf/parser.go` `setExtra`): its model declares `AttestedComputation`
  (`pkg/okf/types.go`), but its parser has no case for the key.

## Fixtures

- `memory-core/src/test/resources/okf/examples/{books,coaching,software}`: the published example
  bundles of `okf-agent-memory` at `d0139dc`, copied unmodified (MIT; `NOTICE.md`). Every concept
  imports, is retrievable by id, and is recalled in the top 5 by its own title.
- `memory-core/src/test/resources/okf/edge`: authored here, because no published example uses
  `verified[]`, `stale_after`, `attestation`, unknown keys or a file without front matter.

## Export (#20)

`OkfExport.exportScope(store, scope, dir)` writes a scope as an OKF v0.2 bundle into an empty
directory; it never overwrites. OKF keys come first and are what an OKF reader sees:

- A concept that came in through `OkfImport` goes back to its original path (`okf.path`) with its
  original keys rebuilt from `okf.*` metadata, including the original `type` spelling. Importing the
  export reproduces the same records: same ids, content, type, `validFrom` and metadata
  (`OkfExportTest`, on the three published examples and the edge bundle).
- A native record goes to `<file stem>.md`, with `generated.by: authority:<AUTHORITY>` and a derived
  `description`. A verification whose writer id is not an OKF actor is written as `writer:<id>`.
- Closed readings go under `history/` with `status: deprecated`.
- The authored lifecycle (#58) is written from the record's first-class `status` and `stale_after`
  (or from `okf.*` for a value the import could not read). A closed reading is `deprecated` whatever
  its author said; the authored value stays in `memory.metadata`. A reading retired as stale keeps
  its `stale_after`, and its `memory.invalidations` name the `STALE` claim.
- An attested computation (#59) is written from the record's `attestation.*` keys as an OKF
  `attestation` block: the scalars, `parameters` as a block list of `name`, `type`, `required`,
  `inputs` as a mapping, and `output`, every string a JSON string literal so a value such as
  `40.00` stays text. A block the import could not read goes back verbatim. The round trip keeps the
  attestation field for field (`OkfExportTest.theOkfRoundTripPreservesTheAttestation`).
- A root `MEMORY.md` concept of type `memory-index` links every concept, so there are no orphans
  under `--strict`. Every directory has an `index.md` listing its concepts, so `--drift` holds.
  `OkfImport` skips `memory-index` and `memory-history` concepts, so they never come back in as
  memories.

This library's own keys follow under `memory.`: id, type id, content hash, `validFrom`, `validTo`,
`recordedAt`, `expiredAt`, invalidations and the remaining metadata.

**Lossiness, stated:**
- Bi-temporal validity survives only for this library's reader. OKF readers ignore `memory.*`, and
  `OkfImport` reports those keys as read past rather than absorbing them.
- To a generic reader a closed reading is a concept with `status: deprecated`, and its closing
  claims are text.
- Index prose and `log.md` are not exported: indexes are regenerated.
- A verification the import did not carry (OKF's superseded verification) is not exported; the
  import report already listed it.

**Validated:**
- every export in `OkfExportTest`, including a store's own history with a verification and a
  retraction, passes `OkfValidator` (the port of `okf validate --strict --drift`) clean
- an export of 1,000 LongMemEval-S records passes clean
  (`benchmark-results/2026-11-03-okf-export`)

The `okf` binary itself has not been run.

## Authored lifecycle (#58)

`status` and `stale_after` are authored, so they are part of the content hash: a re-imported concept
whose status or date changed supersedes its earlier reading rather than being dropped as unchanged.

- `status` is surfaced, not acted on: recall returns `draft` and `deprecated` memories like any
  other, with the label in their metadata. Retiring one is a claim, not a label.
- `stale_after` is acted on. `LifecycleMaintenance.maintain` (the facade's `Memory.maintain`, the
  server's `POST /api/v1/memories/maintenance`) closes every open memory whose date has come with an
  `InvalidationReason.STALE` claim at the start of the date, UTC, recorded when maintenance ran.
  Maintenance is explicitly triggered, never scheduled, so a passed date that has not been through
  maintenance is still recalled. Nothing is deleted.
- A stale memory re-asserted with a later date, or with none, is a different content hash, so it is
  admitted as a new current memory and reappears; the stale reading stays closed. Re-asserting the
  same passed date is an `ExactDuplicate` and changes nothing.
- `/api/v1/config` reports the policy under `authoredLifecycle`.

Tests: `AuthoredLifecycleTest` (memory-core), and the import, export and round trip in
`OkfImportTest` and `OkfExportTest`.
