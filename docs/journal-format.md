# The admission journal, line format v1

The journal (`memory.server.audit.journal`) is newline-delimited JSON, one line per decision, flushed
per line. Every operation that changes a record writes one (#50): admission and its outcomes, direct
writes, supersession (the closed version and the replacement), retirement and invalidation events,
verification, review resolutions, outright and scoped forgets, and segment erasure. Reads that an
auditor asks about are journalled too (`GRANT_USED`, `ACCESS_DENIED`, #83).

| key | always | meaning |
|---|---|---|
| `v` | yes | the format version, `1`; a reader of v1 refuses any other |
| `seq` | yes | per-scope sequence, contiguous, monotonic across restarts over a file journal |
| `at` | yes | when the decision was taken (ISO-8601) |
| `scope` | yes | the segment key (tenant and scope joined by U+001F) |
| `recordId` | yes | the record decided about; `(read)`, `(event)`, `(construction)` or `(proposal)` for read, event, construction and accepted-proposal lines |
| `outcome` | yes | ADMITTED, EXACT_DUPLICATE, NEAR_DUPLICATE, SUPERSEDED, SUPERSESSION_REFUSED, RETIRED, EXCISED, VERIFIED, REFUSED, CONFLICT, GRANT_USED, ACCESS_DENIED, EVENT_NO_MATCH, CONSTRUCTED, PROPOSAL_ACCEPTED |
| `authority` | yes | the write authority the decision carried (#22), `UNSPECIFIED` for internal writes |
| `subject`, `predicate` | when a claim | the claim's subject and relation |
| `otherId` | when there is one | the record duplicated, superseded, or replacing this one |
| `detail` | yes | a short human-readable reason |

Keys appear in the order above. A field that changes meaning bumps `v`; an added field does not, but
the committed fixture (`memory-core/src/test/resources/journal/v1-fixture.ndjson`) must round-trip
byte for byte (`JournalFormatV1Test`), so an encoding change is caught either way.

A record's history (`AdmissionJournal.history`, facade `journalHistory`, REST
`GET /api/v1/audit/journal`) is every line naming it, following `otherId` forward from each
retirement or supersession, in sequence order: the record's validity timeline from the journal
alone.

A `CONSTRUCTED` line (#55) records a scope's construction: its first admission, or its first
admission after the construction in force changed. Its detail names the revision, the first twelve
characters of the construction's fingerprint, and the fields that changed (`docs/construction.md`).

A `PROPOSAL_ACCEPTED` line (#29) follows the lines an accepted dreaming proposal's changes wrote on
their own paths. Its `recordId` is `(proposal)`, its `otherId` the proposal id, its authority
`CONSOLIDATION`, and its detail names who accepted it, the state hash it was accepted at, and what
each change did. A rejected proposal writes no line (`docs/dreaming.md`).
