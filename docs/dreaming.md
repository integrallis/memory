# Dreaming: the job contract, proposal format v1

A dreaming job reads one segment's memory and the conversations behind it, and proposes the next
generation of that memory. It never changes what it read. This page covers the contract (#27):
what goes in, what comes out, and how a proposal is serialised. The stages that do the
consolidation work are #28 and review and acceptance are #29; neither exists yet. When a job runs
on its own is covered under [Triggers](#triggers-30) below.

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

## Triggers (#30)

`DreamTriggers` sets when the job runs without being asked. `DreamCadence` runs it. Every trigger
is off by default. No cadence has been measured here, and the sweep is #31.

| trigger | server setting | fires |
|---|---|---|
| every N turns | `memory.server.dreaming.trigger.every-turns` (0 = off) | each time a segment's appended-turn count reaches a multiple of N |
| every M admissions | `memory.server.dreaming.trigger.every-admissions` (0 = off) | each time a segment's admitted-memory count reaches a multiple of M |
| on session end | `memory.server.dreaming.trigger.on-session-end` | when `clearSession` ends a live session, before it is discarded |
| on a schedule | `memory.server.dreaming.trigger.schedule` (ISO-8601, e.g. `PT24H`; empty = off) | once per elapsed period, for every segment the store holds |

What a triggered run does:

- It reads `Generation.of(store, segment)` and the transcripts of the segment's live sessions,
  ordered by session id.
- It calls `Dream.propose`. Unless a dream is configured (`Memory.Builder.dream`), the job is
  `DreamStage.identity()` alone.
- It keeps the proposal in memory under its id, the newest 1,024 of them. It applies nothing.

Where each event is observed in the facade:

- **Turns.** The sessions tier's `append`, which `Memory.append` and the adapters call. A session
  saved directly with `WorkingMemorySessions.save` is not observed, as with the session listener.
- **Admissions.** The facade's governor, which `remember`, `supersede`, `promote` and the
  consolidation tier all report to. A decision counts when it stored its candidate: admitted, near
  duplicate, or a contradiction, whether adjudicated or left standing. These do not count:
  - an exact duplicate or a refusal, because neither stored anything
  - a write under `CONSOLIDATION` authority, so that a dream's accepted output does not schedule
    the next dream
- **Session end.** `Memory.clearSession`. A session already gone, or one that expired by TTL, is
  not observed ending.
- **Schedule.** A `DreamCadence.Ticker` calls `tick()` at most once a second (or once per period,
  if the period is shorter). `tick()` compares the facade's clock with the next due instant.

How a trigger fires once per condition:

- Turn and admission counts are one atomic counter per segment. A run fires when the incremented
  count is a multiple of the setting, so each multiple is seen by exactly one thread.
- Concurrent ends of one session are serialised by a claim on the session, and liveness is checked
  under that claim.
- A period is claimed by advancing the next due instant under a lock. A clock that jumped several
  periods fires once, not once per missed period.

A run executes on the thread that met the condition. A job that throws is counted and recorded and
does not propagate into the append, admission or session end that triggered it. `Memory.dream`
(`POST /api/v1/dreaming/run`) runs the job now, whatever the triggers say, and returns its failure
to the caller. That is the manual trigger for tests and benchmarks.
`GET /api/v1/dreaming/proposals/{id}` returns a kept proposal and its JSON line, for its own
segment only.

`GET /api/v1/config` reports:

- `dreaming.triggers` (active triggers, or `none`) and one `dreaming.trigger.*` line per setting
- `dreaming.dream`
- `dreaming.fired.{turns,admissions,session-end,schedule,manual}`: conditions met
- `dreaming.runs` and `dreaming.failures`: fired minus runs is the failures
- `dreaming.lastProposal`, `dreaming.lastCause` and `dreaming.lastRunAt`
- `dreaming.proposalsHeld` and `dreaming.proposalsDropped`

Tests drive the schedule with a clock they move and a ticker they call (`DreamCadenceTest`,
`MemoryDreamingTest`), so nothing sleeps.
