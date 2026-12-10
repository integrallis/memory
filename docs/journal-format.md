# The admission journal, line format v1

The journal (`memory.server.audit.journal`) is newline-delimited JSON, one line per decision, flushed
per line. Every operation that changes a record writes one (#50): admission and its outcomes, direct
writes, supersession (the closed version and the replacement), retirement and invalidation events,
verification, review resolutions, outright and scoped forgets (a scoped forget retires, see below),
and segment erasure. Reads that an
auditor asks about are journalled too (`GRANT_USED`, `ACCESS_DENIED`, #83).

| key | always | meaning |
|---|---|---|
| `v` | yes | the format version, `1`; a reader of v1 refuses any other |
| `seq` | yes | per-scope sequence, contiguous, monotonic across restarts over a file journal |
| `at` | yes | when the decision was taken (ISO-8601) |
| `scope` | yes | the segment key (tenant and scope joined by U+001F) |
| `recordId` | yes | the record decided about; `(read)`, `(event)`, `(construction)`, `(proposal)`, `(forget)` or `(task)` for read, event, construction, accepted-proposal, scoped-forget and settled-task lines |
| `outcome` | yes | ADMITTED, EXACT_DUPLICATE, NEAR_DUPLICATE, SUPERSEDED, SUPERSESSION_REFUSED, RETIRED, EXCISED, VERIFIED, REFUSED, CONFLICT, GRANT_USED, ACCESS_DENIED, EVENT_NO_MATCH, CONSTRUCTED, PROPOSAL_ACCEPTED, FORGET_PREVIEWED, FORGET_APPLIED, STALE_SOURCE, TASK_SETTLED |
| `authority` | yes | the write authority the decision carried (#22), `UNSPECIFIED` for internal writes |
| `subject`, `predicate` | when a claim | the claim's subject and relation |
| `otherId` | when there is one | the record duplicated, superseded, or replacing this one; for NEAR_DUPLICATE the neighbour, for SUPERSESSION_REFUSED the incumbent left standing |
| `detail` | yes | a short human-readable reason |
| `agent` | when there is one | the agent that produced the line (#307): the agent component of the scope the memory, staged memory or task was written under. Journal reads use it under agent privacy ([agent-isolation.md](agent-isolation.md#the-journal)); lines written before it existed carry none |
| `namedIds` | on lines written since #686 | every stored record id the detail names, joined by U+001F; empty when it names none. Lines written before it carry none, and a v1 reader that predates it skips it |

A reader is shown only the lines it may see ([agent-isolation.md](agent-isolation.md#the-journal)),
but `seq` is numbered over every line of the segment, so the gaps between the sequences a reader
sees count the decision lines it was not shown (#653, owner decision to keep the format stable). A
gap discloses activity counts only: that N decisions about records hidden from the reader happened
between two lines it can see, and so within the time between those two lines' `at` values. It never
discloses which ids or what content. A line about a record the reader may not read is not shown,
and neither is a line whose own record was not stored (a duplicate, a refused supersession) when
its `otherId` names a record the reader may not read, since its claim and detail describe that
record; a line about a record the reader does read shows no `otherId` it may not read
(`HiddenIdJournalProbeTest`, review of #669). A line names another record in `otherId`, never in
its `detail` alone; a semantic near-duplicate refusal names its original there. Every line also
states in `namedIds` the stored records its detail names, `otherId` included when the detail
repeats it (#686): a `STALE_SOURCE` line's marked sources, a `PROPOSAL_ACCEPTED` line's changes, a
reassertion's closed reading, a task revert's records. A journal read checks those ids, never the
detail text. When one is a record the reader may not read, the line is not shown if it is about no
record the reader reads, and otherwise is shown with its detail replaced by `detail withheld: names
a record you cannot read` (`JournalNamedIdsTest`, `JournalDetailIdsConformanceTest`; every writer
states `namedIds`, `JournalEntrySitesTest`). A line written before `namedIds` existed does not say
what its detail names: its detail is shown as written to a reader who may read every record of the
segment, and replaced by `detail withheld: line predates namedIds` for every other reader. A record
that is no longer stored (purged by erasure) counts as one the reader may not read, unless the reader
is a full reader of the segment (#684): the segment's own subject user, or a reader of every record
of the segment (a record agent privacy keeps from the user does not make the user a partial
reader). It applies to an id in `namedIds`, which lists only ids stored when
the line was written, and the `otherId` of a line about a candidate that was never stored. A line
whose `recordId` is a non-record marker (`(task)`, `(proposal)`, `(forget)`, `(read)` and the other
markers above) carries a task, proposal or preview id as its `otherId`, and is not withheld for it;
nor is a line about a record the reader reads, whose `otherId` may be a session turn
(`PurgedRecordJournalTest`). A caller's own words in a detail (an
invalidation's reason or reference) are not read for ids: they name only what their author already
knew.

A `REFUSED` line for a candidate that was never stored (refused by write policy, quota or a locked
segment) is a line naming no stored memory, so every principal of the segment that is not an
isolated agent sees it. It shows the candidate's own `subject` and `predicate` only to the
segment's own subject user; every agent and service sees the line without them, even one that reads
every stored record, since the candidate's content might have needed a clearance that reader lacks
(#683). Operators read both in the audit file. Read-side lines (`ACCESS_DENIED`, `GRANT_USED`,
withheld reads) share the sequence of the last decision and leave no gap (#643), so a probe for an
id cannot tell a hidden id from an absent one. A reader that can also write can still learn about
hidden activity: a write takes the next sequence, so writing before and after an event and
comparing its own lines' sequences tells whether hidden decisions happened in between, and a write
that is answered as a duplicate of a hidden record leaves a gap where its own line would be.

Keys appear in the order above. A field that changes meaning bumps `v`; an added field does not, but
the committed fixture (`memory-core/src/test/resources/journal/v1-fixture.ndjson`) must round-trip
byte for byte (`JournalFormatV1Test`), so an encoding change is caught either way.

A record's history (`AdmissionJournal.history`, facade `journalHistory`, REST
`GET /api/v1/audit/journal`) is every line naming it, as its `recordId` or as the `otherId` of a
line about another record (a claim that superseded it, one it left standing, a duplicate of it),
following `otherId` forward from each retirement or supersession, in sequence order: the record's
validity timeline from the journal alone.

A `CONSTRUCTED` line (#55) records a scope's construction: its first admission, or its first
admission after the construction in force changed. Its detail names the revision, the first twelve
characters of the construction's fingerprint, and the fields that changed (`docs/construction.md`).

A `PROPOSAL_ACCEPTED` line (#29) follows the lines an accepted dreaming proposal's changes wrote on
their own paths. Its `recordId` is `(proposal)`, its `otherId` the proposal id, its authority
`CONSOLIDATION`, and its detail names who accepted it, the state hash it was accepted at, and what
each change did. A rejected proposal writes no line (`docs/dreaming.md`). One whose changes stopped
partway writes a line saying `PARTIALLY accepted`, how many changes were applied, and the kind of
exception the failing change threw; its message, which may name any record, is handed to the caller
that accepted and is not journalled (#686).

A settled task scope (#292, [task-scopes.md](task-scopes.md)) writes one `TASK_SETTLED` line:
`recordId` `(task)`, `otherId` the task id, the authority the settlement carried (the success's, or
`AGENT` for an unsettled task promoted under `PROMOTE`; `UNSPECIFIED` for a failure or abandonment),
and a detail naming the outcome, how the notes were settled (promoted, merged into the parent task,
or discarded) and the counts, with any evidence the success declared. It follows the lines its notes
wrote on their own paths: an admission line for each promoted note, and a `RETIRED` line for each
discarded one, whose detail reads `staged in session <task id>, dropped unpromoted: <why> (<n>
staged)`.

A scoped forget (#85) writes these lines. Its dry run is a read-side `FORGET_PREVIEWED` line
(`recordId` `(read)`). The detail names who previewed, the preview id, the selector, how many
memories matched, and the segment state hash the preview is bound to. Because it is a read, it does
not move that hash. An apply writes one `RETIRED` line per memory it retires. Each carries the
apply's authority and a detail naming the preview id, the selector, the caller and the reason
given. Then one `FORGET_APPLIED` line (`recordId` `(forget)`, `otherId` the preview id) says how many
of the listed memories were retired and at which state. An apply that the write policy refuses
writes a `REFUSED` line. One refused because the segment moved since the dry run writes a `CONFLICT`
line. Both have `recordId` `(forget)` and the preview id as `otherId`. A scoped forget never writes
`EXCISED`: it retires memories, and only erasure removes bytes.

When a source is retired, the derived records that cite it (#267) write lines of their own under the
store's derived-source policy (`memory.server.derived.on-source-retired`, off by default). Under
`flag`, and under `retire-exclusive` while some sources are still current, each derived record
writes a `STALE_SOURCE` line: `otherId` is the retired source, the authority is `CONSOLIDATION`, and
the detail names the reasons and the record's `staleSource` mark. Under `retire-exclusive`, a
derived record whose sources are all retired writes a `RETIRED` line: `otherId` is the last source
to go, and the detail says `SOURCE_RETIRED`. If the write policy does not let `CONSOLIDATION`
retire, the record writes a `REFUSED` line and is flagged instead. These lines follow the source's
own line. There is no single-record hard delete (`MemoryStore.forget(scope, id)` was removed by
#470): records leave the store's bytes only by segment erasure, which writes one `EXCISED` line.

The policy decides only what the store does to the derived record. With consolidation on, the
consolidation tier re-derives its own summaries under every value, `off` included, whenever a
source leaves: a correction or a `PUT` (#276), a `DELETE` or a scoped forget (#267). Each summary
it replaces writes a `RETIRED` line (SUPERSEDED, naming the replacement, or SOURCE_RETIRED when no
source is left), and each replacement an admission line. These follow the removal's own lines.

A compaction pass (#268) acts under `CONSOLIDATION`. If the write policy refuses it, it writes one
`REFUSED` line (`recordId` `(compaction)`) naming the operation, and retires nothing. A record the
pass would have retired but kept, because it is pinned or its trust is above the survivor's or the
summary's, writes a `REFUSED` line with its own id. The `otherId` is the survivor or summary.

## Task reverts

A task revert (#293, `POST /api/v1/memories/task-revert/apply`) writes one `RETIRED` line per record
of the task it retires and one `ADMITTED` line per version it writes, each with the detail `task
revert <revertId> by <caller>: ...`. A retired record that was held for review has its review item withdrawn, named in its `RETIRED`
line's detail. A reinstated version's `otherId` is the task write that had
superseded the belief; a version held for review names the earlier belief as `otherId` and the
review item in the detail. A revert refused by the scope's policy writes a `REFUSED` line, and one
whose segment moved since its dry run a `CONFLICT` line, both with `recordId` `(task-revert)`.
