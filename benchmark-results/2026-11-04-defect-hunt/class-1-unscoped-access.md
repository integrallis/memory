# Defect hunt 2026-11-04, class 1: unscoped or unprincipaled access

**What the class is.** A read or write path that finds or changes a record without the caller's principal, tenant, user or agent scope. It has happened twice before:

- #175: REST get, update and delete by id searched every tenant. Fixed in #178.
- #157: working-memory writes bypassed the principal.

**Branch.** `hunt/class1-unscoped-access`, cut from `main` at 9818f34.

**How each site was judged.** "Clean" means I read the code path and it builds its principal and scope from the request, then reaches the store through a principal-taking `Memory` or `SecuredMemoryStore` method, or through an authenticated deployment principal. "Suspect" means I wrote a test; the outcome of that test is recorded beside it.

The REST trust model applies throughout. The server's API token (#187) authenticates the client, and the request's `userId`, `namespace` and `agentId` name the principal. So a REST route is in scope only if it acts outside the named principal's segment, or skips the checks that principal is subject to: attachments (#23), agent privacy, and required components (#83).

## Findings

| # | Site | Verdict | Evidence |
|---|---|---|---|
| 1 | `SessionController` append, get, promote, compact and delete (memory-server/.../api/SessionController.java:98, :101, :121, :137, :153, :176, :189 on main) | **Fixed, #216** | Each route called the principal-less `Memory.append/session/compactSession/clearSession/extract`. A read-only attachment did not stop append, clear or compact. `require-agent` did not refuse an append without an agent. Under `agent-private`, agent `coder` could read agent `planner`'s session. Red: `OperatorPathPrincipalHttpTest` and `SessionIsolationHttpTest`, 6 of 6 failing on main (403 or 400 expected; 200 or 201 returned). Green: 6 of 6 passing. |
| 2 | `MemoryApiController.maintenance` (memory-server/.../api/MemoryApiController.java:756, :776, :793 on main) | **Fixed, #216** | Called `memory.maintain/deduplicate/consolidate(scope)` without a principal. A read-only user's pass retired memories. Red: `aReadOnlyAttachmentRefusesMaintenanceThatWouldRetireMemories` (expected 403, got 200). Green: passing. |
| 3 | memory-mcp-server `McpMemoryServer.read` (memory-mcp-server/.../McpMemoryServer.java:208-221) takes the user from the resource uri | **Not reproduced** | A stock MCP client reading `memory://acme/mallory/MEMORY.md` from a server acting for `jordan` did not receive mallory's memory. The SDK (mcp 2.1.0) sends a read only to the handler of a registered resource, and only the server's own user's files are registered. Kept as a guard test: `McpMemoryServerTest.aResourceUriNamingAnotherUserIsNotServed`. |
| 4 | Workbench demo: `MemoryRig.get/delete(id)` (demos/workbench/.../MemoryRig.java:324-343) look an id up in every known subject through the engine. The chat tools `memory_get` and `memory_delete` (`InstrumentedMemoryTools`:134-166) take no user, and delete is `MemoryStore.forget`, an outright removal. | **Not reproduced (untestable as built); see class 5** | Workbench memories are deliberately `TENANT`-visible: "the reference's namespace was a shared knowledge space by design" (MemoryRig.java:43-46), so a cross-subject read is the documented design. The delete does bypass the principal. `MemoryRig` cannot be built in a test without loading real model weights and writing to `~/.integrallis/workbench` (MemoryRig.java:91-101); `WORKBENCH_DATA_DIR` is an environment variable, which a test cannot set in-process. No test was written, so no bug is claimed. The workbench listening on every interface without authentication is the class-5 finding that makes this reachable from the network. |
| 5 | `/walk` and `/trunks` read `memory.engine()` with no agent (MemoryApiController.java:427-439, :815-861) | Handed to class 3 | Both act as the user, who may read every agent's memories (agent-isolation.md conformance table). Trunks built from agent-private claims and stored in the user scope are a possible leak to other agents; the class-3 PR reports on it. |

## Clean

**memory-server controllers**

- `MemoryApiController`
  - create (`principalFor`, :243) and `storeFacts` (:465).
  - get, update and delete by id (#175): `Memory.get/supersede/invalidate` as the named principal in its own segment.
  - search (:648-680, `recall` as `principalFor`).
  - `/consolidate` (:407-419): writes as the system principal `agent:consolidation` acting for the user (ConsolidationService.java:114-115), by design, over sources already stored.
  - `/trunks` (:436): `principalOf(userId, tenant)`; see finding 5.
  - `/types`.
  - `/tools/{name}`: `MemoryTools` builds the principal from the arguments.
- `RecordController` `/records/{id}`, `/versions`, `/records` and `/journal`: `Request.who()` and `scope()` (:60-196).
- `AuditController` history, journal, verifications, since and verify: `Principal.user(subjectId, tenantId)` over `MemoryScope.of(tenantId, subjectId)` (:81-199).
- `ProjectionController` list and read: `MemoryResources.list/read` with `agentId` (:72-122).
- `ForgetController` preview and apply: `Principal.user` (:82, :109).
- `ReviewController` list and resolve: `principalFor` (:86-115).
- `DreamingController` run, proposals, diff, accept and reject: `principalFor` (:85-249).
- `EventController`: the caller principal (:100-102).
- `ErasureController`: an admin route behind `erasure.enabled` and its shared secret. `memory.engine().records(...)` (:176) is a dry-run count for the segment the request names.
- `AttachmentController`: configures attachments for the named principal (:62).
- `ConfigController` `/config`: the operator view, behind the API token.
- `StructuredMemoryController`, `GuardedMemoryController` and `CantorController`: authenticated deployment principals checked by `StructuredSessions/GuardedSessions.session(principal, tenant, subject)` (`principal.tenantId().equals(tenant) && principal.canActFor(subject)`, GuardedSessions.java:84-86).

**MCP tools (memory-mcp, `MemoryTools`)**

- `memory_store`, `memory_search`, `memory_get`, `memory_delete`, `working_memory_add`, `working_memory_get` and `working_memory_clear` all use `principal(args)` and the principal-taking `Memory` methods (:180-372).
- `memory_types_list` reads no memory.
- `GuardedMemoryTools` and `StructuredMemoryTools` are bound to one session and principal at construction.

**memory-mcp-server**

- Tool calls naming a `userId` other than the server's are refused before dispatch (McpMemoryServer.java:186-189).
- `--read-only` attaches the user read-only (:81-86).

**CLI**

- `EmbeddedBackend`: remember, recall, get, versions, records, update, retract and journal all use `settings.principal()` over the principal's segment (EmbeddedBackend.java:203-288).
- `RemoteBackend`: every request carries `userId`, `namespace` and `agentId` (RemoteBackend.java:240-251).

**Public `Memory` methods**

- Every method that takes a principal has an `AgentIsolationConformanceTest` cell. This branch adds five: `compactSession`, `extract`, `maintain`, `deduplicate` and `consolidate` with a principal.
- The principal-less operator paths (`OPERATOR_PATHS`) are now reached only by in-process adapters that own their session, plus the `Memory` overloads that check first:
  - Spring AI `ConversationCaptureAdvisor` (:149) and LangChain4j `ConversationCaptureListener` (:319) use `WorkingMemorySessions` directly for their own session.
  - No server route calls an operator path any more (grep of memory-server/src/main).

**Workbench, other endpoints**

- Search, recent, stats, scenarios and proposals act as `MemoryRig.principalOf(userId)` (MemoryRig.java:182) over a namespace that is shared by design.
- See finding 4 and class 5.
