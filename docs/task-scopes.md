# Task scopes for coding agents (#292)

A task scope is how a coding agent uses memory for one task: what it learns during the task is
staged, and it becomes long-term memory only if the task succeeds. A failed or abandoned task's
notes are discarded, and every discard is journalled. The scope is built on the existing
working-memory staging path; it is not a new transaction layer.

Nothing here has been measured. The scope ships as hygiene, with the outcome gate off by default.
Whether discarding failed-task notes helps later tasks is the question #295 asks; until it is
answered, no default depends on it.

## The library

```java
try (var task = memory.openTask(agent, scope, TaskOptions.defaults().withContext(issueText, 10))) {
  prompt(task.context());                       // recalled once, at open
  task.note("PaymentsIT is flaky until the clock is fixed.");
  if (runTests() == 0) {
    task.succeed(TaskEvidence.by(WriteAuthority.VERIFIER).withCommand("./gradlew test", 0));
  } else {
    task.fail("tests red");
  }
} // close() settles the task, whatever the body did
```

All in `com.integrallis.memory.facade`.

| API | What it does |
|---|---|
| `Memory.openTask(Principal, MemoryScope, TaskOptions)` | Opens a task: a working-memory session whose id is the task id (`task-<uuid>`). The scope is the caller's segment, narrowed to its agent when the caller is one, with no session id. Refused (`AccessDeniedException`) where the caller may not write the scope. |
| `Memory.task(Principal, MemoryScope, String)` | A handle on an open task, rebuilt from its session, for a surface that serves one call at a time. Empty when no open task has that id; a plain session is not a task. Refused for another agent's task under agent privacy. |
| `Memory.taskStatus(Principal, MemoryScope, String)` | The task's `TaskStatus`, read without changing it: open or settled, its notes, its children and, once settled, its outcome. A settled task is reported for `TaskScope.SETTLED_RETENTION` (24 hours) after it settles. Empty when no task has that id, it expired unsettled, or it settled longer ago than that. Refused for another agent's task under agent privacy, open or settled. |
| `Memory.taskOutcomeGate()` | Whether the outcome gate is on. |
| `Memory.Builder.taskOutcomeGate(boolean)` | Turns the outcome gate on or off; off unless given. |
| `TaskScope.id()`, `parentId()`, `scope()` | The task id, its parent's id when it is a child, and its session scope. |
| `TaskScope.context()` | What `TaskOptions.contextQuery` recalled at open, best first, as a pure read (no access times written). Stable for the task. A handle from `Memory.task` reads the same memories back by id. |
| `TaskScope.note(String)`, `note(String, String typeId)`, `note(MemoryRecord)` | Stages a note in the task's session. Never written to long-term memory before the task settles. `note(MemoryRecord)` keeps the record's id, type, content and metadata (a claim's `subject` and `predicate`). |
| `TaskScope.succeed()`, `succeed(TaskEvidence)` | Reports success; `succeed()` reports it as `AGENT`. Reported once. |
| `TaskScope.fail(String reason)` | Reports failure. Reported once. |
| `TaskScope.child()`, `child(TaskOptions)` | Opens a child task. Its success moves its notes into this task's; they settle with this task. |
| `TaskScope.close()` | Settles the task, once. Later calls do nothing. |
| `TaskScope.result()` | The `TaskResult`, empty until `close()` has run. |
| `TaskScope.status()` | `Memory.taskStatus` for this task, with the outcome this handle has reported if it has not settled yet. |
| `TaskOptions.defaults()`, `withContext(String, int)`, `withOnUnsettled(OnUnsettled)` | No context, a limit of 10, and `DISCARD` when unsettled. |
| `TaskEvidence.by(WriteAuthority)`, `withCommand(String, int)`, `withReportHash(String)` | Who reported the success, and what they declared about it. |
| `TaskOutcome` | `SUCCEEDED`, `FAILED`, `ABANDONED` (settled with no outcome reported). |
| `TaskResult` | `taskId`, `parentTaskId`, `outcome`, `settlement` (`PROMOTED`, `MERGED_INTO_PARENT`, `DISCARDED`, `NOT_LIVE`), the counts `staged`, `promoted`, `duplicates`, `refused`, `leftStanding`, `queuedForReview`, `merged`, `discarded`, and `authority`, `outcomeGate`, `gateRefused`, `reason`, `promotion` (the full `PromotionResult` when it promoted). |
| `TaskStatus` | `taskId`, `parentTaskId`, `state` (`OPEN` or `SETTLED`), `staged` (the notes it holds; once settled, the notes it held when it settled), `children` (each a `taskId`, a `state`, and an `outcome` once settled; `UNKNOWN` for a child that expired or settled longer ago than settlements are reported), and, once settled, `outcome`, `settlement` and `reason`. |

### Settlement

`close()` first settles every child still open, newest first, each by its own reported outcome or
its own unsettled rule. Then it settles the task:

| Outcome | Root task | Child task |
|---|---|---|
| `SUCCEEDED` | Promoted through the session promotion path (`Memory.promote`): each note meets admission (deduplication, contradiction detection, trust), the scope's write policy and the review queue, exactly as a promoted session does. A note that declares no authority carries the success's. | Moved into the parent's notes (`MERGED_INTO_PARENT`). |
| `FAILED` | Discarded. | Discarded. |
| `ABANDONED` | `TaskOptions.onUnsettled`: `DISCARD` (the default) discards; `PROMOTE` promotes as `AGENT`. | The same rule, with `PROMOTE` meaning a merge into the parent. |

A discard goes through the session tier's discard chokepoint (#294): each note is one `RETIRED`
journal line naming the session and why, the session listener hears `stagedDiscarded` with
`FAILED`, `ABANDONED` or `UNVERIFIED`, and `Memory.sessionDiscards()` counts it
(`stagedFailed`, `stagedAbandoned`, `stagedUnverified`). Every settlement also writes one
`TASK_SETTLED` line ([journal-format.md](journal-format.md)) whose `otherId` is the task id and
whose detail names the outcome, the settlement and the counts.

`close()` cannot see an exception the body threw, so a body that throws, returns early or forgets
to report settles as `ABANDONED`. A task nobody closes at all, such as one whose process was
killed, stays a working-memory session and expires after an hour of inactivity; #294 journals its
notes `RETIRED` as expired.

Erasing the segment (#300) removes an open task with its session: its notes are counted and
announced as `ERASED`, never journalled, and a handle still open settles as `NOT_LIVE`.

A task that another handle or its parent has already settled settles as `NOT_LIVE` on this handle:
nothing is written and no journal line is added.

The settle is one step on the task's session, and on its parent's when it merges (#305): the notes
it settles are exactly the ones it read, so a note staged concurrently through any path (another
handle, or the session tier directly) is either settled with the task or refused because the task
is gone, never dropped between the promotion and the removal. In the same step it keeps the record
that `Memory.taskStatus` reads once the session is gone. That record is kept for
`TaskScope.SETTLED_RETENTION` with a document-store TTL. It holds no notes, and what it says is also
in the `TASK_SETTLED` line, which is the lasting record.

### Status

`Memory.taskStatus` reads a task without changing it: no access time, no note, no settlement. It
reads under the task's session lock, so a task settling at that moment is reported open or settled,
never absent; its children are read without their locks, so a child settling at that moment may be
reported either way. An open task's `outcome` is empty, because a reported outcome lives on the
handle until it settles (REST, MCP and the CLI report and settle in one call); `TaskScope.status()`
on the handle that reported it shows it.

### The outcome gate

With the gate on, a root task promotes only a success whose `TaskEvidence.authority` is `VERIFIER`
or `HOOK`. Any other would-be promotion (an agent's own success, or an abandoned task under
`PROMOTE`) is discarded as `UNVERIFIED`, and `TaskResult.gateRefused` is true. The gate does not
apply to a child's merge into its parent, which writes nothing to long-term memory.

The authority is declared by the surface the success arrives through, as every write's authority
is: REST and the CLI take it from the request, and MCP always reports `AGENT_TOOL`, so an MCP
success alone never passes the gate. `TaskEvidence`'s command, exit code and report hash are
recorded in the `TASK_SETTLED` line as declared; nothing re-runs the command or checks the report.

The gate is observable in each place it can be set: `Memory.taskOutcomeGate()`, `TaskResult.outcomeGate`,
`taskOutcomeGate` on `/api/v1/config` and in `memory config`, and `; outcome gate on` in the
`TASK_SETTLED` detail of a promotion made with it on.

### What isolation this gives

Notes are staged in the task's own session. No recall by anyone returns them before promotion,
and a sibling task's `context()` cannot contain them. After promotion they are ordinary long-term
memories of the segment. Sessions and agents are filters within a segment, not partitions
(`MemoryScope`), so every reader of the segment sees a promoted note, sibling tasks included.

Agent isolation (#83) applies to the task's session as to any session: under agent privacy another
agent can neither resume a task nor note into it, and the refusal is an `ACCESS_DENIED` journal
line. The same holds for reading a task's status, open or settled.
`AgentIsolationConformanceTest` has a cell for `openTask`, `task` and `taskStatus`, and
`AgentIsolationToolConformanceTest` one for each MCP task tool.

## The surfaces

Each surface maps one to one onto the library.

| Library | REST | MCP tool | CLI |
|---|---|---|---|
| `Memory.openTask` | `POST /api/v1/tasks` | `task_begin` | `memory task begin` |
| `TaskScope.child` | `POST /api/v1/tasks` with `parentTaskId` | `task_begin` with `parentTaskId` | `memory task begin --parent TASK` |
| `TaskScope.note` | `POST /api/v1/tasks/{taskId}/notes` | `task_note` | `memory task note TASK TEXT` |
| `succeed` / `fail`, then `close` | `POST /api/v1/tasks/{taskId}/end` | `task_end` | `memory task end TASK` |
| `Memory.taskStatus` | `GET /api/v1/tasks/{taskId}` | `task_status` | `memory task status TASK` |

**REST.** Every body names the caller (`userId`, optional `namespace` and `agentId`) and is strict:
a field the route does not take is a 400 naming it. `begin` takes `contextQuery`, `contextLimit`,
`onUnsettled` (`discard` or `promote`) and `parentTaskId`, and answers 201 with `taskId`,
`parentTaskId` and `context`. `notes` takes `text` and `memoryType` and answers 201 with `noteId`
and `staged`. `end` takes `outcome` (`succeeded`, `failed`, or absent for none), `reason`,
`authority` (required with `succeeded`), `command`, `exitCode` and `reportHash`, and answers with
the `TaskResult` fields. A task id that names no open task, including one already ended, is a 404;
another agent's task is a 403; an operation the task refuses for its state (an
`IllegalStateException`, such as opening a child of a parent whose session is no longer live) is a
409. The status route takes the caller as query parameters (`userId`, optional `namespace` and
`agentId`) and answers the `TaskStatus` fields, with absent values left out; 404 when there is no
status, 403 for another agent's task.
`memory.server.tasks.outcome-gate` (`MEMORY_TASKS_OUTCOME_GATE`) sets the gate.

**MCP.** `task_begin`, `task_note`, `task_end` and `task_status` take the same arguments as REST,
without `authority`: a success through MCP is `AGENT_TOOL`. `memory_store` is unchanged and still writes
directly to long-term memory.

**CLI.** See [cli/README.md](cli/README.md#memory-task). The embedded store reads
`MEMORY_TASKS_OUTCOME_GATE`.

**Reading the lines.** A task's `RETIRED` and `TASK_SETTLED` lines are in the principal-filtered
journal (`Memory.journal`, `GET /api/v1/journal`, `memory log`) since #307: the user reads them, and
under agent privacy so does the agent that ran the task, and no other agent
([agent-isolation.md](agent-isolation.md#the-journal)).

## Not implemented

- Re-running the declared check. The issue's optional attestation of the test command, exit code
  and report hash through the attested-computation validator is not built; the fields are recorded
  as declared.
- Compare-and-set over the recalled context (the issue's optional item 5): recording the state
  hashes of what `context()` recalled and sending a commit that finds them changed to the review
  queue. The session half of it is built (#305): a settle commits exactly the notes it read. Whether
  long-term memory moved under the task since it opened is not checked.
- Restoring a belief a task's direct write superseded (#293). Notes are never direct writes, so a
  task's own notes never need it; `memory_store` and the other direct writes still do.

