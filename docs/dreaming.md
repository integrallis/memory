# Dreaming: the job contract, proposal format v1

A dreaming job reads one segment's memory and the conversations behind it, and proposes the next
generation of that memory. It never changes what it read. This page covers the contract (#27):
what goes in, what comes out, and how a proposal is serialised. The stages that do the
consolidation work are #28, review and acceptance are #29, and triggers are #30; none of them
exists yet.

## Inputs

**A generation** (`memory-core` `dreaming.Generation`) is one segment's memory at one point:

- every record in the segment, current and closed (`MemoryStore.records`), ordered by id
- every journal entry for the segment (`MemoryStore.journalEntries`), ordered by sequence, or
  *absent* when the store has no readable journal. Absent is not the same as empty.

`Generation.of(store, scope)` reads both under the store's write lock (`MemoryStore.snapshot`), so
no admission, supersession, invalidation, forget or erasure lands between them. Recall's access-time
write-back and read-side journal lines (`GRANT_USED`, `ACCESS_DENIED`) do not take that lock and can
still land during a snapshot.

A generation is identified by `contentHash()`: SHA-256 over the segment key, each record's
`MemoryRecordCodec` encoding (the bytes the store persists), and each journal line
(`docs/journal-format.md`) or a marker that there is no journal, every field length-prefixed. The
hash covers access state, so a recall between two snapshots changes it. Its position is
`sequence()`, the sequence of the last journal entry it includes.

**Transcripts** (`dreaming.Transcript`) are a session id and its messages. A transcript's hash
covers role, time and text of each message; `persistedAt` is processing state and is excluded.

Both are immutable values, and a job is given no store. That is how "the input is never modified"
is enforced: the job has nothing it could write to. `DreamContractTest` checks it over 40 seeded
segments (supersessions, retirements, journal) against a stage that tries to clear every list it
is handed: the generation's record and journal bytes, the store's own snapshot, and the transcript
hashes are identical before and after every run.

## Output

`Dream.propose(scope, generation, transcripts)` returns a `ProposedGeneration`. It is a value,
not an applied change. It carries:

- `basis`: the input generation's hash, record count, journal entry count (absent without a
  journal) and last sequence. #29 applies a proposal only to a store whose generation still
  hashes to the basis.
- `transcripts`: a reference (session, message count, hash) to each transcript read.
- `stages`: every stage that ran, in order.
- `changes`: each one is a `Change` with an operation, a target, a proposed record, and a
  `Deliberation`.

| operation | target | record |
|---|---|---|
| `ADD` | none | the new record |
| `SUPERSEDE` | the record closed | its replacement |
| `INVALIDATE` | the record closed | none |
| `VERIFY` | the record confirmed | none |

There is no delete operation.

A **deliberation** names the stage, the inputs cited (at least one), a rationale, and the authority,
which is always `CONSOLIDATION`. Any other authority is refused at construction. An input is either
a record of the generation at a content hash, or a transcript span `[from, to)`.

`StagedDream` runs its stages in order over the same input, so each stage sees the generation and
not the previous stage's output. It refuses a stage whose change:

- names another stage
- targets or cites a record the generation does not hold, or cites one at a different hash
- cites a span the transcripts do not have
- proposes a record id that is already taken
- proposes a record in another segment

A refusal fails the whole job. No partial proposal is returned.

### Ran-and-found-nothing, never ran, and no run

- `DreamStage.identity()` runs and proposes nothing. A job containing it produces a proposal with
  no changes (`isIdentity()`) whose `stages` include `"identity"`.
- A stage missing from `stages` did not run (`Dream.noop` runs none).
- A job that did not run produced no proposal. The caller holds `Optional.empty()`.

These three serialise differently, or not at all.

## Serialised form, version 1

`ProposedGeneration.toJson()` writes one line of JSON. `ProposedGeneration.parse` reads it.
Members always appear in this order, and absent optional members are omitted:

| key | always | meaning |
|---|---|---|
| `v` | yes | format version, `1`. A v1 reader refuses any other version. |
| `id` | yes | SHA-256 (hex) of the UTF-8 bytes of this same line with the `id` member left out |
| `tenant`, `scope` | yes | the segment |
| `proposedAt` | yes | when the job ran (ISO-8601) |
| `basis` | yes | `{hash, records, journalEntries?, seq?}` |
| `transcripts` | yes | `[{session, messages, hash}]` |
| `stages` | yes | stage names, in run order |
| `changes` | yes | `[{op, stage, authority, target?, record?, inputs, rationale}]` |

A change's `record` is the record's `MemoryRecordCodec` encoding (currently `v3`) as a JSON string.
It is not re-described in JSON, so a record has one format, versioned once. Each `inputs` element is
either `{record, hash}` or `{session, from, to}`.

Because the id is derived from the content, an edited line no longer matches its id, and `parse`
refuses it. A field that changes meaning bumps `v`. An added field does not. Either way, the
committed fixture `memory-core/src/test/resources/dreaming/proposal-v1-fixture.ndjson` must be
what `ProposalFormatV1Test` builds and must read back to the same values, so any encoding change
fails there first. The fixture holds one proposal with every operation and both kinds of citation,
and one identity proposal over a generation with no journal.

`GET /api/v1/config` reports `dreamContract`, the format version this build reads and writes.
