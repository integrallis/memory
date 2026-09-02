# Porting ledger

Every behaviour reimplemented from the reference system traces here to the base file that was
**directly inspected** — not summarized, not recalled. The base is
`projects/memory-research/base/redis-spring-ai-memory-server` (private, never released), used as a
behavioural reference under clean-room discipline: its code is read to learn what the behaviour
is, and re-expressed, never lifted.

The rule this ledger enforces: **a survey or summary is a lead, not a source.** A behaviour lands
here only once the base file itself has been read in-session, with the line references recorded.
The two divergences below were found precisely by upgrading from summary to source — the summary
was accurate, and the port still drifted.

| ported behaviour | our code | base source inspected | verified |
|---|---|---|---|
| Working-memory shape: messages, summary slot, staged area, data map | `WorkingMemory` | `model/WorkingMemory.java` (maxTokens=8000 line 59; ttlSeconds=3600 line 72) | 2026-09-03 |
| Message persisted-at mark, unpersisted view | `MemoryMessage` | `model/WorkingMemory.java` / `MemoryMessage` (`persistedAt`, `getUnpersistedMessages()`) | 2026-09-03 |
| Promotion categorization: explicit type → eventDate → `memoryCategory` hint → semantic | `WorkingMemorySessions.categorize` | `service/impl/RedisMemoryPromotionService.java:116–141` | 2026-09-03 |
| Hint restricted to promotion targets {episodic, semantic} | same | `RedisMemoryPromotionService.java:40` (`SUPPORTED_TYPES`) | 2026-09-03 — **divergence found and fixed**: first port accepted any known type |
| Extraction grounding: pronouns→names, app user always "User", relative→absolute dates, spatial and definite references, empty for trivial content | `GroundedExtractor` prompt | `src/main/resources/prompts/memory-extraction.st` (rules 1–4, read in full) | 2026-09-03 |
| Never store the application user's given name | same | `memory-extraction.st` rule 1, "My name is Alice…" example | 2026-09-03 — **divergence found and fixed**: rule missing from first draft |
| Episodic lifecycle: TTL 7d default / 30d max, +6h extend-on-access, pinned bypasses TTL; decay half-life 24h, min importance 0.1, max 1000, DECAY_SCORE eviction | pending (M3 `MemoryTypeSpec`) | `module/impl/EpisodicMemoryModule.java:49–92` | 2026-09-03 (read; not yet ported) |
| Workflow lifecycle: TTL 90d/365d, +7d extension, LRU eviction | pending (M3) | `module/impl/WorkflowMemoryModule.java:53–92` | 2026-09-03 (read; not yet ported) |
| TTLPolicy shape: defaultTTL, maxTTL, extendOnAccess, extensionAmount, pinnedBypassTTL | pending (M3) | `module/config/TTLPolicy.java:18–30` | 2026-09-03 (read; not yet ported) |
| ForgettingPolicy shape: enabled, evictionStrategy, decayEnabled, decayHalfLife, minImportanceThreshold, maxMemories, compactionEnabled | pending (M3) | `module/config/ForgettingPolicy.java:18–36` | 2026-09-03 (read; not yet ported) |
| Workbench scenarios: knowledge-sharing and tdd-policy actors, store texts, ask steps | `demos/WorkbenchScenarios` | `demos/agentic-memory-workbench/.../PredefinedScenarios.java:39–169` and the tdd cascade builder, read directly | 2026-09-03 |

## Deliberate improvements over the base (not divergences)

Recorded so an auditor can tell drift from decision:

- **Promotion routes through admission** (dedup + contradiction), where the base blind-stores
  (`RedisMemoryPromotionService.promoteMemory` writes directly). The base's own dedup exists but is
  not in its promotion path.
- **Line-oriented extraction output** where the base uses JSON via Spring AI structured output —
  ours parses without a serialization dependency and degrades per-line; the *content* rules are the
  base's.
- **Extractor not invoked when nothing is unconsumed** — the base has no automatic trigger at all
  (its `debounceSeconds` config exists but nothing schedules it), so this path is ours.

## Framework support policy (adopted from vectors/models, verified in their sources 2026-09-03)

One artifact per framework across supported lines — Spring AI 1.1.x + 2.0.x, LangChain4j 1.x
(0.x out of scope). Framework deps are `compileOnly`; the application's BOM owns versions; the
published POM must never contain `org.springframework.*` or `dev.langchain4j` groupIds (models
enforces this with a POM check at publish — to be copied when publishing lands). Compatibility is
proven by a framework-compat CI matrix (`-PspringAiVersion` / `-Plangchain4jVersion` overrides,
`--write-locks`), not claimed from baselines. Known cross-version traps recorded in the models and
vectors sources: Spring AI 2.0 removed provider-owned tool execution (reflection guard), 1.0 lacks
`EmbeddingOptions.builder()`, Boot 3→4 moved actuator auto-config packages, 2.0 pairs with
Jackson 3 + newer Micrometer. Our adapters will be the family's first `ChatMemory`/`Advisor`
implementations — neither vectors nor models ships one.

## Still to verify against source (leads from the survey, not yet inspected)

- Per-type search behaviour and `typeAwareScoring` weights (`module/search/SearchRequest.java`)
- Compaction and maintenance semantics (`RedisMemoryCompactionService`, `MemoryMaintenanceService`)
- The security SPI shapes (`security/spi/*`) — ours were designed independently; a comparison pass
  is owed before claiming coverage of the base's surface
- REST DTO field semantics for M5 (`controller/dto/SearchRequest.java`)
