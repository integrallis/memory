# Class 3: silent no-op settings and fields (defect hunt, 2026-11-04)

**Question.** Is there a configuration key, request field, profile key, CLI option, MCP argument or
`/api/v1/config` key that is accepted but changes nothing, or that is honoured on one path and
ignored on another?

**Method.** The sites were enumerated mechanically:

- every `application.yml` key and every `@Value`;
- every request DTO and `Map` body;
- every profile key;
- every CLI flag and environment variable;
- every MCP tool argument;
- every `/config` key.

Each was traced to its consumer by reading the code. Each suspect got a test at the lowest layer that
shows it. A suspect counts as a bug only when its test failed on `main` for the stated reason. A
suspect whose test passed on `main` is "not reproduced".

Paths are relative to the repository root, and line numbers are those on `origin/main` at `9818f34`.
Every verdict below was established in this hunt by a test or by reading the code.

## Confirmed and fixed

Each was filed first, then got a red commit (the test alone), then a green commit (`Fixes #N`, with
a CHANGELOG entry).

| # | Site | Defect | Test |
|---|---|---|---|
| #231 | `memory-server/.../api/ForgetController.java:68-118` | The forget preview and apply drop unknown `Map` keys. A misnamed `memoryType` (the route calls it `type`) beside a `predicate` widened the preview to every type. A misnamed `ids` on apply retired the whole preview. | `ForgetUnknownFieldHttpTest` |
| #232 | `MemoryApiController.java:189-191, 1132-1135`; `memory-mcp/.../MemoryTools.java:190-193, 444-448` | `isolation.require-session` could not be satisfied, because `sessionId` went to metadata and the check reads the scope. | `RequireSessionHttpTest`, `MemoryToolsSessionScopeTest` |
| #233 | `trunk/TrunkService.java:114-160`; `MemoryApiController.java:815-861` | `/trunks` and `/walk` read the raw store. Under `agent-private`, one agent's private claim reached other agents through a trunk, and `/walk` ignored `agentId`. | `TrunkAgentPrivacyHttpTest` |
| #235 | `MemoryApiController.java:534-602` | PUT accepted `singleValued`, `subject`, `predicate`, `object`, `validFrom`, `occurredAt`, `source` and `sessionId` and ignored them. POST refuses `singleValued`. | `UpdateUnappliedFieldsHttpTest` |
| #236 | `MemoryTools.java:255-269` | `memory_search` trimmed by `memoryType` after top-k, which REST had already fixed. It also ignored the type's `retrieveNum`, which REST applies. | `MemoryToolsTypedSearchTest` |
| #237 | `MemoryTools.java:180-200, 333-338, 465-478` | The tools stored an unknown `memoryType`, recorded an unknown `role` as the user, turned a non-numeric `limit` into 5, and dropped undeclared arguments such as `namespace`. | `MemoryToolsArgumentsTest` |
| #238 | `extraction/LocalFactExtractor.java:97-103`; `MemoryServerConfig.java:224-247` | `memory.facts.fail-on-error` was honoured by the hosted extractor only. The local extractor (the default) swallowed failures. | `LocalFactsFailOnErrorTest` |
| #239 | `api/SessionController.java:108-111, 187-191` | `sessions.auto-compact=true` without a summarizer promoted turns but never folded them, while `/config` reported `sessionAutoCompact=true`. | `AutoCompactNeedsSummarizerTest` |
| #240 | `api/ConfigController.java:239` | `/config` reported the declared `embedderWorkers=0`, not the pool size that runs. | `EmbedderWorkersReportedTest` |
| #241 | `consolidation/ConsolidationService.java:74-81`; `ConfigController.java:315-327` | Consolidation builds its own summarizer (possibly a hosted one) while `/config` reported only `summarizerRoute ... (off)`. | `ConsolidationSummarizerRouteTest` |
| #244 | Typed `@RequestBody` records; `SearchRequest` (`MemoryApiController.java:1035-1059`) | Unknown fields were dropped server-wide, and search fields that are bound but ignored were only logged once per process. Fixed per the owner's option C: erasure, verify and events refuse unknown fields with a 400 (forget did already, #231). Search and store name every unknown or ignored field in a `Memory-Ignored-Fields` header and in the message. | `UnknownRequestFieldsHttpTest` |
| #245 | `MemoryServerConfig.java:385-425` | A profile silently discarded individually set policy properties. Fixed per the owner's option B: the profile wins, and each differing property is logged at WARN and reported in `profile.overridden` on `/config`. | `ProfileOverridesPropertiesTest` |
| #243 | `demos/workbench/src/main/resources/application.yml` | 12 keys had no consumer: `memory.working-memory.ttl`, `memory.index.*`, `memory.security.*`, `spring.ai.mcp.server.*`, `management.*`. | `WorkbenchYamlKeysTest` |

## Confirmed, awaiting an owner decision

Each red test is committed and `@Disabled("#N: ...")`. The options are in the issue.

