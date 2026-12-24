# Agents as principals: isolation conformance (#83)

An agent acting for a user is a principal of its own. The isolation policy (`IsolationPolicy`,
configured by `memory.server.isolation.*`) can require that every write name its agent and/or
session, and can make what an agent writes private to that agent: another agent reads it only
through an explicit `AgentGrant` (`reader>owner:cap`), and at most `cap` of the owner's memories per
read. Every grant use (`GRANT_USED`) and every withheld read (`ACCESS_DENIED`) is a journal line
carrying the reader's authority. Everything is off by default, which is the configuration every
measurement in `benchmark-results/EVIDENCE.md` used.

Enforcement is in `SecuredMemoryStore` for the paths that go through it, and in `Memory` (with the
store's checks, `requireOwnsOrShared`, `requireNotIsolatedAgent`, `requireComponents`) for the
paths that write through the engine: working memory, promotion, scoped forgets, review items and
dreaming. The [path table](#every-path) lists them all.

## Conformance table

Each row is one parameterized case of `AgentIsolationTest.conformanceCell` (memory-security). The
memory is written under agent `planner` unless the row says otherwise; the grant, when present, is
`coder>planner:5`.

| reader | memory's owner | agent-private | grant | visible |
|---|---|---|---|---|
| agent `planner` (the owner) | `planner` | on | — | yes |
| agent `coder` | `planner` | off | — | yes |
| agent `coder` | `planner` | on | none | no |
| agent `coder` | `planner` | on | `coder>planner` | yes |
| agent `reviewer` | `planner` | on | `coder>planner` (names another reader) | no |
| user `jordan` (whom the agents act for) | `planner` | on | — | yes |
| agent `coder` | no agent (the user's own memory) | on | — | yes |
| agent `coder` | no agent, but derived from `planner`'s records (a summary or trunk written while agent-private was off, #480) | on | any | no |

Beyond the table:

| behaviour | test |
|---|---|
| `requireAgent` refuses a write without an agent component, at the store (`MissingScopeComponentException`) | `AgentIsolationTest.aPolicyRequiringTheAgentComponentRefusesAWriteWithoutOneAtTheStore` |
| a denied read is an `ACCESS_DENIED` journal line naming reader and owner | `AgentIsolationTest.withoutAGrantAnotherAgentsMemoriesAreNotReturnedAndTheDenialIsJournalled` |
| a grant's cap bounds what is read, and the use is a `GRANT_USED` line | `AgentIsolationTest.aGrantLetsAnotherAgentReadUpToItsCapAndTheUseIsJournalled` |
| the same three over HTTP (`agentId` on store and search requests), and `/config` | `AgentIsolationHttpTest` (memory-server) |
| separate agent credentials in one member partition; ungranted exclusion, capped borrowing, and refused agent/author/authority widening | `266-credential-bound-agent-isolation.yaml` (memory-e2e, real bootJar and MiniLM) |
| an unowned summary, arc, global or trunk (an engine derivation, CONSOLIDATION authority) whose derivation trail reaches another agent's record is read as that agent's; a caller-stated `derivedFrom` is never walked, so it neither hides the citing note nor tells the caller an id exists, by recall, get and the change feed; one restating only the reader's or unowned records stays readable, and the user reads all of them (#480) | `LegacySummaryAgentPrivacyTest` (memory-facade) |
| `POST /api/v1/memories/consolidate/rebuild-legacy` retires those summaries (kept in history; pins, the write policy and the trust gate apply) and each agent's tier re-derives a summary of its own records; a second run changes nothing (#488) | `LegacySummaryRebuildTest` (memory-facade), `LegacySummaryRebuildHttpTest` (memory-server), e2e scenario 142 |

## Every path

`AgentIsolationConformanceTest` (memory-facade) lists every public method of `Memory` and
`SecuredMemoryStore` that takes a `Principal`, by reflection, and fails when one has no cell. Each
cell runs the operation twice under `agentPrivate`: as a principal that is allowed (the control, so
a cell cannot pass because the operation does nothing) and as agent `coder` against agent
`planner`'s memories, where it must reach nothing and leave an `ACCESS_DENIED` journal line naming
`coder`. Each cell also runs with isolation off, where `coder` reaches everything as before.
`AgentIsolationToolConformanceTest` (memory-mcp) does the same against `MemoryTools.specs()`.

| path | rule under `agentPrivate`, for an agent principal |
|---|---|
| `recall` (both, facade and store), `history`, `since`, `projection` | another agent's memories are filtered out; a grant lets up to `cap` through per read (`GRANT_USED`) |
| `journal` | a line about a stored memory follows that memory's readability; a line naming no stored memory is shown only when the agent produced it ([the journal](#the-journal)); an agent never reads an `ACCESS_DENIED` line, its own refusals included, since a refusal names what was refused (#469 review) |
| `get`, `verifications`, `journalHistory` | another agent's memory reads as absent (an empty answer, exactly as for a missing id) unless a grant covers it; the refusal is an `ACCESS_DENIED` journal line for operators (#469 review, superseding the `AccessDeniedException` #83 chose) |
| `remember`, `admit` | a memory naming another agent is refused: an agent writes as itself. A memory whose id is held by a record the writer may not reach (another agent's private memory; with isolation off too, a record private to another user or above the writer's clearance) is refused, `the id '<id>' is already in use`, the answer for an id the writer reads through a grant, and the record is untouched; the refusal's journal line is shown to the record's readers and to the agent that wrote it. This holds for every path that admits a caller-chosen id: `supersede`'s replacement, promotion, the OKF import, projection write-back (#613, `HiddenIdCollisionTest`) |
| `supersede`, `verify`, both `invalidate`s, `retireInFavourOf` | on another agent's memory the agent may not read, answered as for a missing id (`supersede` throws `NoSuchElementException`, the others return `false` or empty) and journalled for operators (#469 review); on one it reads through a grant, refused (`AccessDeniedException`): grants are read grants and never open a write |
| `applyEvent` | refused whole when any claim it would close is another agent's |
| `erase`, `dream`, `proposal` | refused: segment-wide, so the user's (or a non-agent principal's) to run |
| `append`, `session`, `clearSession` (with a principal) | refused on a session another agent opened. The owner is the agent the session was opened under, since the session key does not include the agent. No grant opens another agent's working memory |
| `promote` | refused when a staged memory is another agent's; each staged memory must carry the components the policy requires |
| `openTask`, `task`, `taskStatus` (#292) | a task is a session, and the session rules apply: opening one in another agent's scope, resuming another agent's task, reading its status (open or settled), and every note, child and settlement through a resumed handle are refused. Settlement promotes through `promote`'s checks |
| `forgetPreview`, `forgetApply` | the dry run does not list another agent's memories; applying one is refused |
| `reviewItems`, `resolve` | an item weighing another agent's memory is not listed, and resolving it is refused |
| `consolidation` | reads through `get`, and rebuilds its pending sources from `since` as the principal, so a source memory of another agent's is never read or summarized (#469 review) |
| MCP tools (`memory_store`, `memory_search`, `memory_get`, `memory_delete`, `working_memory_*`, `task_*`) | each takes an optional `agentId`; with one, the call is that agent acting for `userId` and the rows above apply, so `memory_get` and `memory_delete` of another agent's memory answer `No such memory.`, as for a missing id. `memory_types_list` reads no memory |
| MCP resources | `MemoryResources.list(userId, agentId)` and `read(uri, userId, agentId)` render the projection as the agent; `read` refuses a uri naming any user but the bound `userId` (#610) |
| REST | `agentId` on store and search bodies (already), on the `PUT` body, and as a query parameter on `GET` and `DELETE /api/v1/memories/{type}/{id}`, beside the required `userId` and optional `namespace` (#175); those three read only the named user's segment, so another user's or tenant's id is a 404. Another agent's memory the caller may not read is also a 404, the same answer as a missing id, on `GET`, `PUT` and `DELETE` (owner decision on the #469 review, superseding the 403 #83 chose: a refusal there told the caller the id exists); the refusal is journalled for operators, and no agent reads refusal lines. A memory the caller may read but not write (a read grant) is still refused with 403 on `PUT` and `DELETE` (`AgentIsolationHttpTest`, `GetByIdAccessHttpTest`, `PrivateRecordOracleHttpTest`) |
| REST tasks | `/api/v1/tasks/...` take an optional `agentId` (in the body, or as a query parameter on `GET /api/v1/tasks/{taskId}`) and act as that agent through `openTask`, `task` and `taskStatus`; another agent's task is a 403 (`TaskHttpTest`) |
| REST sessions and maintenance | `/api/v1/sessions/...` take an optional `agentId` (append body, query parameter elsewhere) and act as that agent, or as the user, through the principal-taking `append`, `session`, `extract`, `promote`, `compactSession` and `clearSession`; `POST /api/v1/memories/maintenance` acts as the user through `maintain`, `deduplicate` and `consolidate` with a principal, which refuse an agent while agent memories are private and a read-only attachment always (#216; `OperatorPathPrincipalHttpTest`, `SessionIsolationHttpTest`) |

`requireAgent` / `requireSession` hold on every write: admission, supersession, working-memory
appends and each memory a promotion admits.

Paths with no principal are not callers' paths, and the test lists them so a new one is a decision:
`Memory.append(MemoryScope, …)`, `session(MemoryScope)`, `clearSession(MemoryScope)`,
`compactSession`, `extract`, `deduplicate`, `consolidate`, `maintain`, and `engine()` /
`sessions()`. The MCP tools no longer use the unsecured `session(MemoryScope)`, and since #216
neither do the server's routes: each operator path that a request reaches has a principal-taking
overload that the route calls.

Not covered: `GuardedMemorySession` / `StructuredMemorySession` and their MCP tools keep their own
journal bound to one segment and take no agent component, so agent isolation does not apply to
them.

Per profile: a deployment profile's `isolation.*` fields (`MemoryProfile`, applied by
`ProfileApplier`) set the policy. The four shipped profiles (#41, [profiles](profiles.md)) each
declare all four fields: `harness` requires the agent component, `enterprise` makes agents
private, and `swe` and `assistant` leave isolation off. Each choice is a judgement, since nothing
below has been measured.

## The journal

`Memory.journal`, `GET /api/v1/journal` and `memory log` read the segment's journal through one rule
(#307):

> A line about a memory stored in the segment, current or closed, is visible exactly when the caller
> may read that memory. A line naming no stored memory (a staged memory discarded unpromoted, a
> settled task, a forget, an accepted proposal, an erasure, a refused candidate, the construction
> record, a read-side line) is visible to every principal that may act for the segment: the
> segment's user, and a service or agent acting for that user. While agent memories are private, an
> agent sees only the lines it produced, those whose `agent` field is its own id; it sees no other
> agent's such lines, and no line that names no agent.

A refused candidate whose id the segment already held (`the id '<id>' is already in use`, #613)
names that id, so the line follows the record holding it: it is shown to those who may read that
record, and to the agent that wrote the candidate, which sees its own refusal whether it may read the
record or not. A user's or service's refusal line names no writer, so only the record's readers see
it; the writer's own answer already said the id was taken.

Sequences are numbered per segment over every line, visible or not, so a reader can count the
lines it was not shown from the gaps in the `seq` values it sees, bounded in time by the `at` of the
lines on either side: activity counts, never ids or content. A reader that can write can use its own
writes to probe for such activity ([journal-format.md](journal-format.md), #653). A line whose own
record was not stored (a duplicate, a refused supersession) and whose `otherId` names a record the
reader may not read is not shown, since its claim and detail describe that record (review of #669).

A line's `agent` is the agent component of the scope its memory, staged memory or task was written
under ([journal-format.md](journal-format.md)). An excluded agent is shown nothing of such a line,
neither its claim (`subject`, `predicate`) nor its existence. Lines written before the field
existed name no agent, so under agent privacy only the user and non-agent principals read them.

Each row is one parameterized case of `JournalVisibilityTest` (memory-facade). The planner's lines
come from a task that failed (its note is discarded and the task settles) and a session cleared
with a staged memory in it; the forget is the user's, over one of the planner's memories.

| reader | agent-private | discarded note / cleared staged memory / `TASK_SETTLED` (the planner's) | `FORGET_APPLIED` (the user's) |
|---|---|---|---|
| user `jordan` | off | yes | yes |
| user `jordan` | on | yes | yes |
| agent `planner` | off | yes | yes |
| agent `planner` | on | yes | no |
| agent `coder` | off | yes | yes |
| agent `coder` | on | no | no |

Beyond the table: an excluded agent's read carries no line naming the discarded note and none
carrying its predicate (`anExcludedAgentLearnsNothingOfAnotherAgentsDiscardedMemory`); the
per-memory `RETIRED` line of a forget follows that memory's readability as before
(`aLineAboutAStoredMemoryStillFollowsThatMemorysReadability`); the same over REST
(`JournalVisibilityHttpTest`) and the command line (`TaskCommandTest.logListsAFailedTasksLinesToTheUserAndItsAgentOnly`).

What the rule does not consider: a line naming no stored memory carries no sensitivity label, so a
principal acting for the segment reads such a line whatever its clearance. The projection's
`log.md` (`projection`) keeps the same lines a journal read returns.

## Not yet measured

The issue's two measurements are not run here: the poisoning fixture (#56) with a hostile agent
principal (contamination must be 0 without a grant), and the evaluator's overhead against the
E112 arm's `search_ms`. Both need a measurement run; spend on the campaign is stopped.
