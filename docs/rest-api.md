# The memory-server REST API

`memory-server` serves the library over HTTP under `/api/v1`. This page maps the routes to what
they do and to the page that documents each one in depth. The controllers' Javadoc in
`memory-server/src/main/java/com/integrallis/memory/server/api/` is the reference for every
parameter and status code.

## Conventions

- **Authentication.** Every route except `/actuator/health` and its `readiness` and `liveness`
  groups needs `Authorization: Bearer <token>`. The server generates the token on its first start
  and writes it, owner-readable only, to `<data-dir>/token` (or `~/.memory/token` without a data
  directory). A missing or wrong token is 401 with an empty body. `memory.server.token`
  (`MEMORY_TOKEN`) supplies a token instead; `memory.server.auth=none` (`MEMORY_AUTH`) turns
  authentication off and logs a warning at every start.
- **Bind address.** The server listens on `127.0.0.1` unless `memory.server.bind` (`MEMORY_BIND`)
  names another address. The container image binds every interface, because a loopback bind inside
  a container cannot be published; see [container-image.md](container-image.md).
- **The caller.** Every request names the principal it acts as: `userId`, an optional `namespace`
  (the tenant, `default` when absent) and an optional `agentId` (an agent acting for that user). Access
  control, scope attachments, agent isolation and the write policy apply to every route.
- **Envelope.** Responses are `{success, data, message, error, timestamp}`, with null fields
  omitted.
- **Writes name their authority.** A write carries `authority` (`HUMAN`, `HOOK`, `VERIFIER`,
  `AGENT`, `AGENT_TOOL`, `FILE_EDIT`, `PIPELINE`, `IMPORT` or `CONSOLIDATION`); a write without one
  is a 400. The segment's write policy decides which authorities may admit and which may supersede.
- **Two timelines.** Reads take `validAt` (what was true at that instant) and `knownAt` (what the
  store had recorded by that instant), as ISO-8601 instants.

## Routes

### Memories