| # | Site | Defect | Why a decision |
|---|---|---|---|
| #242 | `memory-cli/.../EmbeddedBackend.java:99-132` vs `RemoteBackend.java:72-77` | `MEMORY_ADMISSION_*` and `MEMORY_ISOLATION_*` are ignored with `--server`. | The server reads the same variable names (`application.yml:62-64, 100-103`). A refusal was written and then reverted, because it breaks a shell running both. The options are refuse, warn, or compare with the server's `/config`. |

## Not reproduced

| Suspect (survey) | Result |
|---|---|
| A misspelled `dryRun` on `POST /api/v1/admin/erasure` turns a dry run into an erasure | **Not reproduced.** `dryRun` is a primitive `boolean`, and Jackson 3 refuses a missing primitive with `HttpMessageNotReadableException`, so the request is a 400 and nothing is erased (measured in this hunt). An extra unknown field beside a correct `dryRun` was dropped; it is now refused (#244). |
| A forget preview with only a misnamed selector matches the whole segment | **Not reproduced as stated.** An empty selector is refused ("a forget selector needs at least one condition"). The reproducible form, a misnamed field beside a kept one, is #231. |
| The hosted fact extractor reads `memory.facts.*` only from JVM system properties (`LlmFactExtractor.java:132-133`) | **Not tested.** Proving it needs a hosted key, and spend is stopped. It is recorded on #238 and not changed. |

## Clean

| Site | Why clean |
|---|---|
| `application.yml`: `server.port`, `management.*`, `spring.application.name` | Read by Spring Boot. |
| `bind`, `auth`, `token` | `ApiAccessConfiguration.java:52-59`. `auth=none` together with a token is refused. |
| `data-dir`, `embedder`, `audit.journal` | `MemoryServerConfig.java:56, 459, 463`; `ApiAccess.java:60`; `ConfigController.java:128`. |
| `dreaming.trigger.*` | `MemoryServerConfig.java:437-440` → `DreamTriggers.parse`. An out-of-range value stops the server. |
| `types.verticals`, `retrieval.*`, `trunk.*`, `trust.*`, `summarizer.*`, `rerank.*` | All consumed (`MemoryServerConfig.java:114, 260-262, 324, 350-353, 453-455`; `TrunkService.java:57-60`). |
| `facts.enabled`, `facts.model`, `canonical-predicates`, `vocabulary` | Consumed (`MemoryServerConfig.java:111, 198, 218, 225-227`). |
| `@Value` keys that are not in the yml | All consumed, with consistent spelling: `tenant`, `admission.last-write-wins`, `index`, `vectors.rebuild`, `erasure.*`, `consolidation.*`, `trunk.max-claims`, `guarded.*`, `structured.*`, `cantor.*`. A `consolidation.model` that is set is refused. |
| Profile keys | All 13 reach `ProfileApplier`. The loader refuses an unknown key, a missing section or a bad value. Covered by `BundledProfileHttpTest`. |
| `/config` keys read from beans | `index`, `supersede`, `lastWriteWins`, `admissionPolicy`, `isolationPolicy`, `reviewQueue`, `validator`, `trust`, `trunks`, `dreaming.*`, `eventsEnabled`, `profile.*`, each stage's `*Route`, `bind`, `auth`. Exceptions: #240 and #241. |
| Dreaming, review, records, projection, attachments and events controllers | Every parameter they accept is consumed. `/records` treats a missing `validAt` as unconstrained and search treats it as now; this is documented at `RecordController.java:118-121`. |
| CLI flags | `--store`, `--server`, `--tenant`, `--user`, `--agent`, `--output` and `--profile` work on both backends, as do `remember`, `update` and `retract`. `recall -k`, `--as-of`, `--known-at`, `-t` and `--touch` work on both. |
| CLI `get`, `list`, `log`, `history`, `blame` | Applied client-side, so identical on both backends. |
| CLI profile keys | `Profiles.java:53` is strict. |
| `StructuredMemoryTools` and `GuardedMemoryTools` | Require an exact key set. |
| `memory-mcp-server` options | Unknown options are refused. `--read-only` is honoured through `attach`, and a mismatched `userId` is refused. |
| MCP `memory_store` trust (survey S9) | By design. A tool write is the agent calling a tool (`WriteAuthority.AGENT_TOOL`). Trust is keyed on the ingestion source, so giving a tool write a source's configured trust would be wrong. |
| Cardinality on create (`singleValued`) | Refused on create since #193. On update it is part of #235. |

## Survey items folded into the issues above

- S1: #231 and #244.
- S2: #232.
- S4: #233. `/consolidate` and `/maintenance` are segment-wide operator routes; their principal is the class-1 PR's.
- S5: #235.
- S6: #244.
- S7: #236, MCP side. The embedded CLI's `recall -t` builds its `Memory` with the built-in registry, which declares no `retrieveNum`.
- S8: #236.
- S9: #237, apart from trust, which is clean.
- S10: #238.
- S11: #241.
- S12: #239.
- S13: #245.
- S14: #240.
- S15: #242.
- S16 (guarded and structured deployment JSON ignores unknown top-level keys; `ProfileLoader` keeps the last of duplicate keys): **not tested here.** Both are recorded as suspects for a later pass.

Excluded from this class and handled in the class-1 PR: the REST session routes and `/maintenance` calling principal-less facade paths (survey S3).
