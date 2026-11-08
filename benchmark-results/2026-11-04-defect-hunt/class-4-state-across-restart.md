# Class 4: state lost or corrupted across a restart (defect hunt, 2026-11-04)

**Question.** Is there state that a deployment relies on and that a restart loses, resets or
corrupts? This covers state held only in memory, logs that a crash leaves torn, and indexes or
counters that are not rebuilt when a store reopens.

**Method.** Seven issues were filed from the survey (#217, #222, #227, #228, #229, #230, #234).
All seven are fixed; #228 and #230 after an owner decision.
Each got a test at the lowest layer that shows it:

- the store or journal itself, for a torn tail;
- the tier, for consolidation;
- the facade, for dreaming;
- the MCP server's startup path;
- the server over HTTP, for attachments.

Each user-visible defect on memory-server also got an end-to-end scenario with a `restart` step.
A defect counts as confirmed only when its test failed on `main` for the reason stated.

Paths are relative to the repository root. Line numbers are those on `origin/main` at `a956376`.

**Torn tails.** Both logs were tested with their last record cut at every byte offset, including
inside multi-byte characters and just before the newline. A tear is never dropped silently. Each
repair is:
- logged at WARNING with the bytes dropped;
- returned by the store or journal;
- reported on `/api/v1/config` as `recovery.<log>.tornBytesDropped`.

## Confirmed and fixed

Each got a red commit (the test alone), then a green commit (`Fixes #N`, with a CHANGELOG entry).

| # | Site | Defect | Test |
|---|---|---|---|
| #229 | `memory-store-embedded/.../FileDocumentStore.java:101-103, 410-416` | Replay skipped a torn final record and the writer appended after it. With one record after the tear, that write was lost silently. With two, the next open refused the log (`document log corrupt at record N`). Fixed: the log is cut to its last complete record, and the cut is forced to the device before any append. Only a newline commits a record. | `FileDocumentStoreTest` (every byte offset), `TornLogRecoveryReportedTest`, e2e `17-restart-after-a-torn-write` |
| #234 | `memory-api/.../AdmissionJournal.java:533-550` | A torn final journal line made `read()` throw. Behind `quiet()`, the whole journal read as empty, so every scope's sequence restarted at 0. Fixed: `toFile` cuts an unterminated final line before appending. `read()` ignores an unfinished line and still throws on a committed line that does not parse, so a v1 reader never cuts a v2 line. | `JournalCompletenessTest` (every byte offset), `TornLogRecoveryReportedTest`, e2e `17-restart-after-a-torn-write` |
| #217 | `memory-mcp-server/.../McpMemoryServerMain.java:85-88` | With `--data-dir`, the logs replayed but no index was rebuilt. Search found nothing, and a restored memory stored again was admitted as new. Fixed: `open` calls `reindexAll()`, and the `persistentIn` javadoc says the caller rebuilds. | `PersistedRestartTest` |
| #227 | `memory-core/.../consolidation/Consolidation.java:121-122, 229, 241, 250` | A tier rebuilt after a restart numbered from `sum-s1` again and overwrote the stored summary and its derivation trail. Fixed: the counters skip ids the store holds. | `ConsolidationTest.aTierRebuiltOverAPersistedStoreNeverOverwritesAnEarlierSummary` |
| #222 | `memory-security/.../Attachments.java:36` | Attachments lived only in memory, so a memory-server restart widened a read-only attachment. Fixed per the issue's option 1, scoped to memory-server: `attachments.log` in the data directory, and `/config` reports `attachmentsPersisted`. memory-mcp-server keeps re-applying `--read-only` at each start, as before. | `AttachmentRestartHttpTest`, `AttachmentsPersistenceTest`, e2e `16-restart-keeps-read-only-attachment` |

**Red evidence against the packaged server.**
- e2e 16 failed on its red commit at step 4: `GET /api/v1/attachments` answered `none` after the
  restart.
- e2e 17 was also run against a jar built from `origin/main` (`a956376`). It failed at step 3
  (no recovery keys).
- A variant of e2e 17 without the `/config` steps failed at step 7. The first memory written after
  the tear was gone, with no error.

## Fixed after an owner decision (2026-11-07)

These were first committed as red tests `@Disabled("#N: ...")`, with the options commented on the
issue. The owner decided, the tests were enabled (red), and each was fixed in a `Fixes #N` commit.

| # | Site | Defect | Decision and fix | Test |
|---|---|---|---|---|
| #228 | `Consolidation.java:118-123, 247-269` | A rebuilt tier forgot its pending sources and sections and the global id. With the #227 fix applied, the segment ended up with two current globals (`[sum-g1-2, sum-g2-4]`), and the pending source and section were never condensed. | Option 2. The tier rebuilds its state from the derivation trail at construction, through a new abstract `Consolidation.Backend.records()`. | `ConsolidationTest.aTierRebuiltOverAPersistedStoreSupersedesTheGlobalItFinds`, `...KeepsItsPendingSourcesAndSections` |
| #230 | `memory-core/.../dreaming/DreamCadence.java:171-172, 245` | The schedule's next due time reset on restart, so a store restarted more often than its period never dreamed on schedule. The every-N counters also reset. | The schedule's next due instant is kept in the store (`dreaming:schedule:next-due`). The counters stay per process, as documented in `docs/dreaming.md`; `/config` adds `dreaming.countersSince` and `dreaming.nextDue`. | `MemoryDreamingRestartTest`, `DreamingTriggersHttpTest` |

## Observed while fixing, not filed

- `GuardedSessions` and `StructuredSessions` open `structured.log` with `FileDocumentStore.strict`.
  A strict log refuses an unterminated record instead of cutting it, and the server then does not
  start on that directory. This is by design: `strict` is documented as "without silently dropping
  malformed trailing records", and `StrictFileDocumentStoreTest` pins it. It is unchanged here and
  recorded so the asymmetry with the default logs is visible.
- The CLI's embedded backend opens the journal with `AdmissionJournal.toFile` (`EmbeddedBackend.java:342`),
  so it gets the #234 repair. Nothing on the CLI's output reports the repair; the WARNING log line is
  the only record there.