| Route | What it does |
|---|---|
| `POST /api/v1/memories` | Remember. `text`, `memoryType`, `userId`, `authority`; optional `namespace`, `sessionId`, `agentId`, `topics`, `entities`, `pinned`, `occurredAt` or `validFrom`, and a stated claim (`subject`, `predicate`, `object`). The `Memory-Decision` header names the admission decision: `ADMITTED`, `EXACT_DUPLICATE`, `NEAR_DUPLICATE`, `CONTRADICTS`, `CONTRADICTS_UNTRUSTED` or `SUPERSESSION_DENIED`. |
| `POST /api/v1/memories/search` | Hybrid recall (meaning and keywords). `query`, `userId`, `limit`, `offset`; optional `memoryType`, `topics`, `entities`, `validAt`, `knownAt`, and `touch` (false makes the read record nothing). |
| `GET`, `PUT`, `DELETE /api/v1/memories/{type}/{id}` | Read one memory; supersede it (the old version is closed and the update admitted as a new record); retract it (closed, history kept). Never erasure. With consolidation on, both reach the consolidation tier, which re-derives the summaries that condensed the old version (#276, #267). A trunk is not re-derived: under `off` it keeps a retracted claim until the next `POST /trunks`, which narrates it again as history (measured in E127; out of scope for #267's tier fix). |
| `GET /api/v1/memories/types` | The registered memory types. |
| `POST /api/v1/memories/walk` | Walk the claim graph of the caller's segment and answer with paths and the memories behind them. |
| `POST /api/v1/memories/maintenance` | Run the segment's lifecycle (expiry, forgetting), remove its expired working-memory sessions (#294), and curation (deduplication, consolidation when a summarizer is configured). |
| `POST /api/v1/memories/consolidate` | Flush the segment's consolidation tier (on when `memory.server.consolidation.enabled`): the pending tail becomes a section, and the arc and global summaries refresh. The summaries are served by `search` with `memoryType` `summary.section`, `summary.arc` or `summary.global`. A correction, a near duplicate or an update reaches the tier when it is admitted, and a summary that condensed a superseded reading is re-derived without it (#276). A `DELETE` or a scoped forget reaches it too (#267): a summary that condensed a removed memory is re-derived without it, and a removed memory still pending is never condensed. Both happen under every `memory.server.derived.on-source-retired` value; the replaced versions close and stay readable. |
| `GET /api/v1/memories/tools`, `POST /api/v1/memories/tools/{name}` | The agent tool catalog of `memory-mcp`, over HTTP. |

### Records, history and the journal

| Route | What it does |
|---|---|
| `GET /api/v1/records/{id}` | One memory by id, any version, with its content hash as the ETag. |
| `GET /api/v1/records/{id}/versions` | Every version of the memory an id belongs to, oldest first. |
| `GET /api/v1/records` | The segment's memories, every version; `since`, or `validAt` and `knownAt` for the segment as of an instant. |
| `GET /api/v1/journal` | The segment's admission journal as the caller may read it ([journal-format.md](journal-format.md)): lines about memories the caller can read, and lines naming no stored memory (discards, settled tasks, forgets, proposals, erasures) under the rule in [agent-isolation.md](agent-isolation.md#the-journal) (#307); 409 when the server keeps no journal. |
| `GET /api/v1/audit/history`, `/audit/journal`, `/audit/verifications`, `/audit/since`; `POST /api/v1/audit/verify` | One claim's versions, one record's decisions, its verifications, everything changed since an instant; record a verification ([attested-computation.md](attested-computation.md)). |

### Review, events, forgetting and erasure

| Route | What it does |
|---|---|
| `GET /api/v1/review`, `POST /api/v1/review/{id}/resolve` | The review queue: contradictions a write could not settle, and dreamed proposals. Resolve with `KEEP_INCUMBENT`, `ACCEPT_CANDIDATE`, `KEEP_BOTH` or `DISMISS`, journalled with the resolver. |
| `POST /api/v1/events` | An invalidation event (a deploy, a merge, "fixed") closes the matching open claims by subject and predicate pattern. Off unless `memory.server.events.enabled`. |
| `POST /api/v1/memories/forget/preview`, `POST /api/v1/memories/forget/apply` | Scoped forgetting in two steps: a preview by type, predicate and time window, bound to the segment's state hash, then an apply that retires exactly the previewed memories and answers with a certificate. Retires; never deletes. Under a derived-source policy other than `off` (#267), the preview's `derived` lists the summaries and trunks the apply would flag or retire, and the certificate's `derived` names the ones it did. With consolidation on, the apply also reaches the consolidation tier under every policy (#267): the summaries that condensed a forgotten memory are re-derived without it after the apply. That re-derivation is not listed in the preview's or the certificate's `derived`. |
| `POST /api/v1/admin/erasure` | Irreversible erasure of one segment, with a certificate. Disabled by default and denied unless an erasure authority allows it. What it reaches is listed below. |

**What a segment erasure reaches** (`Memory.erase`, which the route calls; #300). Each covered row
has a test in `MemoryErasureCoverageTest` (memory-facade) unless another is named.

| per-segment store | covered | how |
|---|---|---|
| long-term records, both indexes, the claim, content-hash and derivation lookups | yes | physically deleted (`MemoryStore.erase`; `ExcisionResidueTest`). With a data directory the deletions are then compacted out of the disk, see below (#317) |
| admission journal | yes | the segment's lines redacted, then one `EXCISED` line with no subject or predicate (`ExcisionResidueTest`) |
| review queue | yes | the segment's items deleted with it (also `ReviewQueueTest`) |
| working-memory sessions: turns, staged memories, task state, settled-task status records | yes | every session of the segment deleted, live or expired, and the status records settled tasks left; each staged memory counted (`sessionStagedErased` on `/api/v1/config`) and announced to the session listener as `ERASED`, with no journal line, since only the content-free `EXCISED` line may survive. An open task's handle then settles `NOT_LIVE`, promoting and journalling nothing |
| dreaming proposals kept in memory | yes | the segment's proposals discarded |
| forget previews | yes | an apply after the erasure is refused: the preview is bound to a state hash the erasure changed |
| construction records (`construction:` keys) | no | build provenance (extractor, prompt, recipe fingerprints), no memory content; the segment key itself is kept by the `EXCISED` line too |
| dreaming cadence counters | no | turn and admission counts keyed by segment and session, no content |
| attachments (`attachment:` keys) | no | access grants of principals to the segment; configuration, not the subject's memory |
| consolidation summaries (sections, arcs, globals), every version | yes | long-term records of the segment, so physically deleted with it, current and closed alike (`RemovalReachesTierTest`, `RemovalReachesTierHttpTest`) |
| consolidation tiers' own state (in process: pending sources and sections, arc ids, the global id, counters) | yes | every tier built over the segment (`Memory.consolidation`, which memory-server's tiers are) runs the erasure with itself locked, so no summary is derived meanwhile, then empties itself; a summary written afterwards names only records written after the erasure (#309; `RemovalReachesTierTest.anErasedSegmentLeavesNoSummaryOfAnyVersionAndTheTierNamesNoErasedId`, `RemovalReachesTierHttpTest`) |
| guarded and structured sessions (`structured.log`) | yes, through the erasure route | the route erases them first, in the same exclusive section: the open session is fenced and dropped, the subject's scope header (or policy snapshot) and operations are deleted, and the journal file is rewritten without them, forced to the device first, so their bytes leave the disk. Other subjects' operations are kept and the server reopens over the rewritten journal. Counted as `structuredEntriesErased` in the response (#309; `StructuredSessionsErasureTest`). A library caller of `Memory.erase` holding its own `GuardedJournal` or `StructuredMemorySession` erases it with `GuardedJournal.erase` or `StructuredMemorySession.erase` |

The erasure runs with the segment's sessions excluded (#305), so a promotion from one of them
finishes before it or starts after it and finds no session (`EraseVersusPromoteTest`).

**What an erasure removes from the disk** (with a data directory; #317). A deletion only makes a
key unreadable: a file log keeps the value behind a deletion record, and the vector collection keeps
a deleted record's text in a tombstoned slot and in every earlier generation directory. So the
erasure compacts each file-backed store after its deletions, before the certificate is issued.
`ErasureLeavesNoBytesOnDiskTest` (memory-server) writes distinctive content for one subject and
another, erases one, and scans every file under the data directory as raw bytes (UTF-8, UTF-16 in
both byte orders, Base64, and inside any gzip or zip file): the erased content is in none of them,
the other subject's is still there, and the server reopens with it. `PersistentErasureTest` does the
same for a library `Memory` built `persistentIn` a directory.

| file under the data directory | erased content removed | how |
|---|---|---|
| `memories.log` (long-term records, review items) | yes | `FileDocumentStore.compact` inside `MemoryStore.erase`, under the store's write lock |
| `sessions.log` (turns, staged memories, task status) | yes | `FileDocumentStore.compact` inside `WorkingMemorySessions.erase`, under the segment's exclusion |
| `vectors/` (memory-mapped collection: vectors, ids, attributes and each record's text) | yes | `VectorCollectionIndex.compact`: the collection is compacted into a new generation of the live documents, then every other generation directory is deleted. The collection can no longer walk back to an earlier generation if the current one is corrupt; `memory.server.vectors.rebuild=true` re-embeds from `memories.log` |
| `structured.log` (guarded and structured sessions) | yes | rewritten by the route's erasure of those sessions (#309, above) |
| audit journal (`memory.server.audit.journal`, wherever it is) | yes | the segment's lines redacted by a rewrite (`ExcisionResidueTest`), then one content-free `EXCISED` line. The scan places the journal in the data directory; its lines carry no record text, so it held none of the scanned strings before the erasure either |
| `attachments.log` | not applicable | access grants of principals to segments; holds no memory content, and the grants are not erased (above) |
| `token` | not applicable | the API token; no memory content |
| `<log>.compact`, `<journal>.redacting` | yes | the temporary files of a rewrite: deleted when the rewrite fails, and on the next open after a crash left one |

Every rewrite is crash-safe the same way: the new content goes to a temporary file, which is forced
to the device, renamed over the old file atomically, and the directory is forced; the vector
collection's generations are written the same way by vectors. A crash before the rename leaves the
old file whole, and the erasure did not return a certificate; the deletion records were already
appended, so running the erasure again finds nothing to delete and compacts (read at source, not
tested).

Cost: each erasure rewrites the whole of `memories.log` and `sessions.log`, and the whole vector
collection when a deletion left tombstones, under the store's write lock, so writes wait for it.
It grows with the size of the store, not of the segment, and is not measured. Not reached: copies
outside the data directory (backups, an object-store backend given to `VectorCollectionIndex.over`,
the CANTOR receipts directory `memory.server.cantor.receipts`, which records model requests and
responses), and blocks a file system or SSD keeps after a file is replaced. Per-segment files or
per-segment encryption keys destroyed on erasure would bound both the cost and the remanence; neither
is built.

### Dreaming

| Route | What it does |
|---|---|
| `POST /api/v1/dreaming/run` | Run the dreaming job over the segment now and answer with its proposal ([dreaming.md](dreaming.md)). |
| `GET /api/v1/dreaming/proposals`, `/proposals/{id}`, `/proposals/{id}/diff` | Kept proposals, one proposal, and a proposal as a diff against the segment now. |
| `POST /api/v1/dreaming/proposals/{id}/accept`, `/reject` | Accept a proposal as the segment's next generation if the segment has not moved (409 otherwise), or discard it. |

### Sessions (working memory)

| Route | What it does |
|---|---|
| `POST /api/v1/sessions/{id}/messages` | Append a turn. |
| `GET /api/v1/sessions/{id}`, `DELETE /api/v1/sessions/{id}` | Read the session (summary, turns, budget); clear it. |
| `POST /api/v1/sessions/{id}/promote` | Extract the unconsumed turns and promote them into long-term memory through admission. |
| `POST /api/v1/sessions/{id}/compact` | Fold consumed turns into the summary; 409 without a summarizer. |

### Task scopes

A coding agent's task (#292): notes staged during it are promoted through admission only if it
succeeds, and discarded, journalled, if it fails ([task-scopes.md](task-scopes.md)). Bodies are
strict. `memory.server.tasks.outcome-gate` (`MEMORY_TASKS_OUTCOME_GATE`, off by default) promotes
only a success reported by `VERIFIER` or `HOOK`; `/api/v1/config` reports it as `taskOutcomeGate`,
and the notes each kind of end discarded as `sessionStagedFailed`, `sessionStagedAbandoned` and
`sessionStagedUnverified`.

| Route | What it does |
|---|---|
| `POST /api/v1/tasks` | Open a task, or a child of `parentTaskId`; answers the task id and the `context` recalled for `contextQuery`. |
| `POST /api/v1/tasks/{taskId}/notes` | Stage a note in an open task; 404 when it is not open. |
| `POST /api/v1/tasks/{taskId}/end` | Report `outcome` (`succeeded` with an `authority`, `failed`, or none) and settle; answers the task's result. 404 when it is not open, including after an earlier end. |
| `GET /api/v1/tasks/{taskId}?userId=...` | The task's status, read without changing it: `state` (`OPEN` or `SETTLED`), `staged`, `children` (each `taskId`, `state`, `outcome`), and once settled `outcome`, `settlement` and `reason`. A settled task is reported for 24 hours after it settles. Optional `namespace` and `agentId`; 404 when there is no status, 403 for another agent's task. |

### Projection, attachments and configuration

| Route | What it does |
|---|---|
| `GET /api/v1/projection`, `GET /api/v1/projection/{path}` | The caller's scope as Markdown files (`MEMORY.md`, one file per record, the journal log, closed readings): the list, and one file ([projection-format.md](projection-format.md)). |
| `POST /api/v1/attachments` | Attach a principal to another scope, `READ_ONLY` or `READ_WRITE`. A read-only attachment cannot be widened. With a data directory, attachments are kept in `attachments.log` there and survive a restart; without one they last as long as the process. `/api/v1/config` reports which (`attachmentsPersisted`). |
| `GET /api/v1/config` | Every setting that changes what a result means: index, embedder, stage models and their routes, profile, bind address, authentication mode, counters. |

### Optional structured interfaces

Off by default; each authenticates with its own deployment credentials when switched on.

- `/api/v1/structured/{tenant}/{subject}`: application-validated evidence and resolution envelopes
  ([structured-server.md](structured-server.md)).
- `/api/v1/guarded-structured/{tenant}/{subject}`: the same with explicit date provenance and
  resource binding ([structured-temporal-guards.md](structured-temporal-guards.md)).
- `/api/v1/cantor/{tenant}/{subject}`: document ingestion, answering and impact preview over the
  structured core.
