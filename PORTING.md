# Porting ledger

Every behaviour reimplemented from the reference system traces here to the base file that was
**directly inspected** — not summarized, not recalled. The base is
`projects/memory-research/base/` (a private, never-released prototype on a commercial store —
its vendor's branding is deliberately kept out of this repository, so base file names are cited
with the vendor prefix elided: `*MemoryPromotionService.java` means the base's promotion service,
`*_memory_server.py` its benchmark adapter), used as a
behavioural reference under clean-room discipline: its code is read to learn what the behaviour
is, and re-expressed, never lifted.

This ledger is the authority on what has been ported and what has not: read it before relying on a
behaviour the README or the docs describe. Rows still marked `pending` are not ported, and where a
shape was ported without its weights the row says so (importance ranking, for instance, defaults to
zero here pending an ablation rather than inheriting the base's 0.2/0.6/0.2 split).

The rule this ledger enforces: **a survey or summary is a lead, not a source.** A behaviour lands
here only once the base file itself has been read in-session, with the line references recorded.
The two divergences below were found precisely by upgrading from summary to source — the summary
was accurate, and the port still drifted.

| ported behaviour | our code | base source inspected | verified |
|---|---|---|---|
| Working-memory shape: messages, summary slot, staged area, data map | `WorkingMemory` | `model/WorkingMemory.java` (maxTokens=8000 line 59; ttlSeconds=3600 line 72) | 2026-09-03 |
| Message persisted-at mark, unpersisted view | `MemoryMessage` | `model/WorkingMemory.java` / `MemoryMessage` (`persistedAt`, `getUnpersistedMessages()`) | 2026-09-03 |
| Promotion categorization: explicit type → eventDate → `memoryCategory` hint → semantic | `WorkingMemorySessions.categorize` | `service/impl/*MemoryPromotionService.java:116–141` | 2026-09-03 |
| Hint restricted to promotion targets {episodic, semantic} | same | `*MemoryPromotionService.java:40` (`SUPPORTED_TYPES`) | 2026-09-03 — **divergence found and fixed**: first port accepted any known type |
| Extraction grounding: pronouns→names, app user always "User", relative→absolute dates, spatial and definite references, empty for trivial content | `GroundedExtractor` prompt | `src/main/resources/prompts/memory-extraction.st` (rules 1–4, read in full) | 2026-09-03 |
| Never store the application user's given name | same | `memory-extraction.st` rule 1, "My name is Alice…" example | 2026-09-03 — **divergence found and fixed**: rule missing from first draft |
| Episodic lifecycle: TTL 7d default / 30d max, +6h extend-on-access, pinned bypasses TTL; decay half-life 24h, min importance 0.1, max 1000, DECAY_SCORE eviction | ported as `TypeRegistry.referenceEpisodic*`, opt-in through `withReferenceDecay()`; not the default since E119 (#85) | `module/impl/EpisodicMemoryModule.java:49–92` | 2026-09-03 (read; not yet ported) |
| Workflow lifecycle: TTL 90d/365d, +7d extension, LRU eviction | ported as `TypeRegistry.referenceWorkflow*`, opt-in through `withReferenceDecay()`; not the default since E119 (#85) | `module/impl/WorkflowMemoryModule.java:53–92` | 2026-09-03 (read; not yet ported) |
| TTLPolicy shape: defaultTTL, maxTTL, extendOnAccess, extensionAmount, pinnedBypassTTL | pending (M3) | `module/config/TTLPolicy.java:18–30` | 2026-09-03 (read; not yet ported) |
| ForgettingPolicy shape: enabled, evictionStrategy, decayEnabled, decayHalfLife, minImportanceThreshold, maxMemories, compactionEnabled | pending (M3) | `module/config/ForgettingPolicy.java:18–36` | 2026-09-03 (read; not yet ported) |
| Workbench scenarios: knowledge-sharing and tdd-policy actors, store texts, ask steps | `demos/WorkbenchScenarios` | `demos/agentic-memory-workbench/.../PredefinedScenarios.java:39–169` and the tdd cascade builder, read directly | 2026-09-03 |
| REST envelope `{success, data, message, error, timestamp}`, nulls omitted | `memory-server` `ApiResponse` | `controller/dto/ApiResponse.java:11–36` | 2026-09-02 |
| Store request shape (text/memoryType/userId/namespace/sessionId/topics/entities/pinned), 201 + `data.id` | `MemoryRequest`, `MemoryApiController.createMemory` | `controller/dto/MemoryRequest.java:15–33`; `controller/MemoryApiController.java:61–113` | 2026-09-02 |
| Search request shape, all fields incl. RAPTOR/reranking flags; unknown fields ignored (adapter sends `enableMacroAttention`, absent even from the base DTO) | `SearchRequest` | `controller/dto/SearchRequest.java:15–121`; adapter payload `benches/memory-agent-bench/real-benchmark/methods/*_memory_server.py:242–269` | 2026-09-02 |
| Response shape (id/text/…/topics/entities/metadata); adapter reads `data[i].text` | `MemoryResponse` | `controller/dto/MemoryResponse.java:16–33`; `*_memory_server.py:968–1003` | 2026-09-02 |
| Endpoint surface: POST /, GET|PUT|DELETE /{type}/{id}, POST /search, GET /types (also the adapter's health check) | `MemoryApiController` | `controller/MemoryApiController.java:61–324`; health check `*_memory_server.py:1121–1136` | 2026-09-02 |
| Unknown memory type → 400 via registry lookup | `requireKnownType` | `MemoryApiController.java:68,105–107` (`getRequired` → IllegalArgumentException → badRequest) | 2026-09-02 |

| Benchmark harness protocol: 1000/100 tiktoken chunking, SubEM + token-F1 best-of scoring, adapter store/search payloads, default answer prompt | `memory-bench/harness/run_memory_bench.py` | base runner lines 56–134 (chunking, scoring) and 749–830 (CLI shape); adapter lines 20–31 (weights), 109–290 (payloads), 632–749 (prompts). CR/summarization prompt variants NOT ported yet — recorded in the harness docstring | 2026-09-03 |
| Eight agent tools: memory_store/search/get/delete, working_memory_add/get/clear, memory_types_list | `memory-mcp` `MemoryTools` | base `mcp/MemoryMcpTools.java` (the eight `@Tool` methods and their descriptions, read for wording and parameter sets) | 2026-09-04 |
| Working-memory summarization when over token budget | `WorkingMemorySessions.compact` | base `application.yml:95` (`memory.working.summarization`) and the `maxTokens`/summary slot in `model/WorkingMemory.java` | 2026-09-04 — the field was ported earlier, the behaviour was not; the budget described a policy that did not exist |
| Importance as a ranking term beside relevance and recency | `RetrievalSettings.withImportance` + `MemoryStore.scoreOf` | base `module/search/SearchRequest.java:142–164` (`typeAwareScoring`, importance 0.2 / relevance 0.6 / recency 0.2) | 2026-09-04 — shape ported, weights NOT: ours defaults to zero pending an ablation |
| Post-hoc compaction: deduplicate a segment, summarize old episodic memories | `Compaction` (`deduplicate`, `consolidateOlderThan`, episodic only since #277) + facade `deduplicate`/`consolidate` | base `service/MemoryCompactionService.java:41–63` and `service/impl/RedisMemoryCompactionService.java:109,158,234` (`compactUserMemories`, `compactOldEpisodicMemories`, `deduplicateMemories`, stats shape) | 2026-09-04; 2026-12-04 — #277: consolidation refuses every type but episodic and its instruction recounts episodes (facts as what was said) instead of a factual summary |
| Spring Boot auto-configuration with a properties surface | `MemoryAutoConfiguration` + `MemoryProperties` (`integrallis.memory.*`) | base `autoconfigure/MemoryServerAutoConfiguration.java`, `autoconfigure/MemoryServerProperties.java` (nested enable-flags per subsystem), `META-INF/spring/...AutoConfiguration.imports` | 2026-09-04 |
## Deliberate improvements over the base (not divergences)

Recorded so an auditor can tell drift from decision:

- **A store request must name its write authority (#22).** `MemoryRequest.authority` (HUMAN, HOOK,
  VERIFIER, AGENT, AGENT_TOOL, FILE_EDIT, PIPELINE, IMPORT, CONSOLIDATION) is required; a request
  without one is a 400, never given a default. The base's request shape and the benchmark adapter's
  store payload have no such field, so an adapter written against the base must add one (our
  harness clients send `IMPORT`; trunks send `CONSOLIDATION`).

- **Get, update and delete by id act as a named user (#175).** The base's
  `getMemory(@PathVariable String type, @PathVariable String id)` and
  `deleteMemory(@PathVariable String type, @PathVariable String id)` take no user
  (`controller/MemoryApiController.java:122–124`, `196–198`), and its `updateMemory` binds a
  `MemoryRequest` whose `userId` it never reads (`:154–172`): ids lived in one global keyspace.
  Here `GET` and `DELETE /api/v1/memories/{type}/{id}` require a `userId` query parameter (a
  missing one is a 400, as on every other endpoint) and take an optional `namespace` and
  `agentId`; `PUT` uses the body's `userId`, `namespace` and `agentId`. Each reads only that user's
  segment, as that principal, so another user's or another tenant's id is a 404 and a record the
  principal may not read is a 403. The first port searched every segment the server had seen and
  acted as the record's owner, which returned any tenant's record to anyone who knew its id. A
  client written against the base must add the user to these three calls.

- **Every request carries the server's API token, and the server listens on loopback (#187).**
  Every path except `/actuator/health` and its probe groups answers 401 without `Authorization:
  Bearer <token>`; the server generates the token in `<data-dir>/token` or `~/.memory/token`, and
  binds `127.0.0.1` unless `memory.server.bind` says otherwise. A client written against the base's
  API, such as a benchmark adapter, must send the header, or the server must be started with
  `memory.server.auth=none`, which it reports on `/api/v1/config` and warns about at every start.

- **Promotion routes through admission** (dedup + contradiction), where the base blind-stores
  (the base promotion service's `promoteMemory` writes directly). The base's own dedup exists but is
  not in its promotion path.
- **Line-oriented extraction output** where the base uses JSON via Spring AI structured output —
  ours parses without a serialization dependency and degrades per-line; the *content* rules are the
  base's.
- **Extractor not invoked when nothing is unconsumed** — the base has no automatic trigger at all
  (its `debounceSeconds` config exists but nothing schedules it), so this path is ours.
- **REST DELETE retires instead of deleting** (`MemoryApiController.java:196–213` deletes bytes;
  ours closes validity under a RETRACTED claim — search stops surfacing it, GET still answers,
  history stays time-travelable). The never-delete-raw invariant outranks surface parity.
- **REST PUT supersedes instead of mutating** (`MemoryApiController.java:154–187` edits in place;
  ours invalidates under SUPERSEDED and admits the update as a new record with a new id).
- **Ignored search fields are warn-logged once per field** — the base accepted and silently
  dropped what its engine didn't use; a switch that silently does nothing poisons measurement.
- **Parallel store phase in our harness copy** (`--store-workers`) — storing is order-free and
  embarrassingly parallel; scoring, retrieval and generation are untouched, so wall clock changes
  and measurements do not. The engine serializes writers internally; the server pools embedders.
- **Auto-configuration defaults to restraint.** The base enabled its subsystems by default
  (`mcp.enabled=true`, `restApi.enabled=true`, `deduplication.enabled=true`); ours registers only
  what costs nothing to have — the facade and the capture advisor — and makes anything that spends tokens
  or rewrites prompts opt-in. Every bean is `@ConditionalOnMissingBean`, so an application with its
  own stores, evaluator or PII policy keeps them and the configuration steps aside.
- **Compaction retires; the base removed.** `deduplicateMemories` deleted duplicate rows and
  reported `bytesSaved`; ours invalidates the restatement under a SUPERSEDED claim naming the
  survivor, so an over-aggressive pass is reversible, the segment still answers as of earlier
  instants, and there is an audit trail. We report no bytes saved, because we save none — that is
  the trade the never-delete invariant makes on purpose.
- **The survivor of a duplicate group is the highest-trust copy, then the earliest, never simply
  the latest, and never the pinned one for being pinned** — a later near-duplicate that genuinely contradicted would
  have been caught at admission, so what reaches compaction is restatement, and keeping the newest
  would make "write last, write often" a store takeover (the exact move the memory-poisoning
  literature describes; every shipping product resolves by recency). A pin that elected would be
  the same move with one field any writer may set; a pinned copy is only never retired. Compaction
  and the dreamed duplicate merge elect by one rule (`MemoryStore.duplicateSurvivor`) and compare
  only copies of one scope and access policy.
- **Consolidated summaries carry a `derivedFrom` trail**, so the detail summarization destroys is
  traceable to the memories that held it — and those memories are retired, never removed.
- **Importance is blended, not added, and defaults to off.** The base shipped fixed weights
  (0.2/0.6/0.2) as a default; ours is `(1-w)·relevance + w·importance` with `w=0`, so a memory
  cannot out-rank a more relevant one by importance unless a caller asks for that trade, and the
  weights that ship are the ones an ablation chose rather than the ones we inherited.
- **Compaction never folds an unconsumed turn.** The base summarized the transcript when it
  exceeded its budget; ours refuses to fold a message extraction has not yet seen, because such a
  turn has not had its chance to become a long-term memory and summarizing it away destroys it
  silently. A failed summarizer likewise costs nothing — a context problem is never traded for
  data loss.
- **Tools are framework-neutral specs, not annotated Spring beans.** The base bound its tools to
  Spring AI annotations, so its tool surface only existed inside that framework. Ours is a catalog
  of specs (name, description, parameters, handler) with no MCP SDK, Spring, or serialization
  dependency; adapters bind them to MCP, Spring AI or LangChain4j, and the server exposes them over
  HTTP so a host without MCP can still call them.
- **Tool failures answer in the tool's own channel.** A denied or malformed call returns a sentence
  the agent can act on; an exception crossing the tool boundary teaches a model nothing and usually
  ends the turn.
- **Per-run retrieval profile instead of per-request weights** — the engine fuses by reciprocal
  rank (measured better than weighted-sum defaults on our harness), so `textWeight`/`vectorWeight`
  have no analog; harnesses fix one config per process anyway, and ours records
  `RetrievalSettings.describe()` at boot.

## Framework support policy (adopted from vectors/models, verified in their sources 2026-09-03)

One artifact per framework across supported lines — Spring AI 1.1.x + 2.0.x (+ 2.1 RC), LangChain4j 1.x
(0.x out of scope). Framework deps are `compileOnly`; the application's BOM owns versions; the
published POM must never contain `org.springframework.*` or `dev.langchain4j` groupIds (models
enforces this with a POM check at publish; memory's copy, `verifyPomFrameworkGroups`, runs under
`check` since #48). Compatibility is proven by the framework-compat CI matrix (`-PspringAiVersion`
/ `-PspringBootVersion` / `-Plangchain4jVersion` overrides, with the resolved version asserted by
`verifyFrameworkVersions`; this repository has no dependency locking, so models' `--write-locks`
has no counterpart), not claimed from baselines — see `docs/framework-compatibility.md`. Known cross-version traps recorded in the models and
vectors sources: Spring AI 2.0 removed provider-owned tool execution (reflection guard), 1.0 lacks
`EmbeddingOptions.builder()`, Boot 3→4 moved actuator auto-config packages, 2.0 pairs with
Jackson 3 + newer Micrometer. Our adapters are the family's first `Advisor` implementations —
neither vectors nor models ships one. Spring AI's own post of 2026-04-15 targets the deprecation
of `ChatMemory` for Spring AI 2.1 in favour of Spring AI Session (event-sourced history with
compaction), and says Session and long-term memory are two layers, "neither replaces the other";
the Spring AI adapter therefore does not implement `ChatMemory` — history stays with the
application's short-term mechanism and the capture advisor feeds turns into working memory beside
it (2026-10-31).

## Still to verify against source (leads from the survey, not yet inspected)

- Per-type search behaviour and `typeAwareScoring` weights (`module/search/SearchRequest.java`)
- Compaction and maintenance semantics (the base compaction service, `MemoryMaintenanceService`)
- The security SPI shapes (`security/spi/*`) — ours were designed independently; a comparison pass
  is owed before claiming coverage of the base's surface

## generation_max_length — omitted in the original port, restored 2026-09-06

`MemoryAgentBench/configs/data_conf/*/*.yaml` carries `generation_max_length` per dataset, and
`agent.py:54` assigns it straight to `self.max_tokens` for the answering call. The values are 10 for
all eight FactConsolidation configs, 20–50 across Accurate_Retrieval, 1200–2000 for
Long_Range_Understanding.

Our `run_memory_bench.py` used `max_tokens=2000` everywhere. The omission is not cosmetic: SubEM
tests whether the gold is a substring of the prediction, so a longer answer contains it more often
by accident. Re-scoring our 2026-09-06 arms truncated to 10 tokens costs 0.13–0.20 SubEM (E66).

Restored as `--max-answer-tokens`, where 0 selects the published value for the competency. The
default stays 2000 so that every number measured before this date remains reproducible under the
configuration that produced it.

## Predicate vocabulary — what was read, 2026-09-07

Read at source level while designing `docs/proposals/predicate-vocabulary.md`. Recorded because a
survey is a lead and only an inspected file is evidence.

- **Graphiti** `graphiti_core/utils/maintenance/edge_operations.py:122-163, 623-660` — optional
  declared edge types as Pydantic models, constrained per `(source_type, target_type)` by
  `edge_type_map`; `resolve_extracted_edge` makes one LLM call per extracted edge and returns
  `(resolved, duplicates, invalidated)`.
- **Cognee** `cognee/modules/ontology/matching_strategies.py`, `ontology_env_config.py:23`,
  `get_default_ontology_resolver.py:41-58` — optional RDF/OWL ontology, `rdflib` resolver, fuzzy
  `difflib` matching at cutoff 0.8, resolver is `None` when no ontology is configured.
- **HippoRAG-v2** `src/hipporag/HippoRAG.py:321-323, 567-575, 1265-1277` — no vocabulary at all;
  cosine-KNN **synonymy edges** between *entity* embeddings (`synonymy_edge_topk`,
  `synonymy_edge_sim_threshold`, `cosine_knn_v1`). Adds edges rather than merging nodes.
- **Knowl** `MemoryAgentBench/methods/knowl.py:1-18` — write-time supersession on
  `subject + relation`, the same key we use, with a `KNOWL_SUPERSEDE=0` ablation.

Nothing was ported. The proposal borrows HippoRAG's synonymy idea and applies it to relations
rather than entities, which is not what HippoRAG does and is recorded as our variation.

## OKF Agent Memory — what was read, 2026-09-07

`github.com/okf-memory/okf-agent-memory` @ `d4c523e`, MIT, Go, zero dependencies. Implements Open
Knowledge Format v0.2 (spec under `GoogleCloudPlatform/knowledge-catalog`). Read while writing
`docs/proposals/okf-interop.md`.

- `pkg/okf/types.go:18-75` — the `Concept` model: `generated {by,at}`, `verified []{by,at}`,
  `status`, `stale_after`, `sources[]` with `usage_count`, and `AttestedComputation{runtime,
  computation, executor, attester, parameters}`.
- `pkg/okf/search.go:1-30` — in-memory BM25 over concepts with inbound/outbound link lists.
- `pkg/okf/mutate.go:30-141` — writes are `os.WriteFile`; no lock, no transaction. Git is the
  concurrency and history story.
- `d4c523e` — gates a verification older than the generation it verifies (`verified.at <
  generated.at`) under `--strict`, and adds an opt-in `--stale` lifecycle gate.
- Read again 2026-11-03 for #59 (local clone at `memory-research/reference_repos/okf-agent-memory`,
  branch `main`): `pkg/okf/types.go:84-98` (`AttestedComputation{Runtime, Computation, Executor,
  Attester, Parameters []Parameter{Name, Type, Required}}`, all `omitempty`) and
  `pkg/okf/parser.go:252-348` (the key switch has no `attestation` case, so `setExtra` keeps the
  block verbatim as an unknown block). `Attestation` takes the five fields and their names from the
  former; `OkfAttestation` reads the block the latter leaves verbatim. Nothing else ported.

Nothing ported. The granularity is the file: grepping `pkg/okf` for subject/predicate/triple/claim
returns a single comment, so OKF has no fact-level supersession. That is the one part of its model
we must not adopt — fact-level supersession is the measured +0.335 on multi-hop (E71).

**Re-read 2026-11-02 at `d0139dc` for the projection format (#13), and ported to test code.**
`OkfValidator` (memory-core `com.integrallis.memory.core.okf`, MIT notice in its javadoc; first written as test code `OkfConformance`) ports `pkg/okf/validator.go`
`Validate` with the `--strict --drift` checks, `pkg/okf/parser.go` `ParseConcept` and its helpers,
`pkg/okf/bundle.go` `Load`/`buildGraph`/`ResolveLink`, `pkg/okf/types.go` `IsValidActor` and
`pkg/okf/scope.go` `IsExternalLink`. Not ported: the scorecard and `--stale-within`. Findings that
shaped `docs/projection-format.md`: only `type` is required; `timestamp` is a v0.2 legacy gate
finding; links from an `index.md` do not count against orphaning, so a bundle needs concept-to-concept
links to pass `--strict`; and the drift check reads only `-`, `–` or `:` listing separators.

**Read against the normative text 2026-11-10 (#367).** `GoogleCloudPlatform/knowledge-catalog`
`okf/SPEC.md` at repository commit `0aa870cd` (the file last changed in `62432a0`, 2026-08-21),
with its four published bundles copied as fixtures (Apache-2.0, `memory-core/src/test/resources/okf/knowledge-catalog`).
Where it differs from the `d0139dc` port, the port now follows the spec: SPEC.md:284-285 and §5.5
(timestamps are ISO 8601 datetimes with an offset; `stale_after` is an instant, stale when `now >=
stale_after`), SPEC.md:392-393 (`verified` is independent of `generated.at`, so the port's
"superseded verification" gate is removed; the import follows the owner's rule (c), carrying such an entry except onto a re-import with changed content), and §10.2 (a
`type: Attested Computation` concept's top-level contract, read by `OkfComputationContract` into
`ComputationContract`). The older date form and the nested `attestation` block are still read.
Nothing was copied from the spec; the rules were re-expressed against it.

## Spring AI AutoMemoryTools — read 2026-11-02

`org.springaicommunity:spring-ai-agent-utils:0.13.0`, Apache-2.0, sources jar from Maven Central.
`AutoMemoryTools.java` has no memory-file parser: `MemoryView` lists a directory two levels deep and
returns file text with line numbers; the `MEMORY.md` line shape (`- [Title](filename.md) — one-line
hook (≤150 chars)`) and the `name`/`description`/`type` front matter are prose in its `@Tool`
descriptions only. Nothing ported; used as a test dependency in `memory-spring-ai`
(`AutoMemoryToolsProjectionTest`), which reads that prose from the jar.

## LangChain4j catalog tools and Quarkus — read 2026-12-13 (#45)

Read `dev.langchain4j:langchain4j:1.6.0:sources`:
`service/tool/ToolProvider.java`, `ToolProviderResult.java` and `ToolExecutor.java`.
`provideTools` supplies a specification/executor map for each AI Service invocation;
`executeWithContext` delegates to `execute` with the conversation id and returns text.
`MemoryToolProvider` uses that common interface. Newer lines deprecate the result's map accessors;
only the compatibility tests suppress those warnings, keeping the 1.6 floor executable.
Memory tool specs are adapted, not copied, from `memory-mcp`; the host supplies caller binding.

Read `io.quarkiverse.langchain4j:quarkus-langchain4j-core:2.0.0:sources`,
`io/quarkiverse/langchain4j/RegisterAiService.java`, and its parent/BOM POMs on Maven Central.
The parent pins Quarkus 4.0.0 and LangChain4j 1.24.0. `@RegisterAiService` discovers a CDI
`ToolProvider` through `BeanIfExistsToolProviderSupplier`, and a `ChatMemoryStore` supplies the
default chat memory provider's storage. The standalone `integration-tests/quarkus` build uses
those hooks with the source checkout and a scripted model; it does not publish or resolve a
previous Memory snapshot. The core adapter's existing compatibility matrix stays independent.

## LangChain4j 1.17.2 → 1.23.0 — read 2026-11-03 (#42)

**Version read.** `langchain4j-core` `maven-metadata.xml` on Maven Central lists `1.23.0` as the
newest release (versions after the baseline: 1.18.0–1.18.1, 1.19.0–1.19.5, 1.20.0–1.20.2, 1.21.0,
1.22.0, 1.23.0). Read from the Maven Central sources jars: `langchain4j-core-1.17.2-sources.jar`,
`langchain4j-core-1.23.0-sources.jar`, `langchain4j-1.17.2-sources.jar` and
`langchain4j-1.23.0-sources.jar` (the `AiServices` module), and
`io.quarkiverse.langchain4j:quarkus-langchain4j-core:2.0.0.Beta2` (its parent POM pins
`langchain4j.version` 1.23.0). The two core trees were compared file by file; paths below are inside
the jars, line numbers are 1.23.0 unless stated.

**What touches `memory-langchain4j`.**

- *Compile surface — no change.* Every type the adapter uses is unchanged in signature:
  `ChatMemoryStore`'s three abstract methods, `ContentRetriever.retrieve(Query)`, `Query`,
  `Content`, `TextSegment`, `Metadata.from(Map)` (`data/document/Metadata.java:443`; only its
  key-conflict message changed, `:475`), `UserMessage.singleText()` (`data/message/UserMessage.java:148`),
  `AiMessage.text()`, `SystemMessage.text()`, `ToolExecutionResultMessage`, `ChatMessageType`. The
  unmodified adapter built and passed its tests on 1.23.0 before any change here.
- *Behaviour gap — fixed.* 1.20.0 added asynchronous defaults that fail rather than offload:
  `store/memory/chat/ChatMemoryStore.java:68` `getMessagesAsync`, `:87` `updateMessagesAsync`,
  `:104` `deleteMessagesAsync`, and `rag/content/retriever/ContentRetriever.java:67`
  `retrieveAsync`, each returning `AsyncNotSupported.failedFuture` (`internal/AsyncNotSupported.java`).
  `ChatMemory` gained `addAsync`/`setAsync`/`messagesAsync` (`memory/ChatMemory.java:133,152,168`),
  and `MessageWindowChatMemory.addAsync` composes the store's async methods
  (`langchain4j: memory/chat/MessageWindowChatMemory.java:77-85`). The asynchronous AI Service turns
  a store without them into `UnsupportedFeatureException`
  (`langchain4j: service/DefaultAiServices.java:1186-1191`). For retrieval,
  `AiServices.contentRetriever(...)` builds a `DefaultRetrievalAugmentor` without
  `offloadBlocking` (`langchain4j: service/AiServices.java:922-931`; the flag defaults to false,
  `rag/DefaultRetrievalAugmentor.java:137`), and that augmentor calls `retrieveAsync` and fails
  loudly when it is unimplemented (`:271`, `:285-306`). So on 1.20+ our store and retriever were
  unusable from an asynchronous or reactive AI Service. Both now implement the async methods by
  running the blocking call on an explicit executor (a virtual thread per call by default,
  configurable) — the option `ChatMemoryStore`'s javadoc names for a blocking store. They carry no
  `@Override`, so the classes still compile on 1.17.2. `LangChain4jAdaptersTest` calls them through
  the framework interfaces by reflection: it failed with `AsyncNotSupportedException:
  updateMessagesAsync() is not implemented by ...MemoryChatMemoryStore` on 1.23.0 before the change,
  and on 1.17.2 it asserts the seam is absent.
- *Deprecations.* None in the types above (no `@Deprecated` added to `ChatMemoryStore`,
  `ChatMemory`, `ContentRetriever` or the message types between the two trees).
- *Lossy round trip — recorded, not changed.* `SystemMessage` gained attributes in 1.21.0
  (`data/message/SystemMessage.java:63`) and `AiMessage` gained generated audio as an attribute in
  1.23.0 (`data/message/AiMessage.java:147`). The store keeps text only, as it already did for
  `UserMessage`/`AiMessage` attributes on 1.17.2, so these do not survive a round trip.
- *New observation seams.* `observability/api/listener/` gained `AiServiceInvocationSummaryListener`,
  `RetrievalAugmentedListener`, `AiServiceCancelledListener` and `ToolCompensatedEventListener`;
  `InvocationContext.originalUserMessage()` (since 1.21.0, `invocation/InvocationContext.java:69`,
  default `null`) carries the user message without retrieved content. `ChatModelListener` now
  documents that callbacks must not block (`model/chat/listener/ChatModelListener.java:10`).
- *Quarkus.* `@SharedMemory` (`io/quarkiverse/langchain4j/SharedMemory.java:15-18`) generates memory
  ids `<default-id>#<value>` (default `<default-id>#<AI service FQN>.<method>`); `@MemoryId`
  (`langchain4j: service/MemoryId.java`) is byte-identical between 1.17.2 and 1.23.0. Such ids
  contain no `/`, so `MemoryChatMemoryStore.defaultScopes` maps them to a session under the
  configured tenant and subject; an application that wants tenant/subject from the id supplies its
  own `ConversationScope`.

**Baseline.** Bumped to 1.23.0 in `gradle.properties` and `memory-langchain4j/build.gradle.kts`;
the 1.x line is still compatible. `./gradlew :memory-langchain4j:build` passes on 1.23.0 and with
`-Plangchain4jVersion=1.17.2` (the resolved `langchain4j-core` checked with `dependencies` for each).

**Decision for #45 (observe turns rather than own history).** The current release offers the hook,
and it makes observing the better shape for the write path. `AiServices.registerListener`
(`langchain4j: service/AiServices.java:954`; already at `:880` in 1.17.2) receives
`AiServiceStartedEvent.userMessage()` (`observability/api/event/AiServiceStartedEvent.java:26`),
`AiServiceResponseReceivedEvent.response()` (`.../AiServiceResponseReceivedEvent.java:27`) and
`InvocationContext.chatMemoryId()` (`invocation/InvocationContext.java:76`) on every line from
1.17.2; 1.23.0 adds `AiServiceInvocationSummaryListener`
(`observability/api/listener/AiServiceInvocationSummaryListener.java:10`), one callback per
invocation whose `events()` (`.../AiServiceInvocationSummaryEvent.java:62`) holds every event in
order, including tool executions and the injected retrieval contents. Dispatch is synchronous and a
listener exception is caught and logged (`observability/api/DefaultAiServiceListenerRegistrar.java:220-230`),
so an observer cannot fail the turn but must hand blocking work to its own executor. Limits: the
listener exists only for `AiServices` (a bare `ChatModel` with a `ChatModelListener` sees no memory
id), and `AiServiceCompletedEvent.result()` is the method's return value as `Object`, so the
assistant text should come from the `ChatResponse`. Recommendation: #45 makes an invocation
observer the primary path into working memory and admission (summary listener on 1.23+, the
started/response/completed events below it) and keeps `MemoryChatMemoryStore` as an optional store
for applications that want the window to live here — the same layering the Spring AI adapter took.
The redesign itself is #45 and is not done here.

## LangChain4j invocation capture — read 2026-11-03 (#45)

**Decision.** Observe, do not own. `ConversationCaptureListener` (memory-langchain4j) is the write
path from a LangChain4j AI Service into working memory, in the same layer as the Spring AI
adapter's `ConversationCaptureAdvisor`; `MemoryChatMemoryStore` stays as an optional history store
and its javadoc says not to combine the two on one session (it replaces the session with the
framework's window on every update). Implemented against `langchain4j-core` and `langchain4j`
1.23.0 (baseline) and 1.17.2 (oldest supported line), the same Maven Central sources jars as #42.
A `ChatModelListener` was the alternative the issue named; it was not taken, because a bare
`ChatModel` call carries no memory id and the AI Service listeners do (see #42's section).

**What was read, and what the code relies on.** Line numbers are 1.23.0 unless marked 1.17.2.

- *Registration.* `AiServices.registerListeners(Collection<? extends AiServiceListener<?>>)`
  (`langchain4j: service/AiServices.java:978`; 1.17.2 `:904`). The listener exposes
  `listeners()` for exactly that call.
- *The user's turn.* The started event carries the message the method and its template produced,
  before retrieval augmentation: `originalUserMessage` is prepared at
  `service/DefaultAiServices.java:343-347` and fired at `:408-412`, and augmentation runs later
  (`:736-751`). 1.17.2 is the same shape: fired at `:209-213`, augmented at `:215-227`. So recalled
  memories injected by `MemoryContentRetriever` are never captured as the user's words; a test
  asserts it on both lines.
- *The answer.* One `AiServiceResponseReceivedEvent` per model call, including each call of the
  tool loop (`DefaultAiServices.java:824`, `service/tool/ToolService.java:1806`; 1.17.2
  `DefaultAiServices.java:335`, `tool/ToolService.java:831`). The answer is the last response whose
  `AiMessage` requests no tools (`data/message/AiMessage.java:165`; 1.17.2 `:149`) and has text.
- *The conversation.* `InvocationContext.chatMemoryId()` (`invocation/InvocationContext.java:76`;
  1.17.2 `:60`); without `@MemoryId` it is `ChatMemoryService.DEFAULT` = `"default"`
  (`service/memory/ChatMemoryService.java:15`, assigned at 1.17.2 `DefaultAiServices.java:154`),
  the same default the Spring AI adapter uses. Mapping reuses `MemoryChatMemoryStore`'s
  `ConversationScope` and `defaultScopes`. `@MemoryId` needs a `ChatMemoryProvider` on the service
  (`service/AiServiceValidation.java:106`), so an application with many conversations has a
  history layer of its own by construction.
- *Two modes.* On 1.23.0, one `AiServiceInvocationSummaryListener`: the summary event fires once
  after the completed, error or cancelled event and lists every event of the invocation in order
  (`observability/api/event/AiServiceInvocationSummaryEvent.java:11-24,55-62`), and the registrar
  collects events only while such a listener is registered
  (`observability/api/DefaultAiServiceListenerRegistrar.java:134-139`). The interface does not exist
  in 1.17.2 and the class must compile there, so the listener is built with `java.lang.reflect.Proxy`
  over the interface found by name. On 1.17.2 (and on request on 1.23.0, `Mode.PER_EVENT`), four
  listeners: started records the user's turn, response-received holds the final answer by
  `invocationId()` (`InvocationContext.java:31`; 1.17.2 `:27`), completed records it, error drops it
  (1.17.2 fires error at `DefaultAiServices.java:164` and completed at `:453`). `mode()` reports
  which ran; asking for the summary mode where it is absent throws.
- *Not blocking, not throwing.* Listeners run synchronously on the invocation's thread and an
  exception is logged and swallowed unless `shouldThrowExceptionOnEventError` is set, in which case
  it is rethrown into the call (`DefaultAiServiceListenerRegistrar.java:214-235`). The listener
  therefore resolves the scope and stamps the time on that thread, hands the write to an executor
  (a virtual thread per write by default, `VirtualThreads`), chains writes per session so turns
  land in order, and counts every failure in `failures()` instead of throwing.
- *Recall placement.* Owned by LangChain4j, not this library: the default content injector appends
  retrieved content to the user message after the user's text
  (`rag/content/injector/DefaultContentInjector.java:47-52`; 1.17.2 `:51`) and leaves the system
  message alone. The test asserts the system prompt stays first and unchanged and the user's words
  lead the augmented message.

**Parity with the Spring AI adapter, and the differences.** Same: user turn and assistant turn
as text, tool-loop intermediates not kept, the user's turn kept when the model fails and no
assistant turn then, `tenant/subject/session` ids or a configured tenant and subject, `"default"`
without an id, nothing changed in the request, promotion left an explicit act
(`extractAndStage`/`promote`), and writes through `WorkingMemorySessions.append` so a
`WorkingMemoryListener` sees each turn. The Spring advisor wrote with `get`/`save`, which skipped
that listener; it now uses `append` too, and both adapter tests assert the same boundary lines for
the same exchange. Different, by framework: (1) the LangChain4j write is asynchronous and the
advisor's is synchronous; `idle()` is the way to wait. (2) In summary mode both turns are written
once the invocation ends, stamped with that instant; the advisor writes the user's turn before the
model call. A process that dies mid-call keeps the user's turn on Spring AI, and in per-event mode
once its hand-off has run, but not in summary mode. (3) The listener never throws; the advisor propagates a failed write into the
call. (4) No `order`: LangChain4j listeners have none (the registrar keeps a set in registration
order). (5) Recall framing: the Spring recall advisor writes its own system block labelled as
recalled context; under LangChain4j the injector's template frames it, and an application that
wants the same framing configures the injector's prompt template. (6) Only `AiServices`: a bare
`ChatModel` call fires none of these events. (7) No auto-configuration: there is no LangChain4j
counterpart to `MemoryAutoConfiguration` here (a Quarkus or Spring Boot starter would be its own
module).

**Per-event mode's held answers.** An answer is held from its response event until the invocation
completes or fails. 1.17.2 fires one of those on each path read above; an integration that fires
neither, or a cancelled invocation when per-event mode is forced on 1.23.0 (it fires
`AiServiceCancelledEvent`, which the per-event listeners do not observe so that they compile on
1.17.2), leaves one small entry behind per invocation. Summary mode holds nothing.

## Memory portability under model upgrade — read 2026-09-07

Goyal & Ray, *Does Your Agent's Memory Survive a Model Upgrade? A Controlled Study of Memory
Portability*, arXiv 2609.05339v1, 4 Sep 2026. Read for architecture, not ported.

Four formats under one migration: LC-RAW, RAG, NOTES, KG-fixed (S-P-O claims, fixed schema).
KG-fixed changes +0.0004 ± 0.0020 after a writer swap; NOTES shifts +9.91 / −13.28 by direction;
a 50/50 mixed embedding index recovers 4.96 of an 11.90-point full-re-embedding gain. Store-only
repair of NOTES reaches 90% in 0 of 48 histories; raw-retained repair succeeds in 34 of 48.
Rebuilding KG-fixed into the shared schema recovers 91–96 of 96 at near-zero cost. Loss is upstream
of the reader: ~80% of the NOTES deficit is the writing stage, ~81% of the RAG deficit is retrieval.

Their KG-fixed uses a schema **shared by every model**; ours mints predicates per document, which is
the fragility measured on 2026-09-07 (3/6 supersession). Their portability result may depend on the
fixed schema, so it corroborates our claim architecture and simultaneously warns about our dynamic
vocabulary. Recorded as a prediction we have not tested.
