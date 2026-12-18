# Dreaming: the job contract, proposal format v1

A dreaming job reads one segment's memory and the conversations behind it, and proposes the next
generation of that memory. It never changes what it read. This page covers the contract (#27):
what goes in, what comes out, and how a proposal is serialised. The built-in stages (#28) are
under [Stages](#stages-28) and review and acceptance under [Review and acceptance](#review-and-acceptance-29).
When a job runs on its own is covered under [Triggers](#triggers-30) below.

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

A generation also has a `stateHash()` (#29): the same digest with the two unlocked writes left
out. Each record is encoded with its access state (`lastAccessedAt`, `accessCount`) reset, and
journal lines whose `recordId` is `(read)` are skipped. It moves when something is written under the
lock and not when something is read. Acceptance compares it.

**Transcripts** (`dreaming.Transcript`) are a session id and its messages. A transcript's hash
covers role, time and text of each message; `persistedAt` is processing state and is excluded. A
turn whose model call failed (#296, `MemoryMessage.isFailed()`) is not in a transcript: the facade
builds transcripts from `WorkingMemory.contextMessages()`.

Both are immutable values, and a job is given no store. That is how "the input is never modified"
is enforced: the job has nothing it could write to. `DreamContractTest` checks it over 40 seeded
segments (supersessions, retirements, journal) against a stage that tries to clear every list it
is handed: the generation's record and journal bytes, the store's own snapshot, and the transcript
hashes are identical before and after every run.

## Output

`Dream.propose(scope, generation, transcripts)` returns a `ProposedGeneration`. It is a value,
not an applied change. It carries:

- `basis`: the input generation's content hash, record count, journal entry count (absent without
  a journal), last sequence, and state hash. #29 applies a proposal only to a segment whose
  generation still has that state hash.
- `transcripts`: a reference (session, message count, hash) to each transcript read.
- `stages`: every stage that ran, in order.
- `changes`: each one is a `Change` with an operation, a target, a proposed record, and a
  `Deliberation`.

| operation | target | record |
|---|---|---|
| `ADD` | none | the new record |
| `SUPERSEDE` | the record closed | its replacement, or none when the change names a `survivor`: a record the generation already holds, which the target is closed in favour of |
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
| `basis` | yes | `{hash, records, journalEntries?, seq?, state?}`; `state` was added for #29 and is absent from lines written before it |
| `transcripts` | yes | `[{session, messages, hash}]` |
| `stages` | yes | stage names, in run order |
| `changes` | yes | `[{op, stage, authority, target?, record?, survivor?, inputs, rationale}]`; `survivor` was added for #28 and is absent from lines written before it |

A change's `record` is the record's `MemoryRecordCodec` encoding (currently `v3`) as a JSON string.
It is not re-described in JSON, so a record has one format, versioned once. Each `inputs` element is
either `{record, hash}` or `{session, from, to}`.

Because the id is derived from the content, an edited line no longer matches its id, and `parse`
refuses it. A field that changes meaning bumps `v`. An added field does not. Either way, the
committed fixture `memory-core/src/test/resources/dreaming/proposal-v1-fixture.ndjson` must be
what `ProposalFormatV1Test` builds and must read back to the same values, so any encoding change
fails there first. The fixture holds one proposal with every operation and both kinds of citation,
and one identity proposal over a generation with no journal. `proposal-v1-survivor.ndjson` pins a
SUPERSEDE naming a survivor; the original fixture is unchanged by that field.

`GET /api/v1/config` reports `dreamContract`, the format version this build reads and writes.

## Stages (#28)

`DreamStages` holds four stages. Each matches text exactly and needs no model. Every change a stage
makes names that stage in its deliberation, under authority `CONSOLIDATION`.

| stage | change | when |
|---|---|---|
| `duplicate-merge` | SUPERSEDE naming a survivor | two current, open records of one type, in one scope (tenant, user, agent, session) and under one access policy, have identical content; the later one is closed in favour of the earlier, and nothing new is written |
| `stale-invalidation` | INVALIDATE | a turn contains the exact text of an open record stated before the turn (recorded before it, or for a fact extracted from a session, said in a source turn before it), right after the whole word `no`, `not`, `wrong`, `incorrect` or `correction` |
| `verification-backfill` | VERIFY | a turn contains the exact text of an open record stated before it, right after the whole words `yes`, `correct`, `that's right` or `true`, and the record carries no verification from that turn (the rationale names the session and turn, and acceptance records it in the verification's note) |
| `pattern-notes` | ADD, or SUPERSEDE of the record's previous note | an open record's exact text appears in two or more of its owner's sessions (a turn retracting it does not count), and the record has no note yet, or its note names fewer of those sessions. The note reads `Recurs across N sessions (s1,s2) from <record id>: <text>`; its id is a SHA-256 of the record id and the sorted session ids; it carries only `derivedFrom` and `dreaming.patternOf` (never the record's claim keys), takes the record's access policy, and is never itself noted |

Each stage is a switch, off by default because no stage has been measured here (#31):

| switch | server property | facade |
|---|---|---|
| duplicate merge | `memory.server.dreaming.stages.duplicate-merge` | `Memory.Builder.dreamStages(List.of("duplicate-merge", ...))` |
| stale invalidation | `memory.server.dreaming.stages.stale-invalidation` | as above |
| verification backfill | `memory.server.dreaming.stages.verification-backfill` | as above |
| pattern notes | `memory.server.dreaming.stages.pattern-notes` | as above |

**Ownership.** A stage acts on a record from a session's turns only when the session's owner owns
the record: the session's agent is the record's agent (or neither has one), and a record private to
a named owner names that one. One agent's conversation never retracts, confirms or notes another
agent's memory. Duplicate merge compares records only within one scope and access policy.

**Provenance.** A pattern note is recognised only by what the engine stamps: `dreaming.patternOf`,
the `proposal` id acceptance writes, and authority CONSOLIDATION. None of these can be stated by a
caller (`EngineProvenance`):
- every user-facing surface writes through `SecuredMemoryStore`'s caller paths, which refuse the
  system authority CONSOLIDATION and the reserved keys `supersededBy`, `supersedes`, `proposal`,
  `wm.sourceTurns`, `wm.sourceSession` and `dreaming.*`;
- the engine's own writes (dreaming acceptance, consolidation's summaries, derived trunks) use
  `admitDerived`, `supersedeDerived` and `admissibleDerived`. These need the store's engine token,
  which `Memory` claims when it builds the store (`claimEngineToken`, once per store), so a library
  embedder holding `memory.secured()` cannot call them;
- a staged record (a task note, `WorkingMemorySessions.stage`) is the caller's, promoted on its
  behalf. Staging refuses engine provenance, and promotion refuses any staged record carrying it.

**Threat model.** Engine provenance is enforced against every surface (REST, MCP, CLI, the Spring
AI and LangChain4j adapters) and every caller path. Code running in the embedding JVM is trusted and
can bypass it by design: it can reach `Memory.engine()` directly, wrap the engine in a second
`SecuredMemoryStore` and claim that store's token, or use reflection. The token and the caller
checks protect against surface callers and against accidental misuse, not against the embedder.
`EngineTokenTest.inProcessCodeIsTrustedByDesign` asserts this boundary.

A fact extracted from a session is dated at the turns promotion stamps in `wm.sourceTurns`, never at
a caller-stated `derivedFrom`.

**Composition.** Stages that make sense alone can together propose what acceptance would refuse
whole. A job of stages resolves that before it returns:

1. An INVALIDATE wins on its target. Of several on one record, the first is kept, by stage order
   and then the stage's own order.
2. A merge whose survivor an INVALIDATE closes does not drop its group: the members still open are
   merged into the earliest of them in the same proposal. Otherwise a SUPERSEDE is dropped when its
   target or survivor is closed by an INVALIDATE or an earlier SUPERSEDE, or when its target is an
   earlier SUPERSEDE's survivor.
3. A SUPERSEDE writing a replacement, a VERIFY or an ADD that concerns a record another stage's
   change closes is dropped.

A retracted duplicate pair is therefore retracted twice, not merged. `DreamInvariantTest` is the
acceptance test. It runs several rounds that interleave writes and turns, with three owners (agent
memories private) and all 15 combinations of stages, over fixed seeds. Every round's proposal must
be accepted whole, a re-run must be idle, no change may act outside its session's owner, and no kept
change may cite a record another closes. `DreamCompositionTest` adds randomized single-round
fixtures.

Every stage settles: accepting a proposal and running again over the same inputs proposes no
changes and the run succeeds, for each stage alone and for all four together (`DreamIdempotenceTest`,
`DreamStagesHttpTest`, e2e scenarios 21-24 and 34), including after a user write the old turns do not speak of.

The switched-on stages run in the order of the table, whatever order they are given in. With none on,
the job is the identity stage. A stage switched on beside an application's own `Dream` bean stops
the server, and `dreamStages` beside `dream` fails `Memory.Builder.build`, since a run calls one job.
`/api/v1/config` reports `dreaming.stages` (the job's stages in run order: `identity` by default,
`unknown` for an application's job that does not list its stages), `dreaming.stage.<name>` for each
switch, and `dreaming.stagesEvidence` (`unmeasured`).

## Review and acceptance (#29)

A kept proposal is reviewed, then accepted or rejected. `ProposalReview` (memory-facade) does this
over a store, its secured face and a cadence. The facade's `Memory` delegates to it, and so does the
workbench.

| facade | REST (`/api/v1/dreaming`) | what it does |
|---|---|---|
| `proposals(who, scope)` | `GET /proposals` | the segment's kept proposals, oldest first |
| `proposalDiff(who, scope, id)` | `GET /proposals/{id}/diff` | the proposal as a diff against the segment now |
| `acceptProposal(who, scope, id)` | `POST /proposals/{id}/accept` | commits it, or refuses with 409 |
| `rejectProposal(who, scope, id)` | `POST /proposals/{id}/reject` | discards it and writes nothing |

**The diff** (`ProposalDiff`) has one entry per change, in order. Each entry holds:

- the change's operation and target
- `before`: the target as the segment holds it now
- `after`: the record the change writes (ADD, SUPERSEDE)
- the deliberation: stage, rationale and cited inputs

`current` says whether the segment is still at the proposal's state hash. Reading the diff writes
nothing.

**Acceptance is a compare-and-set.** `accept` embeds the proposal's records first. It then takes
the store's write lock (`MemoryStore.atomically`) and reads the generation under that hold. It
compares the generation's `stateHash()` with the `state` the proposal recorded. If the segment
moved, `StaleProposalException` is thrown and nothing is applied. The exception's message names
what changed:

- the state hash before and after
- the record count before and after
- each journal line written since the basis's last sequence, as outcome and record
- each cited record whose content hash moved

`currentState()` is the hash to dream again against. REST answers 409 and sends that hash as the
ETag. Of two acceptances on one basis, the first commits and moves the segment, and the second then
finds it moved. A proposal that another caller already accepted or rejected is refused the same way.
A refused proposal stays kept, so it can still be read and rejected.

The precondition is the state hash, not `contentHash()`. The content hash covers access state and
read-side journal lines, and neither takes the lock. With the content hash, a reviewer recalling the
records a proposal cites would make the proposal stale. `ProposalReviewTest` checks that a recall
moves the content hash and leaves the state hash and the acceptance unaffected.

Before the first write, under the same hold, acceptance refuses with `ProposalRefusedException`
(REST 409) and applies nothing in each of these cases:

- the segment's write policy does not let `CONSOLIDATION` admit, or does not let it supersede when
  the proposal closes a record
- a target is gone, or the caller may not reach it (agent isolation)
- a SUPERSEDE or INVALIDATE target is already closed, or one target is closed twice
- a SUPERSEDE's survivor is gone, already closed, unreachable, or closed by another change of the
  same proposal
- an ADD or SUPERSEDE record's id is already in the segment or written twice. Admitting it would
  overwrite a record, and an accepted proposal must lose none.

**Each change takes the path a direct write takes**, as the accepting principal:

| change | path | journal line |
|---|---|---|
| ADD | `SecuredMemoryStore.admit` | the admission's decision |
| SUPERSEDE | `SecuredMemoryStore.supersede` (no hash; the generation CAS covers it) | RETIRED for the target, then the replacement's decision |
| SUPERSEDE naming a survivor | `SecuredMemoryStore.retireInFavourOf`: a `SUPERSEDED` claim caused by the survivor's content hash, provenance the proposal id, and `supersededBy=<survivor>` on the target | RETIRED |
| INVALIDATE | `SecuredMemoryStore.invalidate` with a `CONTRADICTED` claim whose provenance is the proposal id | RETIRED |
| VERIFY | `SecuredMemoryStore.verify`; the verification confers the trust the target already has and its note names the proposal | VERIFIED |

A written record carries `authority=CONSOLIDATION` and `proposal=<id>`. After the changes, one
`PROPOSAL_ACCEPTED` line names the proposal, who accepted it and what each change did
(`docs/journal-format.md`).

A write path can still fail after preflight, for example when storage refuses a write. Completed
changes remain applied. Both acceptance routes return HTTP 409 with `success=false`, the error
explanation, and `data.status="incomplete"`. `data.applied` lists completed changes in the same
shape as a successful acceptance: `index`, `op`, optional `target` and `record`, and `outcome`.
The list can be empty if the first change failed. It describes completed operations, not a
transactional guarantee about side effects of the failing operation.

The proposal is consumed and its review item closed; retrying the same proposal cannot resume it.
The `PROPOSAL_ACCEPTED` journal line records the incomplete acceptance. Inspect the current state
before proposing further changes. `PartialProposalResponseHttpTest` injects failures on the first
and second writes through both REST routes and verifies the response, stored records and closed
review item.

**Rejection leaves no trace.** It stops keeping the proposal. It writes no record and no journal
line. `ProposalReviewTest` compares every record's persisted bytes and every journal line before
and after a rejection.

**Who may review.** Listing and reading a diff need what reading a proposal needs: the caller acts
for the segment, and is not an agent while agent memories are private (#83). Accepting and rejecting
are writes, so a read-only attachment (#23) is also refused. These calls have rows in
`AgentIsolationConformanceTest`.

The server uses a `Dream` bean when the application defines one, or the built-in stages switched on
under [Stages](#stages-28). Otherwise it uses the identity stage, whose proposals change nothing.
Auto-accept per profile (#36) is not implemented.

## In the review queue (#84)

Every proposal with changes is also a review item, so one queue (`Memory.reviewItems`,
`GET /api/v1/review`) lists conflicts, inferred records and proposals. The queue is an index over
the paths above, not another way to apply a proposal.

**Why one item per proposal, not one per change.** A proposal is accepted whole, as one
compare-and-set against the state hash it was computed from. After any one change landed, the
segment would have moved and every other change of that proposal would be stale, so a per-change
decision could not be honoured. INVALIDATE and VERIFY changes also have no candidate record for an
item to name.

**Opening.** When a run produces a proposal with changes, `DreamCadence` calls
`MemoryStore.queueProposal` before it keeps the proposal. The item has:

- kind `PROPOSAL`
- `candidateId`: the proposal id
- `derivedFrom`: the records the changes act on
- `evidence`: the stages that ran, the count of each operation, and the basis state hash

An identity proposal opens no item, because there is nothing to decide. Opening writes the item
only: no record and no journal line. The state hash does not move, so queueing a proposal does not
make it stale.

**Resolving the item decides the proposal** (`Memory.resolve`, `POST /api/v1/review/{id}/resolve`):

| action | what happens |
|---|---|
| ACCEPT_CANDIDATE | `ProposalReview.accept`: the same CAS, preflight refusals and journal lines; 409 when stale or refused before writing (item stays open), or incomplete (completed changes returned, item closed) |
| KEEP_INCUMBENT, DISMISS | `ProposalReview.reject`: nothing written, journal unchanged |
| KEEP_BOTH | refused (400): it has no meaning for a proposal |

Before routing, the resolver's authority is checked against the segment's write policy, as for any
resolution (#164). It must be allowed to admit, and to supersede when the proposal closes a record.
A conflict's refused resolution is journalled REFUSED. This refusal is not, because a journal line
would move the state hash and make the proposal it refused stale.

**Deciding on the proposal paths closes the item** with the decider's id and authority
`CONSOLIDATION`. A partial acceptance closes it with the partial detail. Closing writes no record or
journal line, so a rejection still leaves the journal byte-for-byte unchanged.

**Items whose proposal is gone are closed** as DISMISS by `dreaming`, naming why. This covers a
proposal dropped to stay within `DreamCadence.RETAINED`. It also covers every open proposal item
when a cadence starts over a store: proposals are kept in memory only, so after a restart nobody
holds them. An item that is resolved after its proposal was decided elsewhere is closed by
KEEP_INCUMBENT or DISMISS, and ACCEPT_CANDIDATE answers 404.

**Who may resolve.** The rules are those of the proposal paths. The caller must act for the
segment, a read-only attachment is refused, and an agent is refused while agent memories are
private. Such an agent is also not shown proposal items when it lists the queue, and the withholding
is journalled as a read-side line. `MemoryStore.resolve` refuses a PROPOSAL item, so the engine
cannot close one without deciding its proposal.

**Dreamed records do not go through `queueInferred`.** That hook writes the record and a journal
line when the item is opened. For a proposal, that would make it stale at once and would leave a
retired record behind after a rejection. It stays the hook for inferences made outside a proposal.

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
- It calls `Dream.propose`. Unless a dream is configured (`Memory.Builder.dream`, or built-in
  stages through `Memory.Builder.dreamStages`), the job is `DreamStage.identity()` alone.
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
  not observed ending by this trigger; an expiry is reported to the session listener and the
  journal instead (#294).
- **Schedule.** A `DreamCadence.Ticker` calls `tick()` at most once a second (or once per period,
  if the period is shorter). `tick()` compares the facade's clock with the next due instant.

How a trigger fires once per condition:

- Turn and admission counts are one atomic counter per segment. A run fires when the incremented
  count is a multiple of the setting, so each multiple is seen by exactly one thread.
- Concurrent ends of one session are serialised by a claim on the session, and liveness is checked
  under that claim.
- A period is claimed by advancing the next due instant under a lock. A clock that jumped several
  periods fires once, not once per missed period.

Across a restart (#230):

- The schedule's next due instant is kept in the store, so a period that spans a restart still
  fires. A kept instant later than one period from now (left by a longer period) is brought
  forward to now plus the current period.
- The turn and admission counts are per process. A restart starts them again, which delays the
  next run by at most N-1 (or M-1) events.

A run executes on the thread that met the condition. A job that throws is counted and recorded and
does not propagate into the append, admission or session end that triggered it. `Memory.dream`
(`POST /api/v1/dreaming/run`) runs the job now, whatever the triggers say, and returns its failure
to the caller. That is the manual trigger for tests and benchmarks.
`GET /api/v1/dreaming/proposals/{id}` returns a kept proposal and its JSON line, for its own
segment only. The line a caller is shown leaves out the basis's `hash`, `records` and
`journalEntries`, and the summaries (`/run`, `/proposals`, `/proposals/{id}`, the diff) leave out
`basis` and `records`. Those count, and hash, the whole segment, including records the caller may
not read and the journal lines its refused reads wrote, so they would tell a hidden id from an
absent one. The store keeps the full line, the proposal's id is computed from it, and acceptance
compares the basis's `state`, which the caller is shown.

`GET /api/v1/config` reports:

- `dreaming.triggers` (active triggers, or `none`) and one `dreaming.trigger.*` line per setting
- `dreaming.dream`
- `dreaming.fired.{turns,admissions,session-end,schedule,manual}`: conditions met since start
- `dreaming.runs` and `dreaming.failures`: fired minus runs is the failures
- `dreaming.lastProposal`, `dreaming.lastCause` and `dreaming.lastRunAt`, since start
- `dreaming.countersSince`: says which of these keys count since start
- `dreaming.nextDue`: when the schedule is next due (empty without one)
- `dreaming.proposalsHeld` and `dreaming.proposalsDropped`

Tests drive the schedule with a clock they move and a ticker they call (`DreamCadenceTest`,
`MemoryDreamingTest`), so nothing sleeps.
