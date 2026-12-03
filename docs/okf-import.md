# OKF import and export

`OkfImport.importBundle(store, scope, bundle, embedder, settings, now)` (memory-core,
`com.integrallis.memory.core.okf`, #19) imports an OKF v0.2 bundle into a scope. The bundle is read by
`OkfBundle`, a port of `okf-agent-memory`'s loader and concept parser at `d0139dc`, the same port
the projection's conformance tests use. Each concept becomes a candidate record admitted through
`MemoryStore.admit` with authority `IMPORT`: dedup, contradiction detection and the scope's write
policy apply as they do to any write. An import never overwrites.

The surfaces reach it as a principal (#19, #20): `Memory.importOkf(who, scope, bundle)` and
`Memory.exportOkf(who, scope)` in memory-facade, `POST /api/v1/okf/import` and `GET
/api/v1/okf/export` in memory-server ([rest-api.md](rest-api.md)), and `memory import --okf DIR` and
`memory export --okf DIR` in the CLI, embedded and remote ([cli/README.md](cli/README.md)). Through
them an import is refused whole when the scope's write policy does not admit `IMPORT` or when
`OkfValidator` finds errors in the bundle (REST answers 422 with the findings), and each
concept's record first passes the secured store's own checks (`SecuredMemoryStore.admissible`:
attachments, access policy, agent ownership, PII policy), so an import reaches nothing a `remember`
by the same principal could not; a PII policy that would rewrite the text refuses that concept. An
export reads only what the caller may read.

Each concept captures the segment's erasure epoch before mapping and embedding. The import checks
that epoch under the write lock before reading existing readings or writing anything. An erasure
during that work makes the concept `FAILED` with `StaleErasureEpochException`; it cannot repopulate
the erased segment. Other concepts still run, and a fresh import started after the erasure is
allowed. The store's verification, supersession and repair operations also provide epoch-checked
overloads for callers that derive their writes from earlier reads (#365, #369).

## Which OKF v0.2 (#367)

Two texts call themselves OKF v0.2, and they differ:

- **The normative text**: `GoogleCloudPlatform/knowledge-catalog`, `okf/SPEC.md`, as last changed by
  commit `62432a0` (2026-08-21), read at repository commit
  `0aa870cd87e97bfd9420fb99cc7400bba3f5822f`. Commit `62432a0` made every timestamp an ISO 8601
  datetime with an explicit offset (SPEC.md:284-285, §5.5) and kept the version at `0.2`.
- **okf-agent-memory's reading** at `d0139dc`, which froze before `62432a0`: `stale_after` and
  `last_modified` are `YYYY-MM-DD` dates, a verification older than `generated.at` is a "superseded
  verification" gated under `--strict`, and an attested computation is a nested `attestation:` block.

Import and validation follow the normative text wherever it decides a question. okf-agent-memory's
forms are still read where they differ only in spelling, so bundles in both dialects import:

| question | normative text (followed) | okf-agent-memory (still read) |
|---|---|---|
| timestamp form | ISO 8601 datetime with an offset, e.g. `2026-12-31T00:00:00Z` (SPEC.md:284-285) | `YYYY-MM-DD`, read as the start of that date, UTC |
| `stale_after` | an absolute instant; stale when `now >= stale_after` (§5.5) | stale when `today >= date`, which is the same instant for a date |
| `verified` older than `generated.at` | carried on a first import and on an unchanged re-import: "`verified` is independent of `generated.at`" (SPEC.md:392-393; the spec's own example at :937-938 verifies first). Not carried onto a re-import that changed the content (rule (c), below) | not followed: okf-agent-memory gates it on every import |
| Attested Computation | top-level `runtime`, `computation`, `parameters`, `executor {resource, receipt}`, `attester {resource}` (§10.2), carried as a `ComputationContract` | the nested `attestation:` block, carried as an `Attestation` (#59) |
| `log.md` headings | `YYYY-MM-DD` (SPEC.md:550) | the same |

Every timestamp is read by one rule (`Iso8601`, memory-api). It reads a calendar date with a
four-digit year (0000 to 9999) and a time, with an offset. The extended format
(`2026-12-31T18:30:00+05:30`) takes `Z`, `+hh` or `+hh:mm`; the basic format
(`20261231T183000+0530`) takes `Z`, `+hh` or `+hhmm`. It also reads minute or second precision, a
fraction of the second of up to nine digits, and `24:00:00`. Where a date is allowed (below), it
reads a `YYYY-MM-DD` date as the start of that date, UTC. It does not read week or ordinal dates,
expanded years, a fraction of a minute, one format's datetime with the other's offset, lower-case
designators, or a space for the `T`: ISO 8601 defines some of these, but OKF uses none. A datetime
without an offset is refused, because the spec requires the offset (SPEC.md:284-285) and assuming
UTC would move the instant. So is a leap second (`:60`), which an instant cannot hold. A refusal
echoes at most the first 64 characters of the value. This applies
to `generated.at` and `verified[].at` as much as to `stale_after` and `last_modified`: the port read
an offset-less `generated.at` as UTC, and no longer does. The `YYYY-MM-DD` date is kept only where
okf-agent-memory writes one, `stale_after` and `last_modified`. A bare date in `generated.at` or
`verified[].at` has neither a time of day nor an offset and is refused. No published fixture has one:
`OkfReimportTest.noFixtureTimestampIsRefused` counts zero refused timestamps across the
okf-agent-memory examples, the edge bundle and the spec owner's four bundles. A refused timestamp is
reported with its reason in `Report.homeless()` and counted in `Report.timestampWarnings()`, and
the validator warns with the same reason.

The spec owner's four published bundles at `0aa870cd` (53 concepts, Apache-2.0) are test fixtures
(below). On them: 53/53 concepts are admitted, 7/7 `stale_after` datetimes are carried as lifecycle,
both top-level Attested Computations are carried as contracts, the validator raises no timestamp
warning, and the round trip changes nothing but this library's `memory.*` keys and the spelling of
`generated.at` (`OkfSpecConformanceTest`).

## Mapping

| OKF | memory | note |
|---|---|---|
| concept id (path without `.md`) | claim subject `okf:<id>`, predicate `okf:concept` | a changed concept re-imported supersedes its earlier reading; there is never more than one current reading of a concept (below) |
| `type` | type id, lower-cased, other characters as `-` | concept skipped when empty |
| body | content | the title, else the description, when the body is empty; skipped when all three are |
| `generated.at` | `validFrom` | when the concept became true; `recordedAt` is the import, when this store learned it |
| `verified[]` | verification events conferring the trust the receiver gives the import (the server's TrustPolicy for the source `okf-import`; REPORTED otherwise), each noting the fingerprint of the content it verified | OKF records that someone checked, not how strongly, and a sender's line must not raise a memory's standing (#454 review). Which entries are carried is rule (c), below. An entry missing `by` or `at`, or whose `at` is refused, is not carried and is reported |
| `status` | metadata `status` (`AuthoredStatus`) | the authored lifecycle (#58), first-class under OKF's key; `draft`, `stable` or `deprecated` (any case, stored lower-case). Any other value stays `okf.status` and is reported as not carried |
| `stale_after` | metadata `stale_after` (`StaleAfter`) | first-class (#58, #367): an ISO 8601 datetime with an offset, or a `YYYY-MM-DD` date. Stored as the author wrote it. Maintenance closes the record with a `STALE` claim from its instant (a date's is the start of that date, UTC). Any other value, including a datetime without an offset, stays `okf.stale_after` and is reported as not carried |
| `attestation` | metadata `attestation.*` (`Attestation`) | first-class (#59): OKF's `runtime`, `computation`, `executor`, `attester`, `parameters[]` (`name`, `type`, `required`), plus this library's `inputs` (a mapping) and `output`. The memory is then attested rather than asserted (`ProvenanceKind`). A block with any other key, or one that cannot be read, stays `okf.attestation` verbatim and is reported as not carried |
| `type: Attested Computation`: top-level `runtime`, `computation`, `parameters`, `executor`, `attester` | metadata `contract.*` (`ComputationContract`) | first-class (#367): `runtime`, `computation`, `parameters[]` (`name`, `type`, `required`), `executor.resource`, `executor.receipt[]`, `attester.resource`. Read only on a concept of that type; on any other type these are unknown keys. The memory stays asserted (below). A contract that cannot be read, or one without a `runtime`, stays key by key as `okf.*` and is reported as `attested computation (not carried as contract: ...)` |
| everything else | `okf.<key>` metadata, verbatim | `title`, `description`, `resource`, `tags`, `governance`, `code_refs`, `sources` (as JSON), `generated.by`, body links (`okf.links`, resolved concept ids) and unknown keys; `okf.path` records the file |

The record id is `<concept id>--<12 hex digits of the record's content hash>`.

**Re-import (#367).** Before admitting a concept, the import compares it with the scope's current
reading of the same concept, normalised: type, content, `validFrom`, and the keys the import writes,
with `stale_after` compared as its instant. Verifications and the keys the store adds later are not
compared.

- Equal: no new reading, and the outcome is `DUPLICATE`. A second import of an unchanged bundle
  writes nothing, and neither does one that only respells a timestamp (`+00:00` for `Z`, another
  offset for the same instant, the basic format) or only moves `generated.at`. The stored reading
  keeps its own spelling. The fingerprint never includes `validFrom`, which defaults to the import's
  own instant for a concept without `generated`.
- Equal, with a `verified` entry the stored reading does not hold yet: a re-confirmation without
  regeneration, which the spec allows (SPEC.md:392-393). The entry is added to the stored reading,
  tied to its fingerprint, and the outcome is `REVERIFIED`. An entry that vouched for other content
  is not added (rule (c)).
- Different: the new reading is admitted and the earlier one is closed, so there is one current
  reading. When only the front matter changed (a title, a tag, a status), admission does not
  compare the two, because it compares claims only when their text differs. The import then asks
  the store to supersede the old reading (`MemoryStore.supersedeReading`), which closes whichever of
  the two became true earlier with a `SUPERSEDED` claim. Before #367 such a re-import left two
  current readings.

Each concept is read, compared, admitted and superseded as one step under the store's write lock
(`MemoryStore.atomically`), so two imports running at once cannot each admit a reading without
seeing the other's (`OkfReimportTest.p8ConcurrentFrontMatterOnlyReimportsLeaveOneCurrentReading`,
300 racing trials). The lock does not make the steps one transaction. A write that fails after the
admit (a document-store error) can leave two current readings. So a reading the import admits ahead
of a supersession carries `MemoryStore.SUPERSESSION_PENDING_KEY` until that supersession is settled
(`MemoryStore.settleSupersession`), whatever its outcome.

A later import of the concept first finishes the supersession of any reading still marked. It does
this through the same gated supersede, as the failed import would have, and the detail begins
`repaired: ...` (`OkfReimportTest.n8AReRunRepairsTwoCurrentReadingsLeftByAFailureMidConcept`, every
write of the import tried as the failing one). Only marked readings are touched. A reading a gate
decision left current carries no mark, so no later import reverses the gate
(`q1AnUnchangedReimportNeverRetiresAReadingAGateLeftCurrent`).

Admission compares a new reading with one incumbent only: the most trusted current reading whose
text differs. After admission, the import supersedes every other current reading of the concept with
the new one, through `supersedeReading`. So after an import, the only readings current beside the
new one are those a gate kept, and the item's detail names each such reading.

`supersedeReading` makes admission's checks in admission's order:

1. A new reading that became true before the incumbent is history. It is bounded where the incumbent
   begins, and the outcome is `ADMITTED`, `admitted as history, bounded by <id>`. This closes
   nothing, so no gate applies.
2. Otherwise, an incumbent trusted above the new reading stays current (`ContradictsUntrusted`).
3. Then a scope write policy that refuses supersession to `IMPORT` leaves the incumbent current
   (`SupersessionDenied`).

In cases 2 and 3 the incumbent stays current beside the new reading, as for any write. The item's
outcome is then `ADMITTED`, and its detail names the gate. A body change and a front-matter-only
change therefore end the same way under the same policy.

## Verifications and changed content: rule (c) (#367)

The owner's decision on #367, as the table row above states it:

- **First import, or a re-import with unchanged content (a re-confirmation included):** every
  complete `verified` entry is carried, including one older than `generated.at`. The normative text
  says `verified` "is independent of `generated.at`" (SPEC.md:392-393), and its own example
  verifies before it regenerates (SPEC.md:937-938).
- **A re-import with changed content** (content no earlier reading of the concept holds, open or
  closed): an entry is not carried when it
  is older than the new `generated.at`, whether or not it was carried before. It cannot have checked
  text written after it. It is reported as `verified[i] (not carried: older than generated.at, and
  the concept's content changed since reading ...)`. An entry dated at or after the new
  `generated.at` is carried, unless the next rule applies.
- **On every import, an entry already carried is carried again only onto the content it vouched
  for.** The import reads what each `by|at` entry vouched for from every reading of the concept,
  closed ones included. So a check dropped once cannot come back one import later onto other
  content. It is reported as `verified[i] (not carried: it vouched for other content of this
  concept ...)`.
- Either way, a changed reading is never `VALIDATED` (`IdentityProfile`) by a check of text nobody
  checked. That keeps the invariant that an edited statement is unverified until it is checked again
  (`IdentityProfile.java:56`).
- Each carried event's note records `okf: verified content sha256:<fingerprint>`. The fingerprint is
  the same normalised fingerprint the re-import comparison uses, so what a verification vouched for
  is explicit on the record.

`MemoryStore.verify`'s rule is separate and unchanged. A live check may not predate `recordedAt`,
the moment this store learned the fact. An import's verifications record checks made before the
import and never pass through that method.

## What has no home, and is reported

Every key kept only as `okf.*` metadata is listed per concept in `Report.homeless()`. It is
preserved, but nothing in the store acts on it. In particular:

- `status` and `stale_after` have a home since #58 and are not listed, unless the value is one OKF
  does not define (a status other than draft, stable, deprecated; a `stale_after` that is neither a
  datetime with an offset nor a `YYYY-MM-DD` date). Such a value is kept as `okf.*` and reported as
  `status (not carried as lifecycle: ...)`, because acting on a misspelt status or a guessed date
  would act on something the author did not write.
- Links are kept as concept ids in `okf.links`, not as claim edges.
- `sources` is kept verbatim; there is no source-provenance model for it.
- `attestation` has a home since #59 and is not listed, unless the block has a key the reader does
  not know or cannot be read; it is then kept verbatim as `okf.attestation` and reported as
  `attestation (not carried as attestation: ...)`, because a guessed attestation would claim a
  computation the author did not describe. OKF's own reader keeps the block verbatim as an unknown
  block (`pkg/okf/parser.go` `setExtra`): its model declares `AttestedComputation`
  (`pkg/okf/types.go`), but its parser has no case for the key.

## The Attested Computation contract is not an attestation (#367)

The normative text's `type: Attested Computation` and this library's `Attestation` (#59) share
field names and mean different things, so they are carried in different places:

| field | normative text (SPEC.md §10.2) | `Attestation` (okf-agent-memory's model, #59) |
|---|---|---|
| `runtime` | how to run the computation; defines what `parameters` mean | what the computation runs on |
| `parameters` | the typed holes a caller may fill | the declared parameters |
| `executor` | run instructions or code (`resource`) plus the fields a run must return (`receipt`) | who or what ran it |
| `attester` | deterministic code (`resource`) that judges a receipt | who attests that it was run |
| inputs, output | none: the spec says attestation is per run and "not stored in the bundle" (§10.6) | the values it was run on, and the value it produced |

A spec contract therefore describes a computation that need not have run, and the concept's text is
what its author wrote about it, not a value it produced. Mapping it onto `Attestation` would mark
the memory attested and put code paths where names of agents belong. It is carried instead as a
`ComputationContract` (memory-api, `com.integrallis.memory.api.provenance`), under its own
`contract.*` keys, and `ProvenanceKind` stays `ASSERTED`. `runtime` and `parameters` mean the same in
both and share `Attestation.Parameter`, but are still stored under `contract.*`, so carrying a
contract never makes a memory read as attested. Nothing in this library runs a contract, and no
surface other than the OKF export reads it yet.

## Fixtures

- `memory-core/src/test/resources/okf/examples/{books,coaching,software}`: the published example
  bundles of `okf-agent-memory` at `d0139dc`, copied unmodified (MIT; `NOTICE.md`). Every concept
  imports, is retrievable by id, and is recalled in the top 5 by its own title.
- `memory-core/src/test/resources/okf/edge`: authored here, because no okf-agent-memory example
  uses `verified[]`, `stale_after`, `attestation`, unknown keys or a file without front matter.
- `memory-core/src/test/resources/okf/knowledge-catalog/{acme_retail,crypto_bitcoin,ga4,stackoverflow}`:
  the published bundles of the spec owner, `GoogleCloudPlatform/knowledge-catalog` `okf/bundles/` at
  `0aa870cd87e97bfd9420fb99cc7400bba3f5822f`, every `.md` file copied unmodified (Apache-2.0;
  `LICENSE.md`, `NOTICE.md`, and `SHA256SUMS.txt`, which `OkfSpecConformanceTest` checks byte for
  byte). They hold 53 concepts, including 7 datetime `stale_after` values and 2 top-level Attested
  Computations. No published bundle has a verification older than `generated.at`; the spec's own
  worked example (`computations/revenue.md`, SPEC.md:921-964) is inlined in the test for that case.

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
- A computation contract (#367) is written from the record's `contract.*` keys at the top level, in
  the spec's shape (`runtime`, `computation`, `parameters` as flow mappings, `executor` with
  `resource` and `receipt`, `attester` with `resource`). A word, path or name is written as a plain
  scalar, so the spec owner's bundle comes back in its own spelling; anything a YAML reader could
  take for another type is a JSON string literal.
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

**Timestamps on export (#367).** An instant is never rewritten, but one spelling can be:

- `stale_after` goes back exactly as the author wrote it, `+00:00` or `Z`, date or datetime, because
  the record stores the text and derives the instant. Round-trip fidelity requires this: the value
  is part of the content hash, so rewriting it would change the record a re-import produces.
- `generated.at` and `verified[].at` are written from the stored instants (`validFrom` and the
  verification events), in `Instant.toString()` form: `2026-07-10T21:14:56+00:00` comes back as
  `2026-07-10T21:14:56Z`. The instant is the same, and a re-import produces the same records, so
  fidelity does not require the original text and none is stored. On the spec owner's bundles this
  is the only difference a round trip makes outside `memory.*` (44 `generated.at` values).
- A key kept verbatim whose value was a one-line block (for example `attester:` with one indented
  line) goes back as a block. Before #367 it was written inline, which read back as a different
  value.
- **Unknown keys and values: export then import is the identity on `okf.*`** (#367,
  `OkfReimportTest` Q4, Q5).
  - An unknown key's name is written as it is when it is a plain name. Any other name the spec
    allows (`$schema`, `owner team`, `a:b`, a non-ASCII letter) is written as a quoted YAML key,
    which the import reads back, as the spec asks (SPEC.md:205-206).
  - Only a name holding a line break, or one under `memory.`, is left out. The concept lists such
    names under `memory.unexportedKeys`.
  - The import reads a one-line double-quoted value that is a valid JSON string as its text
    (`owner: "platform team"` keeps `platform team`); an invalid one is kept as written.
  - So the export quotes any one-line value a reader would take for a quoted string (`"C:\new"`,
    `""`), and any multi-line value whose lines cannot go back as a block.

**Lossiness, stated:**
- Bi-temporal validity survives only for this library's reader. OKF readers ignore `memory.*`, and
  `OkfImport` reports those keys as read past rather than absorbing them.
- To a generic reader a closed reading is a concept with `status: deprecated`, and its closing
  claims are text.
- Index prose and `log.md` are not exported: indexes are regenerated.
- A verification the import did not carry (one missing `by` or `at`) is not exported; the import
  report already listed it.

**Validated:**
- the export of the spec owner's `acme_retail` bundle passes `OkfValidator` clean
  (`OkfSpecConformanceTest`)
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
  server's `POST /api/v1/memories/maintenance`) closes every open memory whose `stale_after` has
  come with an `InvalidationReason.STALE` claim at its instant (a datetime's own, a date's start,
  UTC), recorded when maintenance ran. The REST `staleAfter` field takes the same two forms (#367).
  Maintenance is explicitly triggered, never scheduled, so a passed date that has not been through
  maintenance is still recalled. Nothing is deleted.
- A stale memory re-asserted with a later date, or with none, is a different content hash, so it is
  admitted as a new current memory and reappears; the stale reading stays closed. Re-asserting the
  same passed date is an `ExactDuplicate` and changes nothing.
- `/api/v1/config` reports the policy under `authoredLifecycle`.

Tests: `AuthoredLifecycleTest` (memory-core), and the import, export and round trip in
`OkfImportTest` and `OkfExportTest`.
