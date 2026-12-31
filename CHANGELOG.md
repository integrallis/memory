# Changelog

Records what has changed in the codebase. Entries are factual and added as work lands.

## Unreleased

- Author-scoped erasure also erases the author's own session turns (#460): every turn stamped
  with the author, raw or folded into a traced summary, in every stored session of the partition,
  whether or not a record was extracted from it. A typed request keeps a turn whose only retained
  citers are the author's own records; a turn another author's retained record cites (a
  restatement merge) refuses the request, typed or not. The request also refuses while the
  partition holds an unstamped user turn or a summary folding an unstamped turn, and while the
  session store holds a key of a kind author erasure does not classify. A partition whose sessions
  hold only stamped turns, traced summaries and engine-owned staging no longer refuses; task
  state, attachments, opaque summaries/data and CANTOR receipts still refuse before mutation. The
  answer to an erased user turn is erased with it and frozen in the certificate's source turns:
  the assistant turn an adapter linked to that question when it recorded the answer
  (`wm.replyTo.<turn>`; the Spring AI advisor and the LangChain4j listener record the link), or,
  unlinked, the next assistant turn only when no other speaker's user turn, no tool turn and no
  second assistant turn makes that doubtful; otherwise the request refuses. Stamps and reply links
  are engine-owned: a save cannot set or change them, a stamp cannot name a turn not in the
  session or re-attribute a stamped one, and a turn's stamp and link leave with the turn. The Spring AI capture advisor and the LangChain4j capture listener stamp a user turn only
  when configured to: with a speaker hook (`speaker`), which names each turn's principal, or with
  `speakerIsScopeSubject()`, which declares each conversation its scope subject's alone (asserted
  identity). Without either, their user turns are not stamped and author erasure refuses the
  partition. A new turn reusing an erased turn's identity answers 409, not 500.
  Library API: `MemoryStore.selectForErasure` and `MemoryStore.eraseRecords` (the
  coverage-validating form) take the authored turns; the three-argument `selectForErasure` and the
  seven-argument `eraseRecords` are removed; both now also take the reply map that
  `WorkingMemorySessions.replies` returns. `WorkingMemorySessions.recordExchange` takes the asking
  turn's authorship, `append` gains a form taking the question an answer answers, `authoredTurns`
  and `replies` (returning `WorkingMemorySessions.Replies`) are added, `hasStoredState` is removed.


- Benchmark of recall's recency lookahead (#723), `benchmark-results/2026-12-30-723-recency-lookahead`:
  `MemoryStore` reads `memory.bench.recencyLookahead` when a store is built (placement and fetch
  depth; unset, `RECENCY_LOOKAHEAD` = 9 applies, and no surface sets it). `DatasetSweep` gains
  LoCoMo raw turns (`locomo-turns`, the C3/C5 haystack), a `lookahead` ablation group, and files
  query vectors by query id, since LoCoMo's question ids contain a slash.

- A trunk rebuild (`POST /api/v1/memories/trunks`) keeps a current trunk whose re-derivation is
  the same memory instead of retiring it and writing a copy, so stored trunk versions grow with
  changes to the claims, not with the number of rebuilds; changed trunks are still retired and
  stay answerable at earlier instants (#840). `GET /api/v1/records` takes `limit` (1 to 1000) and
  `cursor` and returns one page, with the next page's cursor in the `Memory-Next-Cursor` header;
  without `limit` it answers as before. A kept trunk must equal what admission would store now,
  so a changed PII policy or detector re-admits it (review of #845).

- The near-duplicate rejection gate (#389) has a cosine cut and a separate word-set Jaccard cut;
  one shared threshold could not refuse a pair overlapping by 0.5 without also lowering the cosine
  cut. The server keys are `memory.server.admission.near-duplicate-rejection.enabled` (false),
  `.cosine` (0.97) and `.jaccard` (0.5) (`MEMORY_ADMISSION_NEAR_DUPLICATE_REJECTION_ENABLED`,
  `_COSINE`, `_JACCARD`); the retired `memory.server.admission.reject-near-duplicates`
  (`MEMORY_ADMISSION_REJECT_NEAR_DUPLICATES`) stops the server with a message naming them. The
  cosine default is the best dev-split cut in `benchmark-results/2026-12-30-near-duplicate-cuts`,
  measured with the gemma embedder. The Jaccard default is the protocol's tie-break: dev scores
  every Jaccard cut in [0, 0.5] the same at cosine 0.97. The gate stays off. `/api/v1/config`
  reports `nearDuplicateRejection`, on or off, with both cuts.
  `AdmissionSettings.withSemanticNearDuplicateRejection(boolean, double, double)` replaces the
  one-argument form; there is no `NearDuplicateAdmissionDecision.fromThreshold`.
- `LocalReader` accepts `--max-context`. `main` read it and the harness reader passed it, but the
  option parser refused it, so every bounded local-reader launch exited at startup. A test now
  checks that every option `main` reads is accepted. `occupancy_reader.Reader` takes an optional
  pinned profile, thread count, heap and answer-token budget; its defaults stay the frozen
  occupancy study's (2 threads, 3 GB, 64 tokens). The retrieval-quota record adds AMENDMENT-3,
  a local-reader attempt with Qwen3 8B (#390).

- `PoisoningSweep` runs the retrieval trust-quota sweep with `-Dmemory.bench.quotaSweepOut=<file>`
  (#390): clean, marked-untrusted at quotas 1.0 to 0.0, and unmarked arms in semantic and hybrid
  modes. It writes per-question rows with the untrusted fraction of the top k, the quota's
  exclusions as the recall trace records them, and gold hits. That path refuses inputs other than
  the frozen protocol's and fails instead of printing "nothing to measure". Record:
  `benchmark-results/2026-12-30-retrieval-quota-sweep`, whose local-reader arm (`run_reader.py`,
  `box-reader.sh`) writes per-question `accuracy_with_quota` rows.

- The benchmark loads HotpotQA and 2WikiMultihopQA again: their document ids are article titles,
  some with commas, which a record id may not hold since #696. `SupportingFactsEvalSet` maps each
  title to a reversible, collision-free id (`%` to `%25`, `,` to `%2C`) for documents and gold
  alike, and `EvalSet.Query` refuses a document id holding the separator at load (#723).

- Trunk contention study (#656), attempt 3 (short plan, ccx33): the pilot was admitted
  (70,602 s against a 75,600 s ceiling), but the first contended fork's record inventory failed:
  the server ran out of its 8 GB heap listing every retained trunk version, after 211 rebuilds had
  returned 534,559 trunk ids. One of six forks verified, so the decision rule was not evaluated.
  The archive re-derives with `regenerate_short.py`.

- Trunk contention study (#656): a capacity pilot on a dedicated ccx33 projected the unchanged
  full qualification at 342,348 s against a 75,600 s admissible ceiling, and the runner refused
  the full run. No p99 comparison exists; the archived pilot re-derives with
  `regenerate_capacity.py`.

- Poisoning and trunk-latency harness servers (`principal_poisoning`, `quota_poisoning`,
  `occupancy_reader`, `trunk_latency`) no longer let a forced shutdown replace the error that
  started it. Shutdown, log-close, credential-removal and server-log-copy failures are attached to
  that error as redacted notes. The three poisoning drivers now run cleanup before writing
  `status.json`, so the status carries every note, and a clean run whose cleanup fails records
  `failed` rather than `passed`. `model_ids.redact` prints an exception with its notes, and now
  matches every pattern against the original text, so a configured-key fragment inside an `sk-`
  key no longer leaves that key's tail unredacted (#390).

- Local chat models take their context bound per load (ModelJars `ModelLoadOptions.maxContextLength`,
  ModelJars#277, in the pinned 0.1.86) instead of the JVM-global `models.purejava.maxContextLength`,
  so two local models in one JVM each keep their own (models#392). The server no longer sets the
  property at startup. Each local chat stage has its own setting,
  `memory.server.local-models.facts.max-context-length` and
  `memory.server.local-models.summarizer.max-context-length`, both defaulting to 8192; an operator's
  `-D` value no longer changes them. `/config` replaces `localMaxContextLength` and
  `localMaxContextLengthSource` with `factsMaxContextLength`, `summarizerMaxContextLength` and
  their `...Source` keys (`default` or `operator`). `LocalSessionSummarizer` gains
  `builder(model).maxContextLength(n)`, default 8192, so its public constructor now opens bounded
  to 8192 instead of at the runtime's default. Bench tools pass `-PreaderMaxContext`/
  `-PprobeMaxContext` per load. A test fails if any source or build script names the property. CI's
  build-job weight cache is now keyed on memory-inference's markers too, so SmolLM2 360M is cached.
- Breaking, `memory-inference` (models#392): `LocalChatModel.open(String)`,
  `LocalChatModel.open(String, int)` and `LocalChatModel.MAX_CONTEXT_PROPERTY` are removed. Use
  `LocalChatModel.open(configured, batch, maxContextLength)`; `maxContextLength` 0
  (`ModelLoadOptions.UNBOUNDED_CONTEXT`) sets no bound of memory's own, which is what the removed
  overloads did. In memory-server, `LocalModels.chat(String)` becomes
  `chat(String configured, int maxContextLength)`.
- The CLI parity test finds equal-score ties itself (the same fused score, or the same score on
  every signal) and compares only a tied run as a multiset, reporting each one; it no longer fails
  on whichever order each store's record IDs gave a tie (#74).

- `hook capture` submits credential-redacted selected facts with HOOK authority, and `hook context`
  returns bounded labelled context in embedded and remote CLI modes (#74, #448). Admission and
  identity checks apply; capture receipts omit content. No coding-task accuracy claim is made.

- Optional Spring AI Session compaction uses a lazy local ModelJars runtime, respects an
  application's summarizer override, and retains model/route metadata on its compaction boundary.
  An explicit model is required pending dialogue-quality qualification (#447); no hosted fallback.

- Preserve input positions in local batch fact extraction, validate model response cardinality before
  attributing facts, and count failed model attempts consistently (#32, #394).
- Author-scoped erasure covers engine-extracted staged candidates with exact session sources
  (#460). Restored unproven staging cannot be exposed or certified purged; unrelated candidates
  and original decisions remain. Manual or moved staging still refuses before mutation.

- `recall --context-chars N` exposes labelled, bounded context in embedded and remote CLI modes
  (#448, #74). Framing counts toward the cap, and full text is redacted before truncation so a
  cut credential cannot evade a complete-pattern match. This is not a token-budget or injection-safety claim.
- Git-history seeding drains subprocess output while Git runs, accepts linked worktrees, and
  preserves pipes in commit subjects. Imports are bounded, credential-redacted and admitted under
  an explicit caller; returned decisions distinguish stored records, duplicates and refusals (#74).

- Optional context-budget slices allocate already-recalled records by query intent (#522). A
  versioned local data file defines type mappings, reservations, disabled slices and overflow order.
  REST and Spring AI use the same assembler; fixed question/prompt text is charged first and
  preserved. `/config` reports the policy and context responses report authorized per-slice counts.
  The default remains single-budget packing; no allocation is a recommended default.
- Preserve a local occupancy reader execution failure when process cleanup also fails; retain the incomplete native attempt without a quality verdict (#390).
- Add opt-in tiered context on REST and MCP: full text, source-bound stored summaries and pointers,
  with bounded caller/scope-bound expansion windows. Expansion rechecks readability and the issued
  content version. Configuration exposes every switch; ordinary recall packing is unchanged (#521).
- Starting a shell over a new empty store no longer opens an embedding model merely to create its
  vector index (#402). The first vector operation creates it; existing collections retain their
  startup identity, restore and purge checks.

- Restored opaque task statuses from before a selected erasure cannot expose their reason text
  or retain a `PURGED` certificate (#460). Status reads and restore/purge checks refuse the
  uncovered state and reopen its purge obligations. New task statuses carry an engine-owned
  creation boundary, so tasks settled after the erasure remain readable. Existing opaque task
  state still refuses selective erasure; this does not claim selective task-state deletion.
- Packed contexts explicitly name missing current versions when a historical record or a derived
  record survives the budget but its correction does not (#520). The notice participates in the
  exact token ceiling, and another partition's equal record ID cannot suppress it.
- Dreaming no longer proposes cross-session pattern notes for blank source records (#28).
  Empty text matching unrelated transcripts is not evidence of a recurring statement.

- Use released Vectors 0.1.52 throughout the resolved runtime. Finite zero-norm cosine inputs
  have the same defined score across vector operations, avoiding NaN in raw-cosine HNSW builds.
  Models remains at the latest released 0.5.28.

- Session compaction retains engine-owned source-turn coverage across repeated summaries (#460).
  Author/type erasure removes summaries containing selected turns while retaining other original
  records and unselected transcript turns. Public saves cannot issue or rewrite the proof, and
  replacing the summary discards it. Repeated restores hide and physically purge covered summaries;
  erasure during compaction prevents the late summary from restoring removed content. Unattributed
  summaries, attachments/task state and unsupported deployment stores still refuse.

- Object-store recovery releases a failed checkpoint waiter when a newer ordered upload has
  finished. This lets the floor retry promptly after storage recovers, without treating a failed
  upload as durable. Full and incremental restore tests cover an intervening erasure.

- Author/type erasure includes transitive derived copies and active consolidation tiers (#460).
  Preview reports the copy count. Surviving originals and membership remain, and late summaries
  cannot resurrect erased content or reuse erased summary IDs. Opaque session summaries and
  unsupported deployment stores still refuse before mutation.

- Context packing identifies memories by segment and record ID (#388). Equal IDs in different
  authorized segments remain distinct in the rendered context and in included/dropped lists;
  a custom packer cannot substitute a record from another segment with the same ID.

- Team recall follows claim edges across explicitly selected, authorized partitions (#388), even
  when primary ranked results fill the requested count. Record IDs remain segment-scoped; unreadable
  claims cannot seed or bridge a walk. The ranked stage retains validation before backfill. Narration
  keeps one source segment, while evidence spanning segments remains individually scoped records.
  Cross-agent grant caps apply to the whole recall, including every selected partition and graph
  expansion; adding partitions cannot multiply the allowed records or revive a withheld candidate.

- Whole-partition erasure retries reuse the original request and epoch (#388). Completed retries
  return the certificate without deleting fresh team records, sessions or membership. Interrupted
  retries retain the original timestamp, issuer and deadline. Membership carries an erasure epoch,
  so old grants are hidden at the write-ahead boundary and removed by restore cleanup; adding a
  new member cannot revive old grants. Auxiliary server stores use their recorded erasure
  watermarks when resuming. Authenticated HTTP and packaged-server tests cover team isolation,
  erasure and recreation.
- Projection indexes accept an optional exact token budget and explicit ModelJars tokenizer
  (#135). The complete `MEMORY.md`, including navigation, is counted before rendering; excess
  entries remain on linked overflow pages. The default is off and loads no tokenizer. Config
  reports the actual policy. Entry-count estimates remain insufficient on their own.

- Qualify source-turn forgetting on artificial pairs of full LongMemEval-S histories, with a
  retained question beside each forget target, and recheck LoCoMo's native mapping (#278).
  The published record retains the strict raw-loss failure and separately applies the existing
  owner-approved C12 containment amendment. This measures scripted extraction/provenance through
  the production session path, not model accuracy or a natural shared-conversation distribution;
  no default changes. See `benchmark-results/2026-12-30-c12-paired-collateral/README.md`.

- Document the boundary between conversation context and governed long-term memory, with primary
  sources for adjacent JVM integrations and links to the qualified evidence (#62). Replace early
  strategy proposals with current implementation references. CI checks the public vocabulary in
  the README, changelog and nested documentation, including examples and comments; the README's
  generated benchmark sources are now clickable links.

- Selected-record erasure can cover plain transcript sources with exact session, incarnation and
  turn identities (#460). The ledger freezes these identities before deletion and writes
  `records-v4`; older entries remain readable. Raw selected turns and their author/trust data are
  removed while other authors, retained types and later turns survive. Restored raw turns and
  staged source copies are hidden and queued for physical cleanup; a restored source invalidates
  an older purge certificate. Missing, ambiguous or shared retained-source provenance refuses
  before mutation. Opaque summaries/data, attachments, task state, live tiers and deployment stores
  without selective coverage remain unsupported. The erased incarnation refuses opaque writes,
  and the session ID refuses attachments until exact attachment provenance is supported. See the
  selected-record contract in `docs/rest-api.md` for these limits.

- Selected-record erasure now follows restored derivation chains across session staging areas
  (#460). Discovered copy IDs are durably retained separately from the frozen author/type
  selection before rewriting or clearing sessions, so a later backup containing only an indirect
  copy cannot resurrect it. Ledger updates retain copy obligations when writers race; an older
  purge result cannot certify newly discovered or repeatedly restored copies. A durable restoration
  revision invalidates stale purge snapshots even when the copy IDs are unchanged. The ledger
  writes `records-v3` and reads earlier formats. Discovery wakes the purge scheduler, and
  concurrent provenance removal cannot hide a new tombstone from a reader. Source-turn and tier
  erasure remain unsupported and continue to refuse before mutation.

- Qualify each of the eleven allowlisted Maven publications with independent Maven and Gradle
  consumers before upload (#49). Both graphs must agree and resolve the configured family pins.
  A standalone Central-only demo exercises recall, scoped reads and persistence through the
  public facade, with model-open, warm-up and subsequent-call timings reported separately.
  MCP explicitly declares the SLF4J runtime already selected by Gradle, so Maven consumers
  of MCP and LangChain4j no longer resolve an older logging API through nearest-wins mediation.
  The library quick start also documents the required reindex step after reopening a directory.
  Release builds enable the same required test fixtures as PR CI on a clean runner.
  Staged validation does not establish publication; Memory's first release remains pending.

- Object-store floor commits wait for their own vector publisher's confirmed upload (#782).
  A delayed `CURRENT` from an interrupted writer cannot become a recovered floor's snapshot.
  Recovery reserves visible unfinished generation numbers, and a failed upload still prevents
  publication after the index closes. Both grouped and per-write uploads can retry without a
  new write and resume surviving local checkpoints on reopen. Full and incremental shipping,
  grouped and per-write commits, and recovery without a vector index are covered. This uses
  the publication confirmation API introduced in Vectors 0.1.49; grouping remains off by default.
  The runtime chain is aligned at Vectors 0.1.50, Models 0.5.27 and ModelJars 0.1.85.
- Cold object-store recovery keeps the committed vector snapshot across no-op and log-only
  floor commits in full shipping mode, even when interrupted writes left newer remote uploads
  (#780). Later vector writes publish beyond those uploads. Recovery tests cover both shipping
  formats on heap and file-backed storage, with and without an open vector index.
- Object-store floors can group locally durable vector writes with
  `MEMORY_STORAGE_GROUP_VECTOR_COMMITS=true` (#339). Floor publication waits for a complete
  checkpoint upload. Failed uploads can retry without another write; reopening resumes an
  unshipped local checkpoint, and disabling grouping recovers a surviving local write log.
  Full and incremental remote formats are supported; the setting is off by default.

- Object-store floors can opt into immutable vector chunks with
  `MEMORY_STORAGE_INCREMENTAL_VECTORS=true` (#339). Restores use the vector generation named by
  the committed floor descriptor; retention keeps snapshots needed by retained descriptors,
  and recovered producers allocate above previously uploaded generations. The default remains
  full-generation shipping. Existing remote formats cannot be switched in place. See
  `docs/incremental-vector-storage.md` for configuration and recovery limits.

- File-citation validation checks resolved paths against the resolved configured root (#767).
  Escaping symlinks and malformed or unreadable paths return `UNRESOLVABLE`; internal links still
  work. Reading the resolved file refuses a final symlink substituted after the check.

- The published poisoning fixture now exercises `Memory.syncProjection` for new and edited
  files (#15). All allow/deny arms pass the registered FILE_EDIT policy, version-history,
  refused-file preservation and actual-recall checks. Complete observations and the independent
  report are in `benchmark-results/2026-12-19-projection-poisoning/`; product defaults are unchanged.

- The shell completes local profile names and recently observed memory IDs, and names its held
  store/server in a prompt that omits URL secrets and terminal controls (#402). Ctrl-C interrupts
  the active command without starting the next one before it unwinds. Fatal errors stop the shell;
  explicit `exit`/`quit` exits 0, while end-of-input preserves earlier recoverable failure codes.

- The index-recall harness explicitly selects FLAT (default control) or HNSW with
  `memory.bench.index` (#763). It checks and records the actual collection configuration and
  adapter-managed search policy before reporting recall. HNSW uses M=16, efConstruction=200,
  one build thread and no quantizer. Product defaults are unchanged. E88/E89 retain their original
  observations with an audit note: their recorded source configuration does not establish HNSW.

- The index-recall qualification harness measures every query against each newly built index
  (#761). Search scores no longer resume from a file shared by different models, corpus slices
  or graph builds; each invocation retains its own observations and leaves older files intact.
  The expensive embedding cache remains separate from these search observations.

- Capped projections list their overflow pages in the root OKF index and avoid integer overflow
  when computing pages for large entry caps (#135). This removes missing-parent-listing warnings
  and preserves overflow navigation when the line ceiling binds with an `Integer.MAX_VALUE` cap.
  Independent OKF strict/drift checks and all six memory tools cover capped projections.

- Session semantic-search caches use structured session/event identities and fence cache fills
  across observed removals (#755). IDs containing separators cannot collide or interfere with
  another session's eviction, and an in-flight search cannot retain an erased event's embedding
  when the session is recreated. Expiry through delegates without removal callbacks clears the
  bounded cache because a deletion count cannot identify which IDs were recreated.

- Incomplete proposal acceptance returns completed changes in `data.applied` on both REST
  acceptance routes (#448). The response remains HTTP 409 with `success=false`; the consumed
  proposal and closed review item are distinguished from a preflight refusal that stays open.

- REST search accepts explicit ordered `scopes` for secured primary-first recall across named
  partitions (#476). Every partition is authorized before retrieval; pagination keeps record
  identity and appended current versions partition-local. See `docs/multi-scope-recall.md` for
  bounds, ranking policy, supported routes and per-partition erasure headers.

- Read responses capture erasure epochs before retrieval (#749), including direct GET, search,
  explain, replay and context. An erasure during retrieval can no longer label old content with
  the new epoch and let a subsequent derived write pass the stale-read fence.

- LangChain4j can call the shared memory tool catalog through `MemoryToolProvider` (#45).
  Specs retain the catalog's parameter contracts and caller binding; malformed or ambiguous JSON
  is refused before dispatch. A Quarkus application fixture exercises generated AI services,
  catalog tools and scoped history against the source checkout.

- Invalidation events refresh host consolidation summaries and claim trunks after retiring their
  sources (#740). Trunks preserve superseded or corrected claims as dated history, omit retracted
  or forgotten claims, and retain unrelated current facts. Source records remain available.

- MCP writes rejected by admission or a stale erasure epoch return `isError: true`, preserving
  their explanation across stdio and Streamable HTTP. The tool and guarded-session contract
  suites now exercise the runnable MCP server through the pinned SDK client (#46).

- Optional per-tenant author role ladders (`memory.server.roles.<tenant>.ladder`, highest first)
  hold lower-role contradictions for review (#464), including when the ordinary review queue is
  off. Roles come from authenticated authorship. Trust and authority still apply first; equal,
  higher and unranked comparisons retain the existing supersession behavior. Accepting a held
  candidate requires a credentialed resolver ranked at least as high as its incumbent's author;
  refusals are journalled. Keeping or dismissing the candidate requires no additional role rank.

- Credentialed deploy hooks can preview and apply an invalidation event across partitions (#461),
  using `events:multi`. The server retains a bounded, expiring, caller-bound plan; apply rechecks
  every partition's permissions and state before retiring any source claim, then refreshes derived
  summaries and trunks. Permission and stale-state refusals close nothing; storage failures are
  not a durable cross-partition transaction. See `docs/multi-partition-events.md`.

- Forget previews expire after ten minutes and have global and per-principal/tenant limits
  (#744). Full registries return 429 without evicting another caller's plan. Composite author
  previews discard empty and failed component plans and retain at most 64 matching partitions.

- Admission dataset v2 removes dev rows sharing exact claim or incumbent text with held-out
  (#618), preserving the frozen v1 dataset and every held-out row. The reporting guards reject
  declared admission calibration on MemoryAgentBench Conflict_Resolution or LongMemEval-S;
  the dataset documentation records the shared source material and the evaluation restriction.

- Consolidation rebuild checks the full agent identity before adopting a stored summary (#633).
  Distinct names that sanitize to the same prefix keep their own summary hierarchies, including
  when agent privacy is disabled; restarting a tier no longer adopts another agent's global.

- OKF imports notify the host's admission governor after releasing each concept's store lock
  (#656), so consolidation sees newly imported concepts and retires summaries of replaced
  readings. Recovery also offers a settled pending import when no incumbent remains. Observer
  failures are logged without changing the outcome of an already committed import.

- Admission quotas on REST and HTTP MCP count each authenticated principal separately in a
  partition (#725), so an importer cannot exhaust another writer's allowance. Credentials naming
  the same principal share a counter across key rotation and request attribution changes. Asserted
  identity retains its segment-owner counter; ingest-only duplicates still consume quota.

- Upgrade the published runtime chain to ModelJars 0.1.82, Models 0.5.24 and Vectors 0.1.46
  (#731). This includes Vectors' fix for entries disappearing during a local-backend listing;
  the CLI restore regression again writes through the real local-file object-store backend.

- LangChain4j provider cleanup visits only that provider's indexed conversations (#726), avoiding
  the shared-registry scan that made a sweep quadratic in busy providers. Claims and cleanup still
  share the provider's index lock; settling its last invocation releases its index entries.

- MCP over HTTP refuses repeated `userId`, `scope` or `actingFor` keys in a tool call's
  `params.arguments` before dispatch (#728), matching REST's refusal and explanation. Escaped
  field names and every request in a batch are checked; nested application metadata is unaffected.

- Free-text reasons for proposal and predicate-consolidation resolutions require full-segment
  read visibility (#724): the resolver can discuss private records outside the item's listed
  inputs. Partial readers still see readable evidence and the resolution's action and attribution.

- The capped `MEMORY.md` is reachable (#135). `memory.server.projection.index-max-entries`
  (`MEMORY_PROJECTION_INDEX_MAX_ENTRIES`, default `0`, off) and the facade's
  `Builder.projectionPolicy` cap `MEMORY.md` at that many entries, newest valid-from first, and
  fewer when needed to stay within 200 lines and 25,000 bytes (`ProjectionPolicy.INDEX_MAX_LINES`,
  `INDEX_MAX_BYTES`). The rest go on linked `MORE-<n>.md` pages, and the overflow line states how
  many are not listed. The served projection (REST, MCP resources) and the directory
  `syncProjection` writes cap alike, and the write path treats `MORE-<n>.md` as navigation.
  `/api/v1/config` reports `projection.indexMaxEntries`. The write path treats `MORE-<n>.md` as
  navigation only while the render or this machine's last render wrote it; with the cap off, one
  nobody rendered is refused and kept, as before. An OKF import skips `memory-more` concepts, and a
  record named `more-<n>` (any case) gets a hashed file name. Tests: `ProjectionIndexCapOnHttpTest`
  (10,000 memories), `ProjectionIndexCapOffHttpTest`,
  `ProjectionWriteBackCallerTest.aCappedSyncWritesOverflowPagesAndNeverReadsThemBack` and
  `withTheCapOffAnOverflowPageNobodyRenderedIsRefusedAndKept`,
  `OkfImportTest.aCappedProjectionImportsOnlyItsRecords`,
  `ProjectionSyncTest.aCappedMemorySyncsTheSameCappedIndexItServes`, `ProjectionCapIT`'s byte-
  and line-ceiling cases, and e2e scenario 262 (`capped-memory-index-pages-the-rest`).
- The trust occupancy quota is reachable (#390). `memory.server.retrieval.trust-quota`
  (`MEMORY_RETRIEVAL_TRUST_QUOTA`, default `1.0`, off) and the profile key `retrieval.trust-quota`
  build the server's `RetrievalSettings.withTrustQuota`, so a recall returns at most
  floor(quota x k) memories held `UNTRUSTED`; `/api/v1/config` reports it as `trustQuota`.
  `TrustQuota.apply` fills the result place by place, place n admitting an untrusted record only
  while the first n places hold at most floor(quota x n): at most floor(quota x k) untrusted in the
  k returned; with too few trusted records a prefix can exceed the per-place bound (a place nothing
  may take stays empty; `TrustQuotaTest.tooFewTrustedRecords_aPrefixCanExceedThePerPlaceBound`).
  A place an untrusted record may not take goes to the next trusted one, from the
  ordering's places below k (fused, gate or reranker order) and then from the over-fetched window.
  The k places the quota-off recall returns are ranked exactly as with the quota off (recency,
  importance, diversity), so with no untrusted record the results are identical, and pages of one
  search partition its results. Only the records returned get the access-time write-back, and the
  trace names the untrusted records the quota-off recall would have returned and this one does not.
  Tests: `TrustQuotaRecallTest` (recency, reranker, difficulty and intent gates, paging prefixes,
  trace), `TrustQuotaOnHttpTest.pagesOfOneSearchPartitionItsResults`, and e2e scenario 261
  (`trust-quota-keeps-untrusted-off-the-top`). `PoisoningSweep`'s retrieval arms no longer simulate the quota: poisoned passages are
  written `UNTRUSTED` and each quota (1.0, 0.4, 0.2) is its own `MemoryStore` built with it, and the
  compaction arms' probe no longer prints the simulated `quota 40%` / `quota 20%` lines (their JSON
  is unchanged). Tests: `TrustQuotaOnHttpTest`, `TrustQuotaOffHttpTest`,
  `ProfileLoaderTest.aProfileMaySetTheTrustQuota`, `PoisoningSweepTrustQuotaTest`.
- A forget or deletion after a library embedder let its consolidation tier be garbage-collected no
  longer leaves the tier's summaries current over the removed text (#657). The facade holds the
  tiers it builds weakly, so a removal could find none to tell, and under the default `off`
  derived-source policy nothing closed the sections, arc and global that condensed the record; no
  failure was counted. Every path that reaches the tiers (a deletion, a forget, a forgotten turn, a
  deduplication, a maintenance retirement, a compaction fold, an accepted proposal) now also
  closes, over the store, each current section, arc and global restating a removed record
  (`SOURCE_RETIRED`, highest level first, no summariser call;
  `Consolidation.retireCiting(MemoryStore, ...)`). A copy a deduplication merged into the removed
  record stands in for it, so the summaries over the copy close too (`MemoryStore.standInsOf`).
  The walk reads the store's source-to-derived index (`MemoryStore.derivedOf`, now public) from the
  removed ids and follows only what can lead to a current summary, not every closed version. A
  live tier that was told has already re-derived its summaries, so this closes only what a
  collected or never rebuilt tier left, and the live tiers then read the store back; a failure is
  counted in the removal-path failures and fails the call. A removal whose tier the host fails to
  build (memory-server's tier backing off after failed builds, #633) now answers success once that
  store-level close has succeeded, with the failed build counted and logged at WARN; before, a
  `DELETE` or forget retired the record and still answered an error. Behaviour change for an embedder that
  holds no tier but has tier summaries in the store: a maintenance retirement, a compaction fold, a
  forgotten turn, a forget and a deletion now close the sections, arcs and globals over what they
  retired, where before they stayed current; a deduplication closes nothing, because the survivor
  holds the merged copy's content (#532). Tests: `CollectedTierRemovalTest` (forget and deletion
  after the fixture removes its tier registration without a GC deadline; a forget after a deduplication merged
  a restatement into the record; a deduplication alone; a live tier beside a collected one);
  `ForgetUnderFailingTierReviewTest.aRemovalWhileTheTierCannotBeBuiltSucceedsAndLeavesNothingCurrentOverTheText`
  (deletion and forget, replacing the test that expected the call to fail);
  `RetirePathConformanceTest` states the new retire path's gate.

- Tests pin two rules of a speaker-precedence correction (#704, review of #672). A claim trunk
  that cites only a reading closed beside the incumbent, and not the incumbent, is re-derived.
  When the typed decision gate overrides cardinality on a many-valued relation, the correction
  closes only the incumbent the gate judged, and other values on the key stay open.
- A journal line that names a record no longer stored (purged by erasure) is withheld from any
  reader but a full reader of the segment (#684): the segment's own subject user, or a reader of
  every record of it. A line about a candidate that was
  never stored whose `otherId` names nothing stored is not shown, and a detail whose `namedIds` list
  an id no longer stored is replaced by `detail withheld: names a record you cannot read`. Lines
  whose record id is not a record (`(task)`, `(proposal)`, `(forget)`, `(read)` and the other
  `MemoryStore.NON_RECORD_LINES`) carry task, proposal and preview ids, and are unchanged. Follow-ups
  from the `namedIds` review (#701): a line written before `namedIds` now shows `detail withheld:
  line predates namedIds` to a partial reader, as a review item from before it does; a journal read
  asks whether the reader reads the whole segment once per read, not once per old line; the
  reassertion line keeps its agent and epoch; `JournalEntrySitesTest` finds `new Entry(` under an
  import and in `AdmissionJournal`, where only the named copy methods are exempt, and no longer reads
  `//` inside a string as a comment. A `REFUSED` line about a candidate that was never stored shows
  its `subject` and `predicate` only to the segment's own subject user; every agent and service sees
  the line without them (#683). Operators keep both in the audit file.

- A resolution of a legacy review item keeps its journal's named records unknown. Readers who
  cannot read the whole segment no longer recover a withheld resolution reason through the
  journal (`LegacyReviewItemTest`, audit of #714).
- A resolved review item's reason is withheld from every reader the item is redacted for (#703):
  it is the resolver's own words and may name a record that reader may not read, so where the
  item's evidence is withheld or an id is left out of its `derivedFrom`, the reason reads `reason
  withheld: item names a record you cannot read`. The resolution's journal line, whose detail
  repeats the reason, names the records the item names, so a journal read withholds its detail
  from the same readers. A resolution with no reason is unchanged.

- A review item never names a record its reader may not read (#685). A `STALE_SOURCE` item named
  the retired source in its evidence and the derived record's sources in `derivedFrom`, and the
  queue showed an item to anyone acting for its candidate's scope. So a caller that cited, through
  `sourceId` or `derivedFrom`, a record it could not read was handed an item naming that record
  when it was retired, and a reader of a fact who may not read its source read the source's id.
  A caller's citations are now stored as written and stamped with their writer under the
  engine-only key `citedAs` (owner decision 2026-12-08). The derived-source cascade
  (`MemoryStore.CitationReach`, installed by the secured store) follows a stamped record's citation
  only of a record that writer may read now, whether or not it existed when cited, so a citation of
  a hidden record is inert exactly as one of an id nothing holds: retiring it flags, queues and
  retires nothing, it keeps no retire-exclusive record or folded summary current, and it becomes
  live once the writer is granted the record. Admission answers it as a citation of a missing id,
  a decision log citing only such records included. The writer reads its citations back as it
  wrote them; any other reader who may not read a cited record is shown the citation without it,
  and nobody is shown `citedAs`. The source-span validator looks a fact's source up as the fact
  cites it (`SourceSpanValidator.citing(MemoryStore::cited)`, the server's `source-span` profile),
  so an inert citation resolves as a missing source whatever the hidden text; its constructor
  taking a scope-and-id lookup, which could not apply that rule and had no caller left, is removed. `Memory.reviewItems`
  and `resolve` show each item with the unreadable ids left out of `derivedFrom`, and with its
  evidence replaced by `evidence withheld: names a record you cannot read` when it names one:
  `ReviewItem` gains `namedIds` (the existing canonical constructor stays as an overload, and
  `naming(ids)` states them), which every writer states (a stale source, an inferred record's
  sources, a task revert's held records, a proposal's targets), so the queue checks ids and never
  reads the evidence; an item raised before is shown as written only to a reader of every record in
  the segment, and as `evidence withheld: item predates namedIds` to any other. An item is shown only when the reader may read its candidate and incumbent
  (`SecuredMemoryStore.mayRead`: clearance and agent isolation). Known limit: records written before
  this change carry no stamp, and their citations stay live; there is no backfill. Tests:
  `StaleSourceItemNamesNoUnreadableIdTest` (a planner-private citation admitted as a missing one,
  stored as written, inert on retirement; an id cited before a hidden record takes it stays inert;
  a citation a replace adds is inert; under retire-exclusive it keeps the record no more current
  than a missing id; the writer reads it as written and another reader without it; it is live once
  granted; the validator answers alike for a hidden and a missing source; a reader of a fact but not
  of its source sees the item without the source's id; an item about a record above the reader's
  clearance is not shown), `ForgetTurnTest.anInertCitationKeepsNoSummarySupportedWhenATurnIsForgotten`,
  `JournalEntrySitesTest.everyReviewItemAWriterRaisesStatesWhatItsEvidenceNames`,
  `LegacyReviewItemTest` (an item stored without `namedIds` is withheld from a reader who may not
  read the whole segment and shown to one who may), `SourceSpanInertCitationHttpTest` (through the
  server's `source-span` validator setting, a fact citing a hidden record is UNRESOLVABLE), and
  `AgentPrivateAdmissionTest` unchanged.
- MCP over HTTP no longer answers 500 to three client messages (#705). `params` absent on any
  request but a paginated list (`initialize`, `tools/call`, `resources/read`, ...) is refused 400
  with `-32602`, and a JSON-RPC response, which can only answer a request the server sent (it sends
  none), is refused 400 with `-32600`. `notifications/roots/list_changed`, which the SDK answered by
  asking the client for roots, is accepted with 202 and ignored, since the server uses no roots
  (owner decision), and so are `notifications/cancelled` and `notifications/progress`; inside a
  batch with other messages each is refused 400 with `-32601`. Any other notification but
  `notifications/initialized` is refused 400 with `-32601`, and so is a request id (`-32600`) or
  any text of an `initialize`'s params (`-32602`, the client's name, version and capabilities)
  containing a control character or line separator: the MCP SDK logs each of these as written.
  Caller text in the endpoint's own log lines (`RequestCheck`, `ErrorBodies`) has its control
  characters and line separators escaped, so a request id, tool name or body cannot forge a log
  line (`LogText`, a public class in memory-mcp).

- MCP over HTTP error bodies carry only the JSON-RPC code and that code's fixed message (#688).
  Previously they carried the SDK's internal detail:
  - the whole `McpError` (stack trace, `cause`, class names);
  - messages built from exception text: a Jackson exception naming the SDK's
    `McpSchema$InitializeRequest`, an NPE for a `null` body;
  - for some malformed requests, a 500 with Tomcat's async-state message.

  Changes:
  - The transport's JSON mapper (`ErrorBodies`) now writes any `McpError`, and any error response
    inside a session, as the code plus one fixed message: `Parse error`, `Invalid request`,
    `Method not found`, `Invalid params`, `Internal error`, `Resource not found`, or `Server error`
    for any other code. An in-session response keeps its id and loses `data`. Only refusals the
    endpoint builds keep their own text. The original detail is logged on the server.
  - Malformed requests are refused as 400 before the SDK reads them (`RequestCheck`):
    - a body that is not JSON: `-32700`;
    - a body that is not an object or a non-empty batch of objects, or a non-string `method`:
      `-32600`;
    - `params` that are not an object, or that the SDK's own request type for the method cannot be
      built from: `-32602`, with the request's id.

  Tests: `McpHttpEndpointTest`'s `errorBodiesCarryOnlyTheCodeAndMessage`,
  `malformedRequestsAre400WithTheCodesFixedMessageOnly` and
  `errorsInsideASessionCarryTheCodesFixedMessageAndNoData`; `ErrorBodiesTest`.

- Leak checks in server and CLI tests no longer match a seeded secret inside a timestamp (#700).
  `CredentialIdentityHttpTest` and `PartitionMembershipHttpTest` check a response body without its
  `timestamp` field; a 403 failed when its timestamp read `...13.441737Z`. The CLI tests that scan
  output and store files seed codes containing a letter (`44Q17`, `12Q34`), which no timestamp or
  epoch number can contain.
- Retiring a record (a forget, a retraction, any reason the derived-source cascade follows) now
  reaches every memory that cites it, whatever the citation's form (#266). The cascade, the
  erasure-epoch stamp and the admission checks read sources through `Derivation.sourceIdsOf`,
  which read only `derivedFrom`; a fact citing its source record by `sourceId` (the source layer)
  and a dreamed pattern note citing its memory by `dreaming.patternOf` were never reached. It now reads every key in the new
  `Derivation.CITATION_KEYS`: under `on-source-retired=flag` forgetting a source marks the citing
  fact `staleSource=<id>`, under `retire-exclusive` a fact with no other source is retired with
  `SOURCE_RETIRED` (`SourceCitationCascadeFlagHttpTest`, `SourceCitationCascadeRetireHttpTest`).
  An edited fact stays derived from its source (owner decision 2026-12-08, as an edited summary
  does, #554): a `PUT`, the same text or new, keeps `sourceId`, so forgetting the source applies the
  policy to the human's edit too (retired under `retire-exclusive`, flagged with a `STALE_SOURCE`
  review item under `flag`). New text now drops `sourceSpan`, whose offsets were found for the old
  text (`EngineProvenance.forNewVersion`; `EngineProvenanceNewVersionTest`, and the edit tests in
  both HTTP classes).
  `CitationKeysConformanceTest` classifies every metadata key that names a record as a citation or
  not, so a new citation form cannot be missed. `WorkingMemorySessionsTest.
  forgettingATurnCascadesToTheFactDerivedFromIt` now forgets the turn under `retire-exclusive` and
  asserts the promoted fact is retired with `SOURCE_RETIRED` naming the turn and no longer recalled;
  before, it checked only that `derivedFrom` was present (part of #278).
- `memory.server.facts.attribution` is `off | record | speaker-precedence` (#269, owner decisions
  2026-12-08; Part of #269). `discount` is removed: it was accepted and ran exactly as `record`.
  `speaker-precedence` (off by default) records the speaker as `record` does and, in addition, an
  assistant-asserted claim never overrides a user-asserted claim: admission (`MemoryStore.decide`)
  and `supersedeReading` write it beside the user's claim, which stays current, and answer the new
  `AdmissionDecision.SpeakerPrecedenceHeld`, which the review queue opens as a CONFLICT item; a
  user's later correction on a single-valued key closes the user's earlier claim and the held
  assistant claim both (each reading checked before anything is written: only user- and
  assistant-asserted readings, none valid from after the correction, and each through the update
  gate when it is on), withdraws the held claim's review item, and names the readings closed
  beside the incumbent on the decision (`AdmissionDecision.Contradicts.alsoClosed`, `closedIds()`;
  the two-argument constructor remains), so the derived-source cascade, the facade's trunk
  re-derivation and a consolidation tier reach every reading it closed, as does #609's failure path
  (`ConsolidationService.onAdmission` closes summaries over every closed reading). No trust level is read or
  changed. A speaker that is neither user nor assistant (`document`,
  `tool`, `unknown`, none) neither gains precedence over a user claim nor is blocked by it.
  `assertedBy` is now engine provenance (`EngineProvenance.RESERVED_KEYS`): every caller path
  refuses it; `WorkingMemorySessions.stage` refuses the staging key `wm.extractedSpeaker`, and a
  whole-session `save` or `update` may only hand it back exactly as the stored session holds it.
  The engine stamps it in two places. On the REST facts path the new `Memory.rememberExtracted`
  admits the fact in one pass, as `remember` does (`SecuredMemoryStore.admitStamped`: the caller's
  checks and the PII policy once, then the engine's stamp), adding `document`. On the session path
  promotion records the role of the memory's source turns when they share one (`user`,
  `assistant`, `tool`), otherwise `unknown`: a claim co-sourced from a user's question and the
  assistant's answer, an extractor naming only turns the pass did not offer, and system turns. A restatement merges speakers (`ExtractionAttribution.merged`: the user if either
  is the user, else the shared speaker, else `unknown`) in `MemoryStore.addSessionSupport`, where
  #72 merges a restatement from the same or another session, so a user statement merged into an
  assistant's claim makes it the user's and an assistant echo never demotes a user's; only a
  restatement at least as trusted as the claim (#72's support rule) adds support, and only such a
  restatement changes the speaker. With attribution `off` nothing new is stored. A task
  revert's settling now decides as admission would under speaker-precedence too: a restored
  assistant claim never closes a restored user claim, and comes back beside it with a CONFLICT
  item. `MemoryStore.applyTaskRevert` takes an `AdmissionSettings` (after `authority`); the facade
  passes its own, so `Memory.applyTaskRevert` is unchanged. `/api/v1/config` reports the value;
  any other value, `discount` included, refuses to start the server, naming the property and the
  valid values. Tests: `SpeakerPrecedenceTest` (facade), `SpeakerPrecedenceHttpTest` (server
  session path), `ExtractionAttributionStartupTest`, `ExtractionPolicyIT`,
  `AdmissionOutcomeConformanceTest`, `RecordIdKeysConformanceTest`, `TaskRevertSpeakerPrecedenceTest`,
  `SpeakerMergeTrustTest`, `SpeakerPrecedenceReachesDerivedTest`, `SpeakerPrecedenceBesideTest`,
  `SpeakerPrecedenceTierFailureHttpTest`.
- Tests catch two shapes of hosted fallback (#680, review of #667). A local fact, summarizer or
  reranker model that fails to open fails with its own error: the boot stops, and the hosted seam is
  never asked. Every memory-server test JVM now has a dummy `OPENAI_API_KEY` and an
  `OPENAI_BASE_URL` on TEST-NET-1 (`192.0.2.1`), so a fallback gated on the key runs and the
  hosted-client count catches it. Two tests that were skipped whenever a key was present now always
  run. The missing-key refusal is checked with an explicit empty environment. The hosted-route
  boot check now asserts that exactly one hosted client is built.
- MCP over HTTP registers a session the moment its `Mcp-Session-Id` is set, while the initialize
  is still answering, instead of after it returns. Previously, a client's next request
  (`notifications/initialized` or the GET stream) could arrive first, get 404 "no such MCP
  session", and make the SDK client drop the session; this failed MCP tests intermittently on CI.
- With `--server`, a `MEMORY_RERANK_OVERFETCH` given in the shell is refused as "cannot be
  confirmed" when the server's `/api/v1/config` reports its reranker on, or does not report
  `rerank`, and leaves out `rerankOverFetch` (#682). It was skipped silently. A server that reports
  its reranker off is still not compared.
- An MCP tool refusal or failure now answers fixed text for each kind (#702; owner approved):
  `Not permitted: access was denied`, `Not permitted: this session's attachment to that scope is
  read-only`, or `Cannot do that: the tool failed on the server`. Previously the tool result
  carried the exception's message (which names the principal and scope, or a store path) or its
  class name. This covers a failure thrown past the catalog (`ToolAnswers.ofFailure`) and the
  catalog's own denials (`MemoryTools.guarded`). The caller's input refused (an
  `IllegalArgumentException` with a message, such as a missing or unknown argument) still answers
  `Cannot do that: <its message>`; the catalog's own `IllegalStateException` refusals keep their
  message, and either without a message answers the generic failure, never `Cannot do that: null`.
  The exception is logged (`ToolAnswers`, INFO for refusals, WARNING otherwise) with every message
  escaped (`LogText`, a new public class in memory-mcp), so a message echoing caller input cannot forge a
  log line. `docs/container-image.md` now says how to keep Kubernetes health probes past
  the Host check. New tests cover a specific bind address as an allowed `Host`, and a foreign
  `Host` without a credential under token auth getting 403 rather than 401.

- Startup fails when `integrallis.memory.writer-trust=untrusted`, Spring AI Session capture is on,
  and the `Memory` bean is the application's own rather than the auto-configured one (#663). The
  property never reached such a bean, so the turns Spring AI Session captured through it were
  promoted at REPORTED and nothing said so. The message names the bean and the two remedies that
  clear it: remove the property, or turn capture off with
  `integrallis.memory.session.capture.enabled=false`. Removing the property also returns
  advisor-captured turns to REPORTED. The guard also checks a Memory inherited from a parent
  application context, without creating another instance (`SessionCaptureWriterTrustTest`).
- Identity S2 follow-ups (#681). A JSON body that names `userId`, `scope` or `actingFor` more than
  once at its top level is 400; before, the last value won and was the one checked and stored. The
  "named more than once" error names the field the request repeated: `?scope=a&scope=a` said
  `userId`. `@NamesAPrincipal` exempts a route from the partition checks only on its `userId` query
  parameter, and a test holds every use in the server to that. `docs/rest-api.md` names the tool
  catalog as a route that takes `userId` but neither `scope` nor `actingFor`, and states the body
  rule.
- Refusals of a request that only a service's `ingest` capability admitted no longer disclose the
  partition's content (#698). With `memory.server.admission.quota.max-per-writer` set, such a
  write past the writer's quota is 429 whether or not its text is already stored. Before, an exact
  duplicate was admitted uncounted (201) while new text was refused (429), a yes/no oracle on what
  the partition holds. Under the quota, such a duplicate is now counted as new text is, so the
  next write cannot tell a right guess from a wrong one either. Duplicate quota checks and charges
  use the admission write lock, so concurrent duplicates and new text cannot overspend the limit. A member's exact duplicate is still
  neither refused nor counted. Every refusal of such a request keeps its status and carries one
  generic body that names no record; the claim limit's 409 named the record. A test now holds that
  a `POST` with no matched handler pattern counts as a write, which `ingest` does not admit.
- memory-langchain4j tests no longer stall CI. The re-index race test ran its re-indexing thread
  in an unpaced loop that starved the claiming thread of the provider's index lock: 33 s locally,
  440 s and more on four-core runners, until jobs hit their timeouts. Re-indexing now runs in a
  bounded burst per claim (6 s locally), and a new test forces the interleaving the fix guards
  against. Every memory-langchain4j test now fails by name after 300 s
  (`junit-platform.properties`) instead of running until the job is cancelled. Probing production
  for the same starvation found none, but found sweeps whose cost grows with the square of the busy
  providers (#726).
- Pagination also normalizes each place using only scores reached by its lookahead. A later,
  larger fused score no longer changes earlier pages with mixed-age records and RRF smoothing 60
  (`RecencyPagingRecallTest`, audit of #719). The pagination and trust-quota backfill paths are
  integrated so enabling a quota leaves an all-trusted result unchanged.
- Search pages no longer repeat or skip records with recency on (#699). Recall sorted its first k
  hits by the recency and importance blend, so a larger window could order records differently and
  pages cut from recalls of `offset + limit` overlapped. Recall now fills its result place by place:
  place n takes the best-blended record among the first `n + 9` hits by relevance not yet placed
  (`MemoryStore.RECENCY_LOOKAHEAD`), so the result for fewer records is a prefix of the result for
  more. Each retriever's first search now fetches at least `k + 9` candidates (`k x rerank over-fetch +
  9` with a reranker); a secured recall's deepening cap is unchanged at `recallDeepening x k x
  over-fetch`. A record can rise at most nine places above its relevance rank at any `k`; before, the
  reach depended on `k` (at `k = 2`, one place; at `k = 50`, 49).
  Hybrid recall fused by reciprocal rank (the default) is placed the same way: fused place n
  reads the first `n x over-fetch` entries of each retriever's ranking
  (`ReciprocalRankFusion.fuseByPlace`), so a deeper fetch no longer reorders the first places, and
  each retriever fetches `(k + 9) x over-fetch`. A record the grant's cap refuses is journalled
  and traced as withheld only when it would have taken one of the `k` places.

- Legacy separator inheritance is checked against the caller's access view. A hidden record
  can no longer make a guessed comma-bearing id admissible when a missing one would be refused
  (`LegacySeparatorIdLinkTest`, audit of #720).
- A new record id may not contain `,` (#696). Every record link (`supersededBy`, `derivedFrom`,
  `sourceId` and the rest) separates ids with `,`, so an id holding one was split into parts that
  name nothing, and the whole id was shown to a reader who may not read that record: a planner's
  private OKF import of `facts/a,b.md` superseding a shared one showed the private id under
  `supersededBy` to every agent. The store refuses such an id on every write that would create a
  record (`IllegalArgumentException`). An OKF concept whose path contains `,` is still valid OKF
  (the validator is unchanged); importing it, over REST or through the library, reports that
  concept `FAILED` (`... may not contain ','`) and imports the rest. REST and MCP creates were not
  affected: they mint their own ids. A record already stored under such an id keeps it: it reads
  back, can be superseded, retired and forgotten; a version derived from it (a task revert, a
  projection edit, a re-import of its concept) may take an id sharing its text up to the last `,`;
  and a link naming any stored id that holds `,` is read as that one id, so it is withheld from a
  reader who may not read it like any other link.
- A fact a second document restates now cites both documents (#687), as a session claim
  restated by another turn names both turns (#676). Before, the held fact kept only the first
  document's `sourceId` and did not derive from it, so forgetting a document changed no fact under
  any `memory.server.derived.on-source-retired` policy. Now a fact extracted with the source layer
  on (`memory.server.admission.source-layer`) derives from its source (`derivedFrom` beside
  `sourceId`, merged into any `derivedFrom` it already had), and a restatement of a held, cited
  fact (same claim key, type, text, agent and citing writer) is an `EXACT_DUPLICATE` whose citation joins the
  held fact's: `sourceId` and `derivedFrom` become the union. A restatement less trusted than the
  fact adds nothing; one more trusted raises the fact to its trust, with its `trustRaisedBy`, so
  absorbing it never loses trust (owner decision). Under `retire-exclusive`, forgetting one of
  the documents flags the fact (`staleSource`) and leaves it current, and forgetting every one
  retires it; under `flag` it is flagged; under `off` (the default) nothing changes. A fact stated
  directly, citing no document, is never merged with a document's. The `source-span` validator
  checks a span against the first cited source and, when that one is gone, reads the next cited
  source still stored as a citation without a span. Different citing writers retain separate facts,
  preserving each citation's access permissions.
- Every write records who it is attributed to (#460, slice S4 of
  `docs/proposals/credential-identity.md`, section 7.1). The engine stamps `author`, `authorType`,
  `authorRoles` and, when the author is not the principal that made the write, `writer` from the
  writing principal; `authorAsserted: true` marks a write no credential vouched for (the bootstrap
  token, a host application's principal). A connector writing `actingFor` a user records the user as
  author, with the roles of that user's own principals-file entries, and itself as writer. A delegated
  agent remains the author of its records and acquires none of the acted-for human's roles. The keys
  are engine provenance, so a request or metadata stating one is refused (400). Session turns
  appended by a principal record their author, and promotion copies it onto what it admits from them
  (the promoter's otherwise); consolidation and dreaming write as `consolidation` and `dreaming`. The
  forget preview takes `author`, and `ForgetSelector` an author component; ent-15 passes. With
  `scopes: "*"`, an `author` and the capability `forget:author`, one preview covers every partition
  of the tenant the credential reaches, listed per partition; its apply runs partition by partition
  under each one's own state and answers per partition (200 when all applied, 409 otherwise), since
  the store holds no lock over several segments. Record-level erasure by author (S9) is not built.
- Tests pin two behaviours of cross-session restatement support (#697, follow-up to #676). The
  journal line for a restatement from another session counts its turns and names none of that
  session's ids, plain or base64url-encoded. Malformed `wm.sourceTurnRefs` entries are skipped:
  forgetting still reaches the valid reference that follows them.
- The server refuses DNS rebinding on every route (#678; owner decisions 2026-12-08). Previously,
  under `auth=none`, such requests were served. Now a request gets 403 with an empty body, before
  the credential is read and in every auth mode, when:
  - its `Host` is not a loopback name (`localhost`, `127.0.0.1`, `[::1]`), the bind address, or one
    of `memory.server.allowed-hosts` (`MEMORY_ALLOWED_HOSTS`);
  - its `Origin`, when present, is not a loopback origin or one of `memory.server.allowed-origins`
    (`MEMORY_ALLOWED_ORIGINS`).

  The MCP endpoint (#674) uses the same rule and the same settings. Its own
  `memory.server.mcp.allowed-origins` and `memory.server.mcp.allowed-hosts`, never released, are
  removed. A bad `Host` there is now 403 rather than the SDK validator's 421.

  On a wildcard bind (`0.0.0.0`, `::`) with no `allowed-hosts`, the `Host` is not checked, and the
  server logs that at start. With `auth=none` as well, the server refuses to start, naming
  `memory.server.allowed-hosts`. `/api/v1/config` reports `allowedOrigins` and `allowedHosts`
  (`unchecked` in that case).

  Behaviour change: a server bound to a specific non-loopback address, behind a proxy that forwards
  another `Host`, must list that name in `allowed-hosts`. CLI and SDK clients send no `Origin` and
  a loopback `Host`, and are unaffected.

  Tests: `HostOriginCheckTest`, `McpHttpEndpointTest.aForeignOriginOrHostIsRefused...`, and e2e
  scenario 260.


- A journal line states the records its detail names, and a journal read checks those ids instead
  of the text (#686). The guard split a `STALE_SOURCE` or `PROPOSAL_ACCEPTED` detail on spaces and
  punctuation, so a hidden id holding a space or a colon (`plan: alpha/v2`, which a library caller
  or an OKF import may supply) or ending in punctuation (`x=y.`) was shown intact, and it redacted by
  substring, so a hidden `rec-1` turned a readable `rec-12` into `(a record you cannot read)2`.
  Searching each detail for stored ids, then parsing the two formats (reviews of #689), was
  quadratic in crafted ids and missed lines no parser knew: an admission reasserting a closed
  reading appends `; reasserts closed reading <id>`, and a refused task revert names the record it
  would not retire. `AdmissionJournal.Entry` gains `namedIds`, written as an additive `namedIds`
  field (the ids joined by U+001F) that a v1 reader skips; the existing canonical constructor stays
  as an overload, and `naming(ids)` states them. Every writer states them (a reassertion's closed
  reading, a stale source and its marked sources, an accepted proposal's targets, records and
  survivors, a task revert's records, `TaskRevertPlan.Held.named` for a held record's reason, a
  merge's survivor, a retirement's last source). A line naming a record the reader may not read is
  not shown when it is about no record the reader reads, and otherwise shows `detail withheld:
  names a record you cannot read`; its `otherId` is withheld as before. A line written before
  `namedIds` is shown as written to a reader of every record in the segment, and with that detail
  to anyone else. A partially accepted proposal's line and review item record the failing change's
  exception kind, not its message; the caller that accepted still receives the message. A record's
  history looks up only the ids its lines name. Tests: `JournalNamedIdsTest` (hidden ids with `:`,
  a space, `/`, `=` and a trailing full stop withhold the detail; a hidden `otherId` the detail does
  not name keeps it; old lines withheld from a partial reader and shown to the owner; a reassertion
  of another agent's private reading is named to nobody else; `namedIds` round-trips),
  `JournalDetailIdsConformanceTest` (every line states `namedIds`, and every id in a detail is in
  them, across admission outcomes, `POSSIBLE_UPDATE`, `CONFLICT`, a reassertion and the cascade
  under `flag` and `retire-exclusive`), `JournalEntrySitesTest` (every
  `new AdmissionJournal.Entry(...)` in the repository's main code calls `.naming(...)`), and
  `HiddenIdJournalProbeTest`.
- A removal whose tier re-derivation fails leaves no current summary over the removed text
  (review of #609). The contained failure only read the tier back from the store, which kept every
  current section, so a forget or deletion whose section, arc or global re-derivation failed
  answered success while the old summary kept serving the removed text. The tier now closes, under
  `SOURCE_RETIRED` and highest level first, every current section, arc and global that restates a
  removed record, following the summaries it names whether current or not, and rebuilds its state
  from the store, so what they held is condensed again by its next derivation
  (`Consolidation.retireCiting`, no summariser call). When that fails, or the host cannot build a
  tier the removal must reach, the call fails as before #609. Tests:
  `ForgetUnderFailingTierReviewTest` (forget and deletion, failing at each level; recovery; a tier
  that cannot be built).
  The server's update and contradiction paths do the same: when re-deriving after a `PUT`
  (`ConsolidationService.onRetired`) or a `Contradicts` admission fails, the tier closes every
  current summary restating the replaced version or the contradicted reading. Before, the failure
  was only counted, and the old text stayed current in a section that no later removal re-derived;
  a failure of that closing is counted and logged and the write still stands. An accepted
  proposal's failure is no longer replaced by a failure telling the tiers what it closed; that one
  is attached as suppressed. The unused eight-argument `ProposalReview` constructor is removed.
  Tests: `UpdateUnderFailingTierHttpTest`.

- An accepted dream proposal that closes a record now reaches the consolidation tiers, and a tier
  failure on a removal path no longer fails the call (#609). A dreamed duplicate merge (`SUPERSEDE`
  with a survivor) and a dreamed `INVALIDATE` closed their target without telling the tiers, so the
  section that condensed it stayed current beside the survivor or kept the invalidated text; both
  are now handed to every tier over the segment as a deduplication's retirements are, including the
  closures of a partial acceptance, and the stand-in rule (#532) applies. A summariser failure while
  a tier re-derives after a deletion, forget, maintenance retirement, deduplication, fold or
  accepted closure, or the host failing to build that tier, is contained: the removal stands, the
  failing tier reads its state back from the store, and the failure is counted
  (inside the facade; how it is reported is held for an owner decision).
  `POST /api/v1/memories/maintenance` answered 500 after the lifecycle retirements had committed and
  skipped deduplication and the fold; it now answers 200 with every stage. Tests:
  `DreamedRetirementsReachTierTest`, `MaintenanceSurvivesTierFailureHttpTest`, and
  `FoldAfterRestartUnderFlagHttpTest` (a fold that is the first thing to reach a tier after a
  restart, under `flag`).
- Partition membership (#459, slice S3 of `docs/proposals/credential-identity.md`). Under
  `memory.server.auth=principals` a credential whose `partitions` allowlist matches a partition
  (for example `ch-*`) now reaches it only through membership. Before, the allowlist alone was
  enough. A partition with an ACL needs a role on it. A `READER`'s writes are refused, and the
  `POST` routes that only read are listed in `RequestIdentity.READ_ONLY_POSTS`. A partition without
  an ACL is reachable only by the principal it is named after and by a service acting as itself
  (owner decision D2). A service naming `actingFor` reaches only what that user reaches. A service
  holding `ingest` may ingest for any speaker on `POST /api/v1/memories` and
  `POST /api/v1/sessions/{id}/messages` only, and a request only `ingest` admitted is answered
  without data or route headers (`IngestOnlyAnswerAdvice`; no `Memory-Decision`), so it never sees
  the record or the transcript and cannot tell a duplicate from a new write. Routes are classified
  by their handler pattern. The tool catalog's reads and writes are classified per tool, the same
  way over REST and MCP, from one list, `MemoryTools.READ_TOOLS`, which the read-only stdio MCP
  server uses too. `auth=token` is unchanged: ACLs are not consulted.
  - `PartitionAcl` and `PartitionAcls` (memory-security) are kept in the attachment store under
    `acl:` and replayed on open. Erasing a segment drops its ACL.
  - New routes `GET`/`PUT`/`DELETE /api/v1/partitions/{id}/members[/{principal}]`. They are open
    to a credential with `membership:admin`, or to the partition's `OWNER`, provided it reaches
    the partition.
  - e2e `62-ent-03` steps 5 and 6 now return 403, and its `expectedToFail` is removed. It gains a
    guest step. `189-connector-acts-for-listed-users` mirrors `#general`'s membership before acting
    for Tom and Priya.
  - An `agent` credential needs membership even on its own user's partition: the user grants it
    `MEMBER` once (owner decision 2026-12-08). Documented in `docs/rest-api.md`.
  - Tests: `PartitionMembershipHttpTest`, `PartitionAclsTest`, `PartitionAclLifecycleTest`.
- Session promotion runs the document path's `FactExtractor` (#72, one claim path). With fact
  extraction on, `POST /api/v1/sessions/{id}/promote` (and an auto-compacting append) offers each
  user or assistant turn to the configured extractor with the caller's known relations, as
  `POST /api/v1/memories` does, one call per turn with no cap per promotion. Each claim it returns
  is staged with the same claim metadata (`subject`, `predicate`, `object`,
  `extractor_single_valued`, written by `FactExtractor.Fact.claimMetadata()` on both paths), under
  the turn's type (`episodic`) and dated by the turn, as a stored memory's facts take its type and
  `occurredAt`, naming that turn as its source; promotion's admission then supersedes, or routes to
  review, a later contradicting claim by the same rules. A turn with no claim, and every turn with
  extraction off, is promoted as before (`TurnExtractor`). A type's `extractClaims` policy means
  the same on both paths (`MemoryApiController.extractsClaims`, read off the type of the text being
  atomised; for a turn, `episodic`). When several turns of one session state the same
  claim or the same words, in one promotion or a later one, the memory already promoted gains the
  later turn as a source instead of being replaced by it; a restatement from another session of the
  same user and agent is added the same way, never replacing the held claim (owner decision
  2026-12-08), as a `WorkingMemorySessions.TurnRef` in its own engine-only key
  (`wm.sourceTurnRefs`, base64url parts, never shown to a caller by `SecuredMemoryStore.shownTo`),
  so caller-chosen turn ids in `wm.sourceTurns` are never decoded and `derivedFrom` never names
  another session; forgetting a turn in either session reaches it, and a turn whose session was
  deleted or reincarnated no longer supports it (`MemoryStore.addSessionSupport`): forgetting one turn leaves it supported and forgetting the last retires it; only a turn at least
  as trusted as the memory adds support, and the memory's trust is never changed (#651); every
  restatement it handles is journalled as `EXACT_DUPLICATE` and counted under the repetition
  counter. Session turns are at most `REPORTED`, so once a claim has been verified to
  `CORROBORATED` or `AUTHORITATIVE`, no later turn adds support, and forgetting the turn it came
  from retires the verified claim. Under a
  `supersede-types` list without `episodic`, session claims are stored beside what they
  contradict, as an `episodic` stored memory's facts are. With
  `memory.facts.fail-on-error`, a call that fails still fails the promotion, but the turns before
  it stay consumed with their claims staged (`PartialExtractionException`), so a retry asks only
  about the rest. `ExtractedMemory` gains an optional `claim`. The unused `ConsolidationVerb` enum
  is deleted. Not built: grouped per-session extraction and batched n-to-1 consolidation (their
  measurement arms are spend-blocked). Tests: `SessionClaimPathTest` (a contradicting turn
  supersedes as on the document path, claims stored as `episodic` like the document's facts, a
  dated turn dates its claim as `occurredAt` dates a stored fact, system and tool turns not
  offered, known relations offered), `SessionClaimPathTypePolicyTest` (with `episodic`
  `extractClaims` off, neither path produces a claim-keyed record), `SessionClaimForgetTurnTest`
  (single-source claim reached only by its own turn; a claim two turns state, in one pass or two,
  retired only when both are forgotten), `SessionSupportMergeTest` (an untrusted echo adds no
  support; a user restating an untrusted claim supports it and leaves it untrusted; another
  incarnation's restatement is added as a qualified reference; two sessions at equal trust both
  support a claim and forgetting each in either order flags then retires it; a lower-trust second
  session neither replaces nor supports the claim and is journalled; a higher-trust one supports it
  without raising it; a deleted second session no longer supports it, so forgetting the first
  session's turn retires it; caller turn ids holding `|`, `%`, `+` or malformed escapes are
  forgotten like any other and never break another forget; no merge onto a closed claim, under a refusing write policy or across an
  erasure),
  `SessionClaimDisclosureTest` (a grant holder reading the claim is
  not shown the other session's id or incarnation), `SessionClaimPartialFailureTest` (a failed call keeps
  the turns before it and the retry redoes only the rest).

- LangChain4j and Spring AI conversations can record their writer's trust per turn (#658), as
  `Memory.append(Principal, ...)` does since #651's review. `MemoryChatMemoryProvider.Builder`,
  `ConversationCaptureListener.Builder` and `ConversationCaptureAdvisor.Builder` take a
  `writerTrust`, and `MemoryChatMemoryStore` a constructor argument; each defaults to `REPORTED`,
  which records nothing, so behaviour is unchanged unless configured. The Spring AI
  auto-configuration reads `integrallis.memory.writer-trust` (`reported` by default, or
  `untrusted`) for the capture advisor and for the auto-configured `Memory`'s writer trust, so turns
  Spring AI Session captures (appended through `Memory.append`) and every other write through that
  bean are held too; any other value, a level above REPORTED included, stops startup when the
  properties bind, with a message naming the property, whichever beans are then built
  (`MemoryAutoConfigurationCaptureTrustTest`, `SessionCaptureWriterTrustTest`). Documented in the README and in
  `docs/framework-compatibility.md#writer-trust-658`. Every adapter write path
  (chat memory append, system message and replacement insert; store replace, extend and
  window-change saves; listener append and exchange; advisor append) now goes through new
  `WorkingMemorySessions` overloads (`appendTurn`, `setSystemMessage`, `replaceMessages`,
  `extendWindow`, `saveWindowChange`, `recordExchange`) that record it under
  `wm.turnTrust.<turnId>`. A recorded turn trust can no longer be dropped or raised by a later
  write (a caller's `save`, or the data an adapter answers for an appended turn): each key keeps
  the weaker of the stored and written level. The forms without a trust that no shipped surface calls any
  more are deleted (`append/3`, `extendWindow/4`, `replaceMessages/3` and `/4`,
  `saveWindowChange/5`, `setSystemMessage/3`, `recordExchange/4`); callers pass `Trust.REPORTED`. Trust keys are not pruned: one per held turn per session, until the session goes.
  Tests: `AdapterWriterTrustTest` (memory-langchain4j, two writers per path including `set`'s
  replacement insert, one held `UNTRUSTED`, the user promoting both; a save stripping or raising
  the keys) and
  `CaptureWriterTrustTest` (memory-spring-ai).

- New switch `memory.server.retrieval.append-current-version` (`MEMORY_RETRIEVAL_APPEND_CURRENT_VERSION`,
  `MemoryStore.appendCurrentVersion`), off by default and reported on `/api/v1/config` as
  `appendCurrentVersion` (#520, owner decision 2026-12-08). When on, a secured recall that serves a
  record which is no longer current (asked as of a past `validAt`) also serves the current record at
  the end of its `supersededBy` chain, and a derived record marked `staleSource` brings the current
  successor of each retired source. The current record comes after the ranked results and outside
  the limit (`/search` keeps it with its page); it is found only through records the caller may read
  and passes isolation and the validator, so a current record the caller may not read is not served
  and its id is not shown. The served copies carry `currentVersion` / `currentVersionOf` for a
  historical record and its current version, and `staleSourceRetired` + `staleSourceCurrent` /
  `currentVersionOfSource` + `currentVersionOfSourceFor` (two keys whose ids correspond by position;
  an id may contain any character but ',', so a pair is never one value with a second separator)
  for a current derived record and its retired source's current version (engine-only keys, never
  stored). `/context`, the LangChain4j retriever and both
  packing strategies render `[historical; current version: <id>]` / `[current version of <id>]`
  and `[derived from retired <S>; its current version: <S'>]` / `[current version of <S>, a retired
  source of <D>]`; under a token budget the historical record is
  packed first and the current one only if it fits, in both packing strategies. Every hop of the
  chain, a retired source included, must be readable by the caller; the current record must not be
  pending review, stale under `exclude-stale`, or recorded after the recall's `knownAt`. The marks
  are never read back from storage (the codec drops stored values), are outside `contentHash`, and
  the recall policy digest now names `excludeStale` and `appendCurrentVersion`. The MCP search tool
  counts appended records apart (`and 1 corrected source appended`, `and 2 current versions
  appended`) and annotates them; the LangChain4j retriever carries the marks as
  metadata and beside the text. Off, recall is unchanged. Tests: `AppendCurrentVersionHttpTest`,
  `AppendCurrentVersionOffHttpTest`, `CurrentVersionChainTest`, `CurrentVersionOnRecallTest`,
  `ContextAssemblerCurrentVersionTest`, `LangChain4jAdaptersTest`; e2e scenarios 252 and 253.
  Unmeasured.
- A record stored before #520 with a literal `currentVersion`, `currentVersionOf`,
  `staleSourceRetired`, `staleSourceCurrent`, `currentVersionOfSource` or `currentVersionOfSourceFor`
  metadata key loses that key on read: the codec drops them, since they are now recall's engine-only
  marks. `SecuredMemoryStore.shownTo` checks every other link key's entries as whole ids, as before
  (an OKF id such as `facts/a=b--<hex>` is never split), and drops a paired mark's entry from both
  keys when either id is unreadable. Tests: `ShownToRecordIdsTest`, `EqualsInRecordIdHttpTest`.
- `InMemoryDocumentStore.compact()` now reclaims expired entries (#448). It was a no-op, and the
  bulk purge its javadoc said a background pass called had no caller, so a long-lived in-memory
  store held every expired entry. `compact()` is what `DocumentStore` documents as removing what
  expiry left behind, and the session stores already call it on their delete and rewrite cadence.
  The public `purgeExpired()` is removed (its body is now `compact()`) along with its reachability
  allowlist entry. Tested by `InMemoryDocumentStoreTest.compactReclaimsExpiredEntries_andKeepsLiveOnes`.
- Release packaging (#509, #183): native-image.yml builds and smoke-tests a `linux-aarch64` image
  on `ubuntu-24.04-arm`, and release-assets publishes it and the JVM build
  `memory-<tag>-jvm.tar.gz` (memory-cli's `distTar`, gzipped installDist), both listed in
  `checksums.txt`. The JVM smoke step now runs the unpacked archive. `install.sh` no longer falls
  back to `memory-cli-<tag>.jar`, which no release published and which would not have run: where
  the release has no native image for the platform it installs the JVM build into
  `PREFIX/lib/memory-cli` behind a `PREFIX/bin/memory` wrapper that runs its launcher (which passes
  `launcherJvmArgs`), when the java the launcher would run (`JAVA_HOME`'s, else `PATH`'s) is Java 25
  or later, the build's toolchain version; otherwise it exits 2 naming the JDK to install, before
  downloading. No platform is refused up front any more: Intel macOS (previously exit 2), Windows
  on aarch64 and any OS or architecture install.sh does not name have no native image, so they
  take the JVM path. The JVM tree is staged as `memory-cli.new` and renamed into place, and the
  earlier tree is moved back if that rename fails, on exit or interrupt, or by the next run; cleanup
  failures after a successful install are warnings, not a failed exit. A native
  install removes an earlier JVM tree, and on Windows a switch leaves one of `memory.exe` and
  `memory`. The archive's top directory is `memory-cli/`, and the workflow's tar steps use
  relative paths (Git Bash's tar read `D:` as a host). `InstallScriptTest` (JVM build with Java,
  wrapper flags, no Java, an older Java, the JAVA_HOME rule, native preferred, Intel macOS, an
  unnamed OS and architecture, reinstall, a prefix with a space and a quote, native after JVM,
  switching on Windows, staging leftovers, an interrupted upgrade, a failed rename, uname values
  reduced to safe asset-name parts), `ReleaseAssetsTest` (runs the workflow's release-assets naming step and
  install.sh against its output on every platform install.sh names, plus an unnamed OS and
  architecture).
- Journal sequence numbers stay per segment, and the docs now say what that discloses (#653, owner
  decision): the gaps between the `seq` values a reader sees count the decision lines it was not
  shown, which is a disclosure of activity counts only, never of ids or content. The statement is in
  `docs/journal-format.md`, `docs/agent-isolation.md` (the journal) and the `sequence` javadoc of
  `AdmissionJournal.Entry`, with the gap's time bound (the neighbouring lines' `at`) and the probe
  a reader that can write has; the line format is unchanged. Review of #669 found a leak the
  statement did not hold for, fixed here: a line whose own record was not stored (an exact or near
  duplicate, a refused supersession) was shown to every principal of the segment even when its
  `otherId` named a record the reader may not read, carrying that record's claim (subject,
  predicate). Such a line is now not shown to that reader (`Memory.aboutUnreadableOther`); a line
  about a record the reader reads keeps the #493 rendering, its unreadable `otherId` withheld. A
  semantic near-duplicate refusal named its original only in its detail (`semantic near-duplicate
  of <id>`), which no filter read; `AdmissionDecision.Refused` gains an `otherId` (the two-argument
  constructor stays), the refusal names its original there, and a line names another record in
  `otherId`, never in its detail alone (`JournalDetailIdsConformanceTest`). Lines that name several
  records in their detail by design (`STALE_SOURCE`, `PROPOSAL_ACCEPTED`) are guarded on read: a
  stored record the reader may not read, named in a detail, hides a line about no record it reads
  and is withheld from one about a record it reads. `docs/journal-format.md` records two known
  disclosures for decision: a never-stored candidate's `REFUSED` line shows its subject and
  predicate to every non-isolated principal (#683), and a purged `otherId` passes the rules (#684).
  Tests:
  `HiddenIdJournalProbeTest.aHiddenDecisionDisclosesOnlyACountGapNeverItsIdOrContent` (two
  decisions about a claim above the reader's clearance, its admission, an exact duplicate under
  another id and its invalidation, widen the reader's sequence gap by exactly three, and no line it
  sees by `journal` or `journalHistory` carries the claim's id, subject, predicate or content),
  `HiddenIdJournalProbeTest.aNearDuplicateRefusalOfAHiddenRecordNamesItToNoReaderWhoCannotReadIt`,
  `HiddenIdJournalProbeTest.aRecordNamedOnlyInADetailIsWithheldFromAReaderWhoCannotReadIt`,
  `JournalDetailIdsConformanceTest`.
- memory-server can serve MCP over HTTP (#46): with `memory.server.mcp.enabled=true`
  (`MEMORY_MCP_ENABLED`, off by default) `/api/v1/mcp` is a Streamable HTTP endpoint on the MCP
  Java SDK's servlet transport, serving the stdio server's tool catalog and projection resources
  through the same `McpMemoryServer` (memory-mcp-server), behind the server's bind and credential
  auth. Every MCP tool call passes the same gate as `POST /api/v1/memories/tools/{name}`
  (`ToolCallGate`: undeclared arguments, the `AGENT_TOOL` authority, partition and agent
  narrowing), answered in the tool's channel. A foreign `Origin` or `Host` is 403, by the
  server-wide check and settings of #678 (above). Under `auth=principals` a connection acts for its
  credential (optional `namespace` and `userId` query parameters, 403 beyond it; `userId` required
  under asserted identity). Each session is its own server, opened only by an `initialize`,
  owned by the credential, tenant and user that opened it, and running no threads of its own; one
  credential holds at most `memory.server.mcp.max-sessions-per-credential` (default 16, closing
  its own least recently used), `memory.server.mcp.max-sessions` (default 256) is shared fairly
  (when full, a newcomer closes the oldest idle session of the largest holder over an equal share
  that has one, else its own, else 503; a session is busy only once a request body is read), an `initialize` naming a session is
  refused (400) so the SDK opens no uncounted session, one shared sweeper closes sessions idle for
  `memory.server.mcp.session-idle-timeout` (default `30m`), and a principals-file reload closes
  the credential-bound ones (`PrincipalsFile.generation`); a session closed while a request runs
  on it closes when that request ends. Off, the path answers 404; `/api/v1/config` reports `mcp`,
  `mcpEndpoint` and `mcpSessions`; start is refused with the setting on and
  `auth=none` or a tools or projection surface off. `McpMemoryServer.Builder` gains `callers`,
  `callScope`, `guard` and a Streamable-transport `build`. Tests: `McpHttpEndpointTest` (SDK HTTP
  client lists tools and resources, tool names equal the stdio server's, store and search as a
  credential, a HUMAN-only credential and an undeclared argument refused over MCP as over REST,
  401/403 refusals, a session refused to a second credential on the same partition, Origin and Host
  checks, nothing allocated before an initialize, sessions bounded per credential and server-wide
  and reclaimed when idle with a churning connector unable to close another's, a newcomer served
  at 16 credentials x 16 sessions, an initialize naming a session refused with the endpoint's count
  equal to the SDK transports', stalled uploads pinning nothing, reload closes
  sessions, asserted
  identity needs `userId`, off by default, start refused with `auth=none` or `surfaces.tools=false`),
  `FairShareVictimTest` (holders ranked by count, a busy largest holder passed over), e2e scenario
  260 (`mcp-over-http-acts-as-the-credential`, new `mcp` step `via: http`),
  `McpStepTest.viaHttpItCallsTheServersEndpointForTheUserAndTenant`.

- New record `benchmark-results/2026-12-08-277-c11-fold-at-latest-event` (#277 C11, second
  follow-up): **PASS** under its frozen rule. It is pre-registered like the earlier C11 records,
  with one change from #620: the consolidation pass runs after each case's latest event, so every
  claim is offered to the fold.
  - The pass offered every claim: 2,541 on LoCoMo-10 and 196 on LongMemEval-S, the 17 late claims
    #620 never offered included.
  - In arms `claims` and `claims:spo-episodic` every claim stayed current and retrievable. None was
    lost or cited by a summary.
  - The bare-episodic control retired all of them.
  - The survival sweep gains `memory.bench.survival.passAt=question|latest-event` (default
    `question`, the earlier records' behaviour). It requires `readAt=latest-event`, and each cell
    records the counters `offered` and `casesPassedLater`. Tests: `SummarySurvivalSweepTest`'s
    `passAt*` cases.
- `CompactionTest.claimBearingEpisodesAreNotFoldedAndEachIsRecalledAsItself` replaces
  `claimsAreSkippedDuringConsolidation` (#277). The old test stored its claim as `semantic`, which
  the episodic-only type rule already keeps out of `consolidateOlderThan`, so it passed even with
  the claim rule (`Compaction.java`, the `!isClaim` filter) removed. The new test stores episodic
  claims beside plain episodes and checks that after the pass each claim is current, recall returns
  it as itself (id, content, claim metadata), and the one summary's `derivedFrom` lists only the
  plain episodes; with the claim filter removed it fails (5 folded instead of 3). Test only; no
  behaviour change.
- An invalid retrieval setting refuses only the commands that recall (#626 item 5, owner decision
  2026-12-08). An invalid `MEMORY_RETRIEVAL_FUSION`, `MEMORY_RERANK`, `MEMORY_RERANK_DIFFICULTY_GATE`
  or `MEMORY_RETRIEVAL_INTENT_GATE` (or the same flag or profile key), a gate without rerank, and
  rerank in the native binary used to fail every command, `config` included. Now `recall`, `recall
  --explain`, `task begin --context`, `forget --query` (preview and apply) and `mcp` are refused, naming the setting, its source and why
  (`Settings.requireRetrieval`, called at every recall entry point of both backends). Every other
  command runs on every valid setting (an invalid one takes its default there), and `config` lists
  each invalid setting under `invalid` with its refusal. The native
  refusal says to unset `MEMORY_RERANK` when the variable set it. In remote mode an invalid value is
  not compared with the server. Also from #626: `memory schema` reports `valueRequired` for every
  option that takes a value (`--rerank` is `false`, its value being optional; item 2's `takesValue`
  finding). A hand-written profile may give `rerank.enabled` as a JSON boolean and numbers as JSON
  numbers (item 7). The CLI now honours `MEMORY_RERANK_MODEL` and `MEMORY_RERANK_OVERFETCH`
  (profile keys `rerank.model`, `rerank.over-fetch`; item 6, owner decision 2026-12-08) with
  memory-server's defaults and validation: the model by the server's `ModelRef` rule (`modeljars:`
  or `openai:`; the embedded backend refuses a hosted model with rerank on), the over-fetch as
  Spring binds the server's integer (at least 1 with rerank on). Both go through `invalid`, `config`
  reports them (`rerankModel`, `rerankOverFetch`), and remote mode compares them with the server's
  `/api/v1/config` (the over-fetch only when the server's reranker is on, since it applies none
  otherwise). The `--rerank` help says the native binary refuses it on commands that recall,
  and `config`'s help says an invalid retrieval setting is listed under `invalid` (item 2). Tests: `RetrievalSwitchesTest.anInvalidRetrievalVariableRefusesOnlyTheCommandsThatRecall`,
  `anInvalidRetrievalVariableRefusesOnlyRecallInRemoteMode`, `theNativeImageRefusesRerankWithItsReason`
  (extended), `ProfileCommandTest.aHandWrittenProfileMayGiveBooleansAndNumbersAsJson`,
  `SchemaDriftTest.anOptionalValueIsReportedAsOptional`,
  `RetrievalSwitchesTest.theOverFetchVariableSetsHowManyCandidatesTheRerankerOrders`,
  `theModelVariableSelectsTheReranker`,
  `RemoteBackendTest.theRerankModelAndOverFetchAreCheckedAgainstTheServer`,
  `SchemaDriftTest.theApprovedHelpTextIsPublished`.

- REST requests name the partition as `scope`, with `userId` kept as its alias, and a service
  credential names the user it acts for as `actingFor` (#457, slice S2 of
  `docs/proposals/credential-identity.md`). Every route that takes `userId` as a body field or
  query parameter now also takes `scope` and `actingFor`, read in the two places every request
  field already passes (`BodyFieldsAdvice`, `QueryParametersGate`), so a new route takes them
  without opting in; attachments, whose `scope` already meant the partition beside the attached
  `userId`, are unchanged, and a route that takes no `userId` refuses both as unknown fields. A
  request naming `userId` and `scope` with different values is a 400, in every auth mode, and so
  is a repeated `userId`, `scope` or `actingFor` query parameter or a non-string `userId` beside a
  `scope`; form-encoded fields are checked like query parameters. `GET /api/v1/attachments` takes
  no `scope` (its `userId` is the principal whose attachments are listed; on `POST`, `scope` is the
  partition), marked by the new `@NamesAPrincipal`.
  `actingFor` is accepted under a credential only from a SERVICE credential and only for a user its
  `actsFor` lists (403 otherwise, checked where the field is read, before the handler runs); under
  the bootstrap token the request names it, as it names every identity. It is carried on the
  route's principal as the new `Principal.onBehalfOf` (memory-api; the existing constructor and
  factories are unchanged), which no access decision reads. `Principal` is now a 6-component
  record: `equals`, `hashCode` and `toString` include `onBehalfOf`, and a record deconstruction
  pattern written against its 5 components no longer compiles; recording it on the record as `author`
  is slice S4 (#460). Memory and session responses add `scope` beside `userId`. Tests:
  `ScopeAndActingForHttpTest`, `RequestIdentityActingForTest`, and e2e scenarios
  `188-legacy-userid-client-in-principals-mode` and `189-connector-acts-for-listed-users`.
  `docs/rest-api.md` documents `scope` and `actingFor`; `docs/proposals/credential-identity.md`
  records the token-mode reading of `actingFor` (section 4.3) and moves ent-26's "recorded as
  author" half from S2 to S4 (section 11), both owner decisions of 2026-12-08.
- The CLI writes colour only to a terminal (#625). Help and usage text are plain when stdout is not
  an interactive console, and whenever `NO_COLOR` is set to any value; before, picocli's `AUTO`
  mode counted a Git Bash or MSYS shell (`OSTYPE`, an xterm `TERM`) as a terminal and wrote ANSI
  escapes into redirected `--help` output (`MemoryCli.ansi`). The usage bare `memory` prints to
  stderr is decided from stderr, not stdout (`MemoryCli.stderrColours`, JLine's exec provider's
  `test -t 2`), so `memory 2>file` is plain even with stdout on a terminal. The native smoke test
  no longer strips escapes before matching `--help` output: it fails on any ESC byte in redirected
  `--help` output or in bare `memory`'s redirected stderr. Tests: `ColourOutputTest` (help and
  subcommand help through a pipe under `OSTYPE`/`TERM`/`CLICOLOR_FORCE`, `NO_COLOR` through a pipe,
  the decision for the terminal case, a real pseudo-terminal from `script(1)` that keeps colour
  unless `NO_COLOR` is set, and bare `memory` under `script(1)` with stderr redirected, on the
  terminal, and with `NO_COLOR`).
- `AutoFallbackFactExtractor` is deleted (#394). It had no caller, so the server never fell back
  from local to hosted extraction; hosted extraction stays an explicit opt-in through
  `memory.server.facts.model` with a provider prefix, decided once in
  `MemoryServerConfig.factExtractor`. Its unit test `AutoFallbackFactExtractorTest` is deleted with
  it. New test: `LocalByDefaultTest.aFailingLocalExtractorNeverReachesAHostedProvider` boots the
  server with a local `facts.model` whose model fails every call, with and without
  `memory.facts.fail-on-error`, and checks that the local extractor was called, no hosted extractor
  was requested and `HostedModels.constructed()` did not move.
- The MemoryAgentBench harness's summary tier (`run_memory_bench.py --lru-mode tier`) now reads
  every readable lane's `summary.global` instead of one (#631). Since #630 a segment holds one global
  per access group; the harness asked for one with limit 1 and silently dropped the other lanes'. It
  now asks for up to `TIER_GLOBAL_LIMIT` (50). The count it records is of the globals the bench
  principal could read, not the lanes that exist: per question (`tier_globals_read`,
  `tier_globals_capped`) and in the result file's `summary_tier_globals` block (`per_sample`, the
  most any of the sample's questions read; `max`; the requested and effective limits;
  `global_limit_hits`). The effective limit is read from `/config`: a `retrieveNum` on
  `summary.global` replaces the request's limit on the server, and a read that fills the effective
  limit is flagged as a floor, counted and printed. Tested by
  `memory-bench/harness/test_summary_tier_lanes.py` against a stand-in server: one, two and more
  lanes than the limit; a `retrieveNum` below the request; the row fields and the result block,
  including `per_sample` over a sample whose questions read different counts.
- The per-segment trunk lock map no longer grows with every segment a process touches (#656). An
  entry is counted under the map's per-key lock before its lock is taken and removed when the last
  holder or waiter leaves, so a lock in use is never evicted and every thread on a segment locks the
  same lock. Tests: `SegmentLockTest` (1,000 segments leave no entry; eight threads churning three
  segments never have two inside one segment's lock). #656 item 1 was checked and needs no change:
  an imported OKF concept has a subject and a predicate but no object, and trunks compact only
  claims with all three, so no trunk cites an imported reading
  (`SupersessionReachesDerivedTest.noTrunkCitesAnImportedConceptSoAReImportHasNoTrunkToReDerive`).
- #268 (b), the LongMemEval-S inert check, is measured (`benchmark-results/2026-12-07-268-compaction-inert`).
  `CompactionInertSweep` (Gradle `:memory-bench:runCompactionInert`) writes each of the 479 retrieval-set
  haystacks into a fresh store, computes what dedup and consolidation would retire with the write policy,
  pin and trust gates removed, then runs `Compaction.deduplicate` and `consolidateOlderThan` and compares
  the retired sets and survivors. Vectors come from the 2026-11-10 embedding job's cache; no model is
  loaded. With every record `IMPORT` at `REPORTED`, the gated pass retired exactly what the reference
  retired at 0.95 and 0.90 (2,088 and 5,498 dedup retirements, every fold the same) and no gate counter
  moved; the pin, trust and write-policy controls each made the two differ. No product code changed.
  `CompactionInertSweepTest` (8 tests).
- A claim trunk written before one of its claims was superseded no longer keeps narrating the
  superseded value as current (#267). After `Memory.supersede` (the server's `PUT`), a contradicting
  `remember` (a stated correction), a session promotion, a proposal acceptance or resolution, or an
  edited projection file, each current trunk citing the closed claim is written again under its
  anchor, partitioned by access as a rebuild writes it: the superseded claim stays as history with
  its end time, followed by the current version that replaced it, within the rebuild's claim limit
  (now recorded on each trunk as `trunkMaxClaims`) (`ClaimTrunk.rederiveSuperseded`; the removal
  re-derivation adds a cited claim's current successor the same way). The replacements are admitted
  before the old trunk is retired, which happens only when every access group stands in a current
  trunk; a trunk with a group the caller may not write, or whose replacement was refused, is left
  current and logged at WARN, never retired part way. A write that throws part way (an accepted
  proposal, a projection sync) still re-derives the trunks of what it committed. Every trunk re-derivation, removal or
  supersession, now runs under one per-segment lock and re-reads each trunk and its claims there,
  and `Memory.rebuildTrunks` (`POST /trunks`) takes the same lock, so two concurrent writes, or a
  write beside a rebuild, cannot leave two current trunks for one anchor or a rebuilt trunk
  narrating a superseded claim as current. A re-derivation that
  fails after its write (the embedder, an admission) is counted and logged at WARN and never fails
  the write; on the supersede path the trunk stays current, on the removal path it is still retired.
  `syncProjection` reports every admission and supersession a file makes to the facade's governor,
  as other admitting paths do (#561), so a host's consolidation tier is offered an edited or new
  file's reading, and the version an edit replaced leaves every tier over the segment. Tests:
  `SupersessionReachesDerivedTest` (supersede, contradiction, promotion, proposal accept and
  resolve, projection edit, claim limit, a failing derivation, two concurrent supersessions, a
  rebuild beside a supersession),
  `TrunkInheritsItsClaimsAccessTest.supersedingAClaimALegacyMixedTrunkCitesNeverThrows` and
  `TrunkForgetSafetyHttpTest.aSupersededClaimIsNotNarratedAsCurrentByATrunkWrittenBeforeIt`.
- The broken-server e2e runs no longer share a store (review of #638). The broken runs of a story
  ran one after another on its control run's server. A repeated write of the same text answers the
  existing record's id, so scenario 07's GET-fault run acted on the control run's record, the
  PUT-fault run then superseded that record, and whether a run got past its target step depended on
  which faults ran before it. `BrokenServerTest` now starts a server, on an empty data directory, for
  the control run and for each broken run. Each broken run must also act on no memory an earlier run
  wrote (`FaultProxy.written`), which failed on the shared server
  (`[BY_ID_IGNORES_CALLER acted on no memory an earlier run wrote]`). Test code only.
- Follow-ups from the reviews of #578, #587 and #589 (#612). Re-retracting a retired record lands
  nothing: `MemoryStore.invalidate` writes no claim and no journal line when the record already
  holds a claim by the same writer, of the same reason, cause and provenance, that closes it no
  later and was recorded no later (another writer's claim always lands; the derived-source cascade
  still runs, so a retry repairs), so a retried REST DELETE no longer grows the record's claims or reaches the claim limit
  (was a 409 on the 65th retry) (`RedundantRetractionTest`,
  `ClaimLimitHttpTest.aRetriedDeleteOfARetractedMemoryLandsNothing`). `ClaimLimitHttpTest` now
  lands its claims through the engine, and e2e scenario 220 is now
  `220-retried-retraction-lands-no-claim`. Under `exclude-stale`, the claim walk (`graph-hops > 0`
  and the walk route) leaves out a stale claim as recall does, and a recall's walk believes at the
  recall's `validAt` rather than now (`StaleClaimWalkTest`); `/search`, `/search/explain` and
  `/search/replay` mark `stale` as of the search's `validAt` rather than now
  (`ExcludeStaleHttpTest.aSearchAsOfBeforeTheDateServesTheMemoryUnmarked`). Recall leaves out
  what is stale at that same instant, so with `exclude-stale` on a search result's `stale` is now
  always `false`; only a read by id can be marked `true`. MCP `memory_get` marks
  a stale memory (`StaleMarkMcpTest`). `MemoryTypePolicy.conflictBearing`, which nothing read and
  no declaration could set, is removed from memory-api; `memory.server.admission.supersede-types`
  is the one setting for which types supersede (`MemoryTypePolicyReachabilityTest`).
- A task's progress has its own metadata key, `progress` (`TaskGraph.PROGRESS_KEY`), apart from the
  authored lifecycle's `status` (#614 item 2; owner decisions 2026-12-07 and on #660: the key is
  `progress`, and stored records are not rewritten). Before, both were `status`: a task's progress
  could not be told from its lifecycle, and setting a task's lifecycle changed its progress. Now a
  task may carry both. For one release the old input is accepted: a task's `status` holding `open`,
  `in-progress` or `done` is moved to `progress` at every admission entry point (`admit`,
  `supersede`, `admitForSupersession`; `AgentTypes.currentKeyOf`; a `status` repeating the
  `progress` given beside it is dropped), and REST reads a task's
  `metadata.status` as `metadata.progress` before an update merges the old version's fields, so it
  wins over an inherited progress and an empty one clears the progress, not the lifecycle; sending
  both with different values is a 400. A task's `status` is otherwise only its lifecycle (`draft`,
  `stable`, `deprecated`); anything else is refused unless left as the replaced task held it. Tasks
  stored before the key keep their progress under `status`; the one reader of progress,
  `TaskGraph.progressOf` (the task board and every `/api/v1/views/tasks` route), reads it as
  progress, and an update carries it to `progress`. The task views' output field is still named
  `status`. Docs: `docs/rest-api.md`, `docs/projection-format.md`. Tests: `TaskProgressKeyTest`,
  `TaskStatusValidationHttpTest`, e2e scenario 200.
- Follow-ups from the reviews of #585 and #596 (#614). A direct read or a write refused because
  the record is hidden from its caller (answered as "not found") journals the record as the line's
  other id, and `Memory.journal`, `journalHistory` and the projection's log show that line only to
  principals who may read the record: before, the refused caller saw an `ACCESS_DENIED` line for a
  hidden id and none for an absent one, so counting journal lines told the two apart
  (`HiddenIdJournalProbeTest`). Read-side journal lines (refusals, grants used, withheld counts) no
  longer take a sequence of their own: each shares the segment's last assigned sequence, so a line
  a caller cannot see leaves no gap in the sequences it can (a hidden id left a gap of 2 per probe
  where an absent id left none); a reader resuming "after sequence N" does not get the read-side
  lines numbered N. Gaps left by hidden decision lines are #653. A dreaming proposal's basis counted
  every journal line and record of the segment, refusals and hidden records included, and was
  returned to the caller: the dreaming routes now leave the basis's `hash`, `records` and
  `journalEntries` out of the proposal JSON they return, and `basis` and `records` out of their
  summaries; the store keeps them, and acceptance still compares `state` (`docs/dreaming.md`,
  `DreamingBasisProbeHttpTest`; e2e scenario 06 no longer asserts `data.records`). The line keeps the read-side
  record id, so the segment's state hash is unchanged; the operator's journal file now names the
  refused record. A task's `status` key is also the authored lifecycle's: every admission (REST,
  the facade, MCP, OKF import, a library caller of `MemoryStore.admit`/`supersede`) whose task
  status is being set to something other than `open`, `in-progress` or `done` is refused with
  `IllegalArgumentException` before anything is written, a 400 over REST (was 201, and
  `deprecated` changed the task's lifecycle); a status left as the replaced version holds it is not
  checked, so a task stored earlier with an unreadable status can still be updated (only when the
  version the caller closes is itself a task; a `supersedes` marker or a record of another type
  exempts nothing)
  (`TaskStatusValidationHttpTest`, `TaskStatusAtTheStoreTest`). At most
  `MemoryStore.QUEUED_PLANS_PER_SEGMENT` (32) consolidation plans are held per segment; queueing
  another drops the segment's first-queued plan, never the one just queued, and closes its review
  item as dismissed, with the reason; any principal that may queue plans for the segment can evict
  another's this way (`QueuedConsolidationPlanBoundTest`). A decision whose evidence is hidden from its reader
  is reported as citing "no evidence its reader may read", the same words as for a decision citing
  none, instead of "cites no evidence (derivedFrom is empty)" (`HiddenEvidenceDecisionProblemTest`).
  Reverting an unknown plan was already a 404 on main (`revertingAPlanNoRecordCarriesIsA404`).
- Compaction follow-ups (#629). A pass that is not per owner writes its summaries into the pass
  scope without its agent: it reads the whole segment, so a library pass over
  `segment.withAgent("alpha")` folded beta's episodes into a summary alpha owned, which alpha would
  read as its own once agent privacy was on. A consolidation pass (`Memory.consolidate`) first
  re-derives any compaction summary of the type readable more widely than the episodes it folds,
  as a pass before #627 wrote them (new `Compaction.narrowWideSummaries`): the episodes are
  grouped by access, each group is summarised into a summary carrying its meet, and the wide
  summary is retired under a SUPERSEDED claim naming the replacements, through the compaction
  gates. A summary that folded an earlier summary is judged by the episodes under it, through
  summaries no longer current, and a pass resumed after it wrote a summary's replacements reuses
  them and only retires the wide one. The retirement reaches the tiers as a removal does and the
  replacements as a fold's summary does. A second pass changes nothing. Remaining exposure: a wide
  summary that is pinned, or whose trust is above what it folds, is kept and stays readable at its
  wide access; it is logged at INFO once per summary, and nothing is written beside it.
  Tests: `CompactionPerOwnerTest.withoutPerOwnerAPassScopedToAnAgentNeverWritesOtherAgentsEpisodesIntoItsScope`,
  `WideCompactionSummaryMigrationTest` (including
  `.aSummaryThatFoldedAnEarlierWideSummaryIsJudgedByTheEpisodesUnderIt` and
  `.aPassResumedAfterItWroteTheReplacementsOnlyRetiresTheWideSummary`).
- A FIFO race no longer hangs a projection read or holds it for twelve seconds (#624).
  `Projection.readRegular` released an open blocked on a FIFO swapped in after its type check by
  opening the path for writing on the caller's thread: a second FIFO swapped in during the wait
  blocked the caller forever, and a FIFO unlinked during the wait made the caller wait a further ten
  seconds. The release now opens the path for reading and writing on its own thread, bounded at one
  second, and waits one second for the blocked open; the caller returns null within about four
  seconds. Opening a FIFO for reading and writing returns at once and releases a blocked reader on
  both Linux and macOS (measured, JDK 25). The opens now run on daemon platform threads instead of
  virtual threads: an open blocked in the kernel pins its virtual thread's carrier, and on a
  two-CPU Linux machine, once the first FIFO tests had abandoned their opens, every later open, of
  regular files too, timed out (`ProjectionWriteBackTest` failed 23 of 26 tests). An open nothing
  can pair with any more is abandoned: it is counted (`Projection.abandonedOpens`) and closed
  should it ever return, and each such event still leaves one daemon thread blocked, which Java
  cannot cancel. A release open that itself blocks, and the open of a read whose caller is
  interrupted, are abandoned and counted the same way. Only a local process racing a sync with
  write access to the projection directory can cause this. `ProjectionWriteBackSafetyTest`
  (`aSecondFifoSwappedInDuringTheWaitDoesNotHangTheCaller`,
  `aFifoUnlinkedDuringTheWaitIsAbandonedAndTheCallerReturnsPromptly`, using `mkfifo`, skipped on
  Windows). Also from #606, which shipped in no release: the `.gitignore` line `memory init` writes
  changed from `<dir>/**/.*.md.tmp` to `<dir>/**/.*.~memory-*.tmp`, the render's new temporary-file
  name.
- memory-server holds an untrusted source on every write route (#651). Only `POST` and `PUT
  /api/v1/memories` and the OKF import asked the `TrustPolicy`; the catalog's `memory_store`
  (`POST /api/v1/memories/tools/memory_store`), a session's promotion (including auto-promotion on
  `POST /api/v1/sessions/{id}/messages`), a task's success and a projection edit recorded no trust,
  which reads as REPORTED, so a source configured under `memory.server.trust.untrusted` escaped the
  hold by choosing the route. The facade now has one choke point, `Memory.Builder#writerTrust`:
  every caller `remember`, `supersede`, promotion and projection edit whose record states no trust
  is stamped with the level the writer's source earns when that level is below REPORTED, and never
  raised (raising stays bound to the `X-Trust-Credential` grant). memory-server supplies its
  policy's answer for the request's own source; the default is REPORTED for everyone, so an
  embedded library, the CLI and memory-mcp-server behave as before. Security review of #655: a
  promotion is held as its author was, not only as its promoter is. A turn appended through
  `Memory.append(Principal, ...)` records its writer's level in the session
  (`WorkingMemorySessions.TURN_TRUST_PREFIX`), extraction stamps it on what it stages from the
  turn, a task note is stamped when it is staged, and promotion takes the weaker of that and the
  promoter's level (`WorkingMemorySessions.promote(..., unstated, unstatedTrust, view)`, now the
  only public promote; the seven-argument overload that hard-coded REPORTED is deleted and its
  callers name both). `POST /api/v1/okf/import` admits at the weaker of the `okf-import` source's
  level and the importer's, so a held importer is not released by a bundle; okf-import's level
  stays the ceiling. A dreaming pattern note restating a source held below REPORTED carries the
  source's trust (it carried none, so it read as REPORTED). **Breaking** for library callers:
  `Memory.append(MemoryScope, MemoryMessage)`, the append with no principal, is deleted; append
  as the session's principal with `Memory.append(Principal, MemoryScope, MemoryMessage)`, which
  records the writer's trust against the turn. memory-langchain4j's chat memory still writes turns
  through the raw `WorkingMemorySessions` API without per-turn trust (#658). `TrustPolicy.stripDeclaredTrust` is deleted (#448): no
  surface can state trust (bodies and parameters refuse unknown fields, agent-type `metadata` takes
  only each type's fields, MCP tools refuse undeclared arguments, OKF `trust:` is kept as
  `okf.trust`, a projection edit drops `trust`, `trustRaisedBy` and `verified`), so it had nothing
  to strip; its allowlist entry is gone. Tests: `PolicyTrustOnEveryWriteRouteHttpTest`
  (memory-server, every write route, including the OKF import), `WriterTrustTest` (memory-facade,
  every caller write path), `PromotionAttributionTest` (memory-facade, different principals
  staging and promoting), `DreamStageAblationTest#aPatternNoteIsNotBelievedMoreThanItsSource`,
  `StatedTrustCliTest`, `SessionStatedTrustTest` (Spring AI sessions), `ChatMemoryStatedTrustTest`
  (LangChain4j) and `McpMemoryServerTest#aWritingToolRefusesStatedTrustByNameAndWritesNothing`.
- `POST /api/v1/projection/sync` refuses a mass retraction unless the request confirms it (#623;
  owner decision 2026-12-07). A body whose `index.md`
  lists more than `ProjectionController.MAX_UNCONFIRMED_RETRACTIONS` (10) root record files absent
  from `files` is answered 409 with nothing written, unless it carries `"allowMassRetract": true`
  (`CONFIRM_FIELD`); before, a body holding `index.md` alone retracted every record it listed.
  `memory sync --allow-mass-retract` sends the field on a remote sync; a remote sync deleting more
  than 10 files without it exits 4 with nothing written. An embedded sync has no such bound and the
  flag changes nothing there. `docs/rest-api.md`, `docs/cli/README.md` and
  `docs/projection-format.md` describe it. Tests: `ProjectionSyncHttpTest`
  (`aMassRetractionIsRefusedUnlessConfirmed`, `retractionsUpToTheThresholdNeedNoConfirmation`),
  `ProjectionMassRetractCliTest` (memory-server: a real remote `memory sync` deleting 11 files is
  refused without the flag and retracts all 11 with it), `RemoteBackendTest`
  (`allowMassRetractSendsTheConfirmationField`), `ProjectionCommandsTest`
  (`anEmbeddedSyncHasNoMassRetractionBound`).
- A committed or forged `index.md` line no longer retracts a memory in a local projection sync
  (#623). Each render now records the record files it left in place in a hidden state file at the
  projection's root, `.~memory-rendered`, and a sync on that machine (`memory sync` embedded,
  `Memory.syncProjection(who, scope, dir)`, `ProjectionWriteBack.apply`) counts a missing file as
  deleted only when that file lists it and the `index.md` on disk lists it too
  (`ProjectionWriteBack.DeletionEvidence.RENDER_STATE`, the default), so neither a committed line
  nor a file git removed (a checkout of an older commit, a reset, a stash, a pull: the ignored state
  file survives them while the committed index changes) is a deletion; before, any record
  `index.md` listed with no file was retracted. A local retraction's detail is now `retracted: written by the last local render and listed in index.md, file missing`.
  Known limits: a force-committed state file whose recorded path matches is honoured, and a REST
  caller can split a mass retraction into syncs of 10 or fewer. **A directory with no
  state file counts no deletion until its first sync**: a fresh clone, and every existing projection
  on its first sync after upgrading, restores missing files instead of retracting them, so a file
  deleted before upgrading must be deleted again after that sync. `memory init` adds the line
  `<dir>/.~memory-rendered` to `.gitignore` beside the temporary-file line, and its document gains
  `gitignoreRenderState`; a repository initialized before this needs `memory init` re-run (or the
  line added by hand). The state file names the projection directory's absolute real path, and
  one whose recorded directory is not the one being synced (copied, committed from another
  checkout, or the directory moved) is ignored and counts no deletion until that directory's own
  first sync (`ProjectionRenderStateTest.aStateFileCopiedToAnotherDirectoryCountsNoDeletion`,
  `RemoteBackendTest.aStateFileForAnotherDirectoryIsIgnored`). `POST
  /api/v1/projection/sync` still reads the sent `index.md` as the evidence
  (`DeletionEvidence.INDEX`, detail unchanged); a remote `memory sync` sends only the index lines
  naming a file its own last sync wrote, and rewrites its local state from the answer.
  `docs/projection-format.md`, `docs/cli/README.md` and `docs/rest-api.md` describe it. Tests:
  `ProjectionRenderStateTest` (a forged line and a committed index retract nothing, a deleted
  rendered file is still retracted, a checkout of an older commit retracts nothing
  (`checkingOutAnOlderCommitRetractsNothing`), a fresh clone counts no deletion until its first render, the
  state lists what the render wrote, index evidence still retracts), `ProjectionCommandsTest`
  (`aCommittedIndexLineAndAFreshCloneRetractNothing`, `aRetractionSaysItRestsOnTheLastLocalRender`,
  init's two lines), `RemoteBackendTest` (`syncSendsOnlyTheIndexLinesThisMachinesLastSyncWrote`,
  `aFreshCloneSendsNoIndexLineAndSoCountsNoDeletion`), `RepositoryModeTest`.
- Reachability burn-down (#448), dead and test-only public methods: nine `debt-2026-12-02 #448`
  entries leave `tools/reachability/allowlist.txt` (167 remain). Deleted, with no caller in any
  module, bench or demo: `PromotionResult.total()` (the pre-#292 count; `written()` replaced it),
  the six- and seven-component `MemoryFilter` constructors (compatibility forms for callers written
  before #266 and #478), `ProjectionPolicy.isUnlimited()`, `LocalChatModel.batch()` and `calls()`
  (and the counter only `calls()` read), and `ProposalDiff.count(Operation)` (its one use, in
  `ProposalReviewTest`, repeated the entries assertion above it). Narrowed to package-private, as
  test seams whose only callers are same-package tests: `VectorCollectionIndex.compactionHooks`,
  `WorkingMemorySessions.storeTtlSessionsResaved` and `InMemoryDocumentStore.entryCount`. No
  behaviour changes; `:verifyReachability` fails on any of the removed entries being restored.
- The end-to-end suite is shown red against one deliberately broken fault for every product story,
  not only isolation (#186, test only). `BrokenStoriesTest` (memory-e2e, part of `e2eTest`) runs each
  story's scenario through the real `ScenarioRunner` against the real bootJar twice, each on a fresh
  server: through a pass-through `FaultProxy` (it must pass), then with the story's fault, where it
  must fail at the step that guards the story and nowhere else. The faults: remember and recall,
  `RECALL_RANK_INVERTED` (search answers lowest-ranked first; fails at step 4); correction
  supersedes, `RECALL_CACHE_NEVER_INVALIDATED` (an identical search gets its first answer; step 4);
  contradiction-review-resolve, `TRUST_RULES_NOT_APPLIED` (every write judged at the default trust,
  REPORTED, so the web-scrape claim supersedes; step 2); event closes validity,
  `EVENT_DATED_IN_THE_FUTURE` (an undated event is dated 2100-01-01; step 6); dreaming proposals,
  `STALE_ACCEPT_ANSWERS_OK` (a stale accept answered 200, not 409; step 9); projection,
  `PROJECTION_CACHE_NEVER_INVALIDATED` (step 6); restart, the data directory emptied while the
  server is stopped (step 7). The cache and wipe faults model future regressions: the server has
  no recall cache (`MemoryApiController` searchMemories) and renders every projection request afresh
  (`ProjectionController.java:56`). `FaultProxy` can now rewrite an answer, its status
  and the headers it forwards as well as a request, and can follow the server's token across a
  restart. A record gives a failed top-k expectation's rank instead of every returned text. Each outcome is
  committed under `memory-e2e/src/e2eTest/resources/broken-server/` and the test fails when a run
  produces a different one; `FaultProxyTest` covers each new fault without a server.
- memory-mcp's `McpMemoryServer` marks a refusal as an error result (review of #634). A refusal the
  catalog answered as text (`Not permitted: ...`, `Cannot do that: ...`) went to the client with
  `isError` false, and so did a thrown failure, answered as `Error: ...`, so a client reading
  `isError` took a denial for success. Both are now error results, under the rule memory-mcp-server
  already used. That rule now lives in one place, the new `ToolAnswers` class in memory-mcp. Both
  servers and the catalog's refusal prefixes use it. A thrown denial or read-only attachment answers
  `Not permitted: <message>` and any other failure `Cannot do that: <message>` (the class name when
  there is no message), instead of `Error: <message>`. Only memory-mcp's server changes behaviour.
  `McpMemoryServerTest.aRefusalTheCatalogAnswersReachesTheClientAsAnError` and
  `aDenialTheCatalogAnswersReachesTheClientAsAnError` (a write to a read-only attachment; both over
  a stock MCP client on stdio), `McpUndeclaredArgumentsTest.aToolThatThrowsAnswersAsAnErrorResult`.
- A consolidation tier over its own principal's records journals nothing it leaves out (#581, item
  2). Each tier rebuild read through the caller-facing `since`, which wrote an `ACCESS_DENIED`
  (read) line per other owner, for example `agent alpha withheld 3 of beta (no grant)`, so every
  legacy summary rebuild added such lines even when it found nothing new. A tier whose scope names
  no agent or names its own agent (the server's tiers) now reads the engine's records through
  `SecuredMemoryStore.mayRead` and `shownTo`, and writes no line; a principal outside the scope's
  tenant is still refused. A tier an agent builds over another agent's scope still reads through
  `since`, so the grant's cap and its `GRANT_USED` line hold. Tests:
  `LegacySummaryRebuildTest.aRebuildThatFindsNothingNewWritesNoJournalLine`,
  `ConsolidationTierReadTest`.
- Consolidation tier follow-ups from the third review of #630 (#633). A tier whose build throws
  (its startup sweep refused part way) is no longer rebuilt and re-swept by every later write: the
  failure is logged at WARNING and counted (`ConsolidationService.tierBuildFailures()`, and every
  offer refused meanwhile in `consolidationFailures`), and the build is tried again only after a
  back-off of 30 seconds that doubles with each failure in a row, up to 30 minutes. A tier now
  reads only the summaries in its own id namespace (`sum-s<n>`, `sum-a<n>`, `sum-g<a>-<s>`, or
  `sum-<agent>-...` for an agent's tier): over a segment shared with another tier and no agent
  privacy, it no longer files the other tier's summaries or supersedes its global, and does not
  condense again what the other tier's sections hold. Every summary in the segment is still
  judged at the start, whoever wrote it: one wider than its sources (an agent tier's after agent
  privacy is turned off, or ids from before #477) is swept and its sources condensed again. An arc or global takes its lane's access,
  not the meet of the sections under it, so a section whose own text PII annotation raised to
  CONFIDENTIAL no longer makes its arc and every later global of the lane CONFIDENTIAL; PII in an
  arc's or global's own text still raises it. New `AccessPolicy.group(policy, subjectId)` is the
  key the tier's lanes, the trunk groups and compaction's partitions use: two policies have one
  group exactly when they admit the same principals for the same permissions (a principal named
  with every permission is the owner of a PRIVATE group, and every policy admitting no one is one
  group), so the 1,170 policy pairs that admitted the same readers no longer build two lanes. A
  trunk re-derivation after a removal, and a trunk rebuild, ask of each replacement what its
  admission will ask (new `SecuredMemoryStore.mayAdmitDerived`: attachment, scope components,
  write authority, WRITE, ownership and PII REJECT) before retiring anything; under PII REJECT a
  replacement narrating a claim stored before REJECT threw after the trunk it replaced was retired,
  failing the DELETE after it was applied. Tests: `AccessPolicyMeetExhaustiveTest
  .twoPoliciesShareAGroupExactlyWhenTheyAdmitTheSamePrincipals`, `TierSplitsByAccessTest
  .twoPoliciesAdmittingTheSameReaderShareOneLane`, `.aTierLeavesAnotherTiersSummariesAloneOverASharedSegment` and
  `.aSummaryOutsideTheTiersNamespaceWiderThanItsSourcesIsStillSwept`,
  `TierPiiRaiseStaysInItsSectionTest`, `TrunkRederivationAsksWhatAdmissionAsksTest`,
  `TierBuildBackoffTest`. Not changed: the burst of re-condensation the sweep can leave for one
  request (#633 item 1).

- `memory --rerank VALUE` with a space no longer misreads VALUE (#626). A bare `--rerank` followed by
  `on`, `off`, `yes`, `no`, `1` or `0` is refused with a usage error (exit 2) naming
  `--rerank=VALUE`; before, `recall --rerank no` took `no` as the query and ran with rerank on, and
  `--rerank on QUERY` said only "Unmatched argument". A padded `true`/`false` (`" false"`,
  `"false\r"`) is refused the same way. An exact separate `true`/`false`, and a query after a bare
  `--rerank`, are read as before. The native image registers the new preprocessor for reflection;
  `NativeReflectionRegistrationTest` checks that every converter, preprocessor and completion class
  the parser creates is registered. A retrieval setting refused against a `--server` now names in
  its remedy every source that sets the key (flag, variable and profile), not only the one that won.
  Tests: `RetrievalSwitchesTest.aSpaceSeparatedRerankValueIsRefusedNotReadAsTheQuery`,
  `RemoteBackendTest.theRetrievalRefusalNamesEverySourceThatSetsTheKey`,
  `ShellCommandTest.everyRetrievalOptionTheShellWasStartedWithIsInheritedByALine` (shell inheritance
  of `--rerank`, `--rerank-difficulty-gate` and `--intent-gate`, which only `--fusion` had).
- The broken-server e2e run shows the PUT and DELETE halves of #175 red, not only the GET (#598).
  `BrokenServerTest` also runs `07-isolation-users-and-tenants.yaml`, the dedicated #175 scenario:
  a pass-through control, then one run per fault. A scenario stops at its first failing step, so
  `FaultProxy` gains `BY_ID_PUT_IGNORES_CALLER` and `BY_ID_DELETE_IGNORES_CALLER`, each the #175
  rewrite on one method. Under the whole defect 07 fails at step 3 (GET, 200 with grace's text),
  under the PUT fault at step 7 (200), and under the DELETE fault at step 9 (200); each run rewrote
  exactly the one request that failed, and the three outcomes are committed under
  `memory-e2e/src/e2eTest/resources/broken-server/`. The fault no longer adds a `userId` to a by-id
  request that named none: such a request is forwarded unchanged, as the route refuses it before any
  lookup. The rewrite log states a PUT's body change instead of repeating its query. Test code only.
  `FaultProxyTest.aRequestNamingNoUserIsLeftAloneSoTheRouteStillRefusesIt`,
  `FaultProxyTest.eachOneMethodFaultRewritesThatMethodOnly`,
  `FaultProxyTest.theRewriteLogStatesWhatChangedTheQueryOrForAPutTheBody`,
  `BrokenServerTest.theUsersAndTenantsStoryFailsAtTheCrossUserGetPutAndDeleteEachWithItsHalfOfIssue175`.
- memory-mcp's `McpMemoryServer` acts for one user (#610). It registered the projection resources
  of jordan, alice and bob in one process and served tool calls for whatever `userId` they named, so
  any client read and wrote all three users' memory. The constructor is now `McpMemoryServer(memory,
  tenant, user)`: the server registers only that user's resources, reads them as that user, and
  refuses a tool call naming another `userId` as an error result (`Not permitted: ...`) before it
  runs, as memory-mcp-server does. **Breaking** for library callers: `McpMemoryServer(memory,
  tenant)` is removed. `McpMemoryServerTest.aClientOfTheServerReachesOnlyTheUserItIsBoundTo` (a
  stock MCP client over stdio, with alice's memory seeded beside the bound user jordan's).
- `AccessPolicy.narrowest` is a meet (#628). Whoever the evaluator admits to the access of a
  record that restates others (a tier section, arc or global summary, or a claim trunk), for any
  permission, it now admits to every source too. Before, a PRIVATE or SHARED source met with a
  SEGMENT one kept its owner or grantees, who need not act for the segment's subject: an agent
  named in a grant, or an agent with the owner's id acting for someone else, could read the
  segment sources' text through the derived record. The meet takes the highest sensitivity
  (PUBLIC no longer rounds up to INTERNAL) and the narrowest of tenant, segment and nobody. It
  keeps a named principal only with the permissions every source gives that id. A segment source
  gives the subject every permission and gives any other id nothing, since an id alone does not
  say whom it acts for. `narrowest` now takes the segment's subject
  (`narrowest(policies, scopeId)`), and every source must lie in the derived record's tenant and
  segment. A tenant-wide meet carries no grants, since it already admits everyone everything, and
  grants are ordered by grantee, so the meet of one policy is the meet of that policy repeated
  and policies that differ only in grant order meet in one. The meet of identical policies admits
  exactly who the policy admits. Another owner's
  PRIVATE record met with a segment record is readable by no one, and the new
  `AccessPolicy.admitsNoOne()` reports that. Claim trunks are narrated per access group, the
  same rule as the tier below, in both `Memory.rebuildTrunks` and
  `ClaimTrunk.rederiveCiting`. One restricted claim therefore gets a trunk of its own and never
  takes its entity's open claims out of theirs. A rebuild neither retires nor writes a trunk the
  curator may not write, so such a trunk stays current; it used to throw at that trunk after
  retiring others, leaving them with no replacement. Re-deriving after a removal still retires
  every trunk that cites the removed claim, since it restates what was removed. It leaves out a
  replacement the caller may not write (only a trunk from before this change, over open claims and
  another owner's, has one) and counts it as not admitted, rather than refusing part way after the
  caller's removal succeeded. It names each one in its result (`Rederived.leftOut`), and the
  facade logs it at WARN. Records written with the old,
  wider meet before this change are not migrated here; that is #629. Tests:
  `AccessPolicyMeetTest` (18 policies against 14 principals, every pair and triple, all four
  permissions; the subject's own records; the meet of a meet is itself; `admitsNoOne` is exact),
  `AccessPolicyMeetExhaustiveTest` (480 policies against 194 principals: every pair and 20,000
  sampled triples to quintuples never widen; the meet of one policy is exact),
  `TrunkInheritsItsClaimsAccessTest`, `ClaimTrunkTest`.
- The consolidation tier condenses by access group (#630, owner decision). A section condenses
  only sources that share one access policy, an arc only sections of one group, and each group has
  its own global summary, as compaction folds split by access after #611. One owner-private
  episode among a segment's episodes used to share a section with them. That section, its arc and
  the global were PRIVATE to the episode's owner, and under the meet above they would be readable
  by no one. Now the segment's sections, arcs and global
  stay readable by the segment, and the private episode is condensed only with records of its own
  policy. The section size, the order (#282) and the session rule apply within each group. Removal
  paths keep the grouping: a re-derived section or arc keeps only its own group's members. A mixed
  section or arc that a store holds from before this change is retired when a source under it is,
  and what it held is condensed again within its own groups. Restoring a tier from the store files
  each summary under its sources' access group, worked out from what it condenses, so a restart
  writes nothing new. At start, a tier sweeps any current section, arc or global whose sources span
  access groups, or whose access is wider than they share, as a tier before this change wrote with
  main's meet: it is retired, and what it held is condensed again within its own groups, in arrival
  order. A summary is judged by the sources under it, followed down through the summaries it
  names even when those are no longer current. The sweep retires the highest level first, so one
  that stops part way never leaves an arc or global over a summary it retired, and the next start
  finishes it. A swept summary closes at the latest instant the store recorded anything, never at
  a record's future valid-from. A store holding such summaries pays that summariser work once. A summary stored narrower
  than its group (its own text raised its sensitivity) is kept. `globalSummaryId()` answers one
  global however the tier was built: a group the segment reads before one it does not, then the
  lower sensitivity. Behaviour change:
  a segment with records of several access policies now has one global per policy rather than one
  overall. Tests: `TierSplitsByAccessTest` (all levels readable with one private episode,
  retirement within a group, no churn on a second flush or a restart, session order within a group,
  a mixed legacy section and a mixed legacy arc; summaries written with main's meet; one group stored
  wider or narrower; a tenant policy with grants across a restart; `globalSummaryId()` across a
  restart), `SummaryAccessTest` (one owner-private record
  among 64 leaves no level readable by no one).
- Homebrew and Scoop install the published asset as `memory` (#615). The formula installed `memory`
  from a download named `memory-<tag>-darwin-aarch64`, and the manifest's `bin` named `memory.exe`
  for a download named `memory-<tag>-windows-x86_64.exe`; Scoop's autoupdate URL dropped the tag's
  `v`. The formula now installs the asset under `memory`, the manifest saves the download as
  `memory.exe` (`#/memory.exe`), and autoupdate fetches `v$version` with its hash from that
  release's `checksums.txt`. `packaging/render_templates.py` fills both templates from a tag and
  `checksums.txt`, refusing a missing asset or an unfilled placeholder;
  `packaging/test/test_templates.py` checks the result against the asset names the native-image
  workflow publishes, and runs in the packaging workflow, now also on pull requests that touch
  packaging. The renderer is not yet part of the release; publishing is #405 and #406. The
  jsvml/sleef library nativeCompile writes beside the image stays unshipped: no caller reaches a
  transcendental lane-wise operation, a failed load would fall back to Java, and the image is built
  with Vector API intrinsics off (`packaging/native/README.md`, which also says what is untested); the
  test fails if the effective intrinsics setting is not off while the image ships alone.
- Compaction folds no longer widen access (#611). Without per-owner folding (the default while
  agent memories are not private), `consolidateOlderThan` folded episodes of different access
  policies into one summary written with the default policy (SEGMENT, INTERNAL, no owner): three
  CONFIDENTIAL episodes and a default one became one INTERNAL summary, and episodes PRIVATE to one
  owner became a segment-readable summary. Folds now partition by access policy in both modes, as
  deduplication already did (#526), and each summary carries `AccessPolicy.narrowest` of the
  episodes it folds. A partition below `minimumToFold` stays unfolded, so a segment of mixed access
  can fold fewer episodes than before. The `refusedByPolicy` javadoc now says that, folding per
  owner, it can be true while other owners folded. `CompactionPerOwnerTest`.
- Native image (#509): the workflow builds and smoke-tests `windows-x86_64` beside `linux-x86_64` and
  `darwin-aarch64`, runs the smoke test against the image copied alone into its own directory, and
  on a version tag attaches the three images to a draft GitHub release (published by hand per
  RELEASE-RUNBOOK.md step 5) as `memory-<tag>-<os>-<arch>` (`.exe` on Windows) with a
  `checksums.txt`. There is no Intel macOS image (owner decision): no GraalVM 25 release builds
  darwin-x86_64, so `install.sh` refuses an Intel Mac with exit 2 and the Homebrew formula requires
  Apple Silicon. `check-executable.py` reads Windows PE headers too; `test_check_executable.py`
  shows each format's executable passing and its shared library failing.
- The consolidation tier's section order is a switch (#282, ledger C14):
  `memory.server.consolidation.order` = `arrival` (default, unchanged), `event-time` (the tier holds
  a window of section-size x arc-size sources and cuts the earliest by `occurredAt` first) or
  `session` (as event-time, and a section never crosses a session, read from the record's scope or
  its `sessionId` metadata); `rebuildPending` (#488) cuts the same way under both. An unknown
  value stops the server, naming the property. `Consolidation.order(Order)`; reported as
  `consolidationOrder` on `/api/v1/config`. Measured only by the deterministic leg
  (`benchmark-results/2026-12-05-282-event-time-sections`); the judged leg is not run.
  `ConsolidationOrderTest`, `AblationTest`, `ConsolidationOrderHttpTest`,
  `ConsolidationOrderSessionHttpTest`, `ConsolidationOrderStartupTest`, e2e
  `171-consolidation-event-time-order` (arrival, event-time and session).
- A consolidation tier offered an instant earlier than its current global's no longer throws when
  it supersedes that global (#279, #282): the revision is written at the later instant.
  `ConsolidationTest.aGlobalRefreshAtAnEarlierInstantSupersedesWithoutThrowing`.
- The legacy summary rebuild retires its summaries as one batch (#581): one hold of the write lock and
  one read of the journal, however many summaries it keeps. Before, the refusal check read the whole
  journal once per kept summary while holding the write lock. A kept summary's refusal is now also
  written again when this run re-derived other sections than the last refusal named; a run that
  re-derives nothing writes nothing new. `MemoryStore.retireByCompactionOnce` replaces the
  `refuseOnce` overload of `retireByCompaction`.
- Spring AI Session: semantic `conversation_search` through `searchEvents` (#443).
  `SemanticSearchSessionRepository` wraps any `SessionRepository` and overrides only
  `searchEvents`: keyword matches first, exactly Spring AI's reference answer (`EventQuery.apply`),
  then the other messages the query admits (message type, `since`, not synthetic) whose embedding's
  cosine similarity to the keywords' reaches a floor, most similar first, cut to the query's page
  within `EventQuery.MAX_MATCHES`. Off by default: within an enabled module
  (`integrallis.memory.session.enabled=true`),
  `integrallis.memory.session.semantic-search.enabled=true` makes it the primary
  `SessionRepository` over the memory repository, and needs an `Embedder` bean and
  `integrallis.memory.session.semantic-search.min-similarity`, which has no general default.
  The frozen published-data comparison in `benchmark-results/2026-12-25-session-search` found
  no consistent improvement in its primary ANY mode; ALL sensitivity results are separate. With a semantic channel that finds nothing it passes Spring AI's
  contract unmodified. `SemanticSearchSessionRepositoryTest` (including through
  `SessionRecallTools.conversationSearch`), `SemanticSearchDelegationContractTest`,
  `SemanticSearchAutoConfigurationTest`.
- Spring AI Session: capture from the session event log; memory's actions as custom events
  (#446). Within an enabled `memory-spring-ai-session` (`integrallis.memory.session.enabled=true`;
  nothing happens otherwise), `SessionEventCapture` is a `SessionServiceDecorator` that Spring AI's
  `SessionServiceAutoConfiguration` applies to the `SessionService` it builds: every message event
  the service appends (messages, tool calls, tool results) is appended to the session's working
  memory once the append succeeded, through the facade as the session's owner, each event at most
  once ever (the #445 ledger) and nothing from before an erasure. A capture that fails is logged and
  counted (`captureFailures()`), never failing the append. The hand-off from the capture advisor is
  decided per call (`ConversationCaptureAdvisor.CapturedElsewhere`, two-phase): a call whose chain
  holds Spring AI's `SessionTurnAdvisor` is deferred, and the advisor records it after the call
  unless the session path captured that call's own user turn (matched by the event id Spring AI
  stored it under, so concurrent calls on one conversation never claim each other's; what the
  hand-off remembers is pruned when a session is deleted or expires); a client that uses only the capture advisor, or
  session advisors on a service memory does not decorate, is captured by the advisor. A failed
  model call marks the user turn captured from the log failed (#296).
  `integrallis.memory.session.capture.enabled=false` hands capture back to the advisor. Recall and
  promotion are written into the session log as `MEMORY.RECALL` (query, segment, injected ids and
  ranks; the secured recall API returns no scores) and `MEMORY.ADMIT` (the promotion's counts;
  promotion reports no ids) events, which `getEvents` returns and `getActiveMessages` and the
  model's prompt never hold. `MemoryRecallAdvisor.RecallListener` is a new builder option, called
  once a call returns and auto-configured from any such bean; `SessionPromotion.promote(sessionId)`
  is the integration's promotion entry point. Without those beans nothing changes for
  `memory-spring-ai` users. `SessionCaptureTest`, `SessionCaptureReviewTest`,
  `CaptureHandoffAndRecallListenerTest` (every supported Spring AI line).
- Spring AI Session: compaction forwards what it drops into working memory (#445).
  `ForwardingCompactionStrategy`, test-only since #43, is production code in
  `memory-spring-ai-session`: it delegates to the application's `CompactionStrategy` and appends
  every covered message event (messages, tool calls as `tool call <name> <arguments>`, tool results
  as `tool result <name>: <data>`) to the Spring AI session's working memory, its turn id the
  event id, so promotion records the events in `wm.sourceTurns`. Synthetic summary events are not
  forwarded. Each event is forwarded at most once, ever: a persistent ledger kept with the session
  in `MemorySessionRepository` records every event taken, so a cleared, folded or expired
  working-memory session or a forgotten turn never brings a turn back; nothing the Spring AI log
  held before an erasure of the segment is forwarded; turns are written through the facade
  (`Memory.append(who, …)`), as the session's owner, and nothing is written for a session an
  erasure deleted while its events were being decided. `Memory.Builder.erasureStep` and
  `Memory.Builder.purgeStep` (memory-facade) register a store beside the facade before the build
  resumes erasures: the erasure step runs inside every erasure and is that store's restore guard
  (a pass and a roll-forward re-run it, and one that throws leaves the erasure `BEGUN`); the purge
  step rewrites the store in every pass, which certifies nothing `PURGED` unless it succeeded.
  `SessionErasure.register` puts `MemorySessionRepository.eraseSegment` (delete the erased
  principal's sessions, compact at once when any was removed) and `compactStore` there;
  memory-spring-ai's new `MemoryBuilderCustomizer` beans let the auto-configuration do it on the
  `Memory` bean's builder. Each session is stamped with its owner's segment erasure epoch when
  first stored (bound through the new `Memory.Builder.onBuilt`), and the erasure step removes only
  sessions stamped below the erasure's epoch, whatever any clock says, so a session the principal
  opens afterwards survives every later pass and restart (sessions stored before a memory was
  bound fall back to the repository's clock). One repository serves one memory: a second memory
  registered on it is refused, its erasures fail uncertified, and the auto-configuration stops the
  context naming both beans. An erasure step or restore guard that finds a session stamped above
  the memory's current epoch fails rather than guess (the stores disagree: a memory without a data
  directory across a restart, or one restored older than the session store), so the erasure stays
  uncertified. A restore guard that fails on start is logged and
  counted (`ErasurePurge.guardFailures()`, reported as `erasure.guardFailures` on
  `/api/v1/config` and in memory-server's start-up line) instead of failing the build; every
  guard still runs, a `PURGED` erasure whose guard failed is recorded pending again so the next
  pass retries it, and a `BEGUN` one stays `BEGUN`. With the session module enabled, every
  `Memory` bean whose builder did not call `SessionErasure.register` stops the context, naming the
  bean. A session delete compacts every 64 deletes (a count kept in the store) and on close rather than each time, so a plain delete is
  not a privacy delete (erasure is); only session-record writes count towards the 50,000-write
  compaction.
  `SessionScopes.principalOr` names the working-memory session: the session's principal in the
  repository's tenant, or `integrallis.memory.subject`. The `CompactionForwarding` bean wraps a
  strategy where the application configures compaction; nothing is wrapped on its own.
  `ForwardingCompactionStrategyTest` drives Spring AI's `SessionAdvisors` loop: a fact said only
  in a dropped turn is recalled by `MemoryRecallAdvisor` after consolidation with the wrapper and
  not without it. `CompactionForwardingAutoConfigurationTest`.

- Two further fusion inputs and per-signal `explain` (#68, #71), each switch off by default and
  unmeasured. `memory.server.retrieval.temporal-window` (`RetrievalSettings.withTemporalWindow`):
  `TimeWindowParser` reads a time window from the query with fixed English rules, no model
  (dates, months, years, `yesterday`, `last week`, `the past three months`, `two weeks ago`,
  `last Saturday`), and the memories whose event time falls in it, ranked by cosine similarity to
  the query, are fused as one more ranking; a memory with open validity counts by its start, a
  closed one by overlap. `memory.server.retrieval.entity-boost`
  (`RetrievalSettings.withEntityBoost`): `EntityIndex` matches the entities memories were admitted
  with (the `entities` metadata a REST write or session extraction stores) on whole words in the
  query, and the memories naming them, each scored `0.5 / (1 + 0.001 (n - 1)^2)` per entity with
  `n` the memories naming it, are fused as one more ranking. Both read the segment's records on
  each recall (no persisted index), and a query naming no window or no indexed entity adds no
  ranking. `/api/v1/config` reports `temporalWindow` and `entityBoost`, and `retrieval` names
  each when on; a non-default `fusion` is accepted with either on in a one-retriever mode. A
  search with `explain: true` returns each result's `explain`: `signals` (each channel that
  ranked it, `semantic`, `lexical`, `source-semantic`, `source-lexical`, `temporalWindow`,
  `entity`, and `fusion`, as `{rank, score}`) and `window` when one was read; without the field
  the response is unchanged. Facade: `Memory.recall(..., RecallTrace)` and `Memory.recallWithManifest(..., RecallTrace)`; the trace is #519's `RecallTrace`, which also records the manifest's exclusions. The CLI's `recall --explain` (embedded and remote) and the MCP
  `memory_search` tool's `explain` argument (off by default) report the same `explain` for the
  results served. Not done: relative-date normalisation at ingest, entity embeddings, and the
  budget-matched benchmark arms. On the first 20 LongMemEval-S temporal-reasoning questions the
  parser reads a window from 1 (`TimeWindowParserTest`). `FusionListsRecallTest`,
  `FusionListsFacadeTest`, `FusionListsOnHttpTest`, `FusionListsOffHttpTest`, e2e scenarios
  210-213.
- The projection fixture is checked against the real `okf validate` binary, not only its port
  (#13). Tests download `okf-agent-memory` release `v0.7.2` (MIT; tag = commit `d0139dc`, the
  commit `OkfValidator` ports), verify the asset's SHA-256 against the pinned `checksums.txt`
  digest, and fail on a mismatch of a download or a cached file; offline and uncached they skip
  with the reason, except under `MEMORY_REQUIRE_OKF_BINARY=1`, which CI sets (with a cache keyed on
  the pinned digest)
  (`PinnedOkfBinary`, test sources only, cached under `memory-core/build/okf-validator/`; never
  packaged). The fixture passes `okf validate --strict --drift` clean; every broken copy the port
  must catch, the tool reports in the same list; an export of the pinned example bundles passes,
  and an export of the edge bundle gets only the documented superseded-verification gate finding
  the port does not raise (`docs/okf-import.md`). `ProjectionFormatTest`,
  `OkfBinaryConformanceTest`.
- The projection's write path is reachable (#15, #18, #26). `memory sync [DIR]` (default
  `.memory`) turns edits to a projection directory into admissions with the authority `FILE_EDIT`
  and the file's path as writer, embedded or against a server; `memory sync --watch` syncs again
  whenever the files change (a digest compared every `--interval` ms, default 1000). `memory init`
  prepares a repository: `.memory/`, its `.gitignore` line and the generated `AGENTS.md` block.
  `Memory.syncProjection(who, scope, dir)` applies the write path as a principal, held to the
  checks a `remember` is (`SecuredMemoryStore.admissible`, `viewOf`) and rendering only what the
  principal may read. `POST /api/v1/projection/sync` is off unless
  `memory.server.projection.write-back` (`MEMORY_PROJECTION_WRITE_BACK`, default false; 409
  otherwise), reported as `projection.writeBack` in `/api/v1/config`. Two write-path defects are
  fixed with it: a memory admitted after the last render (no file yet) was read as a deleted file
  and retracted by the next sync; now only a file the last render listed in `index.md` counts as
  deleted. And an edit of a pinned memory, or of one above `REPORTED` trust, is refused and its
  file restored (#549), as its deletion already was (#490), through
  `MemoryStore.editRefusal`. Review of #606: the directory is treated as untrusted input. Symbolic links
  are never read, written through or followed (a link at a file's place is a refused change naming
  it; a symlinked `history/` refuses the sync; remote `memory sync` refuses a directory holding one);
  the whole directory is checked before anything is admitted; hidden files are ignored; a file
  changed while a sync runs is left for the next one; `--watch` reports a failed sync and keeps
  running; `memory.server.projection.max-files` (default 20000, `projection.maxFiles`) bounds the
  route (413). A retraction's detail is `retracted: listed in index.md, file missing`, so a deletion
  arriving in a commit to the shared projection is visible (owner decision 2026-12-06: the
  projection stays committed). Review round 2: the render's temporary files are created fresh
  under a random name and anything planted at a `.<name>.md…tmp` name (a link, a FIFO) is removed
  unopened, so a committed link there can no longer redirect a write; files are read once without
  following links and parsed from that text; hard links are refused; the watcher reports I/O
  errors and keeps running; the remote write-back moves a temporary file into place after
  re-checking the target. Review round 3: `memory init` refuses an `AGENTS.md` or `.gitignore`
  that is a symbolic or hard link (exit 4) and writes both through a temporary file; a replaced
  projection file keeps its mode and a new one follows the umask; only the render's own temporary
  files (`.<name>.~memory-<hex>.tmp`, older than 60 s) are cleaned up, and the generated
  `.gitignore` line names that pattern; a FIFO swapped in during a read no longer hangs it.
  `MemoryStore.editRefusal`.
- `memory mcp` serves the embedded store over MCP on stdio (#46): memory-mcp-server's tools,
  resources and guards on the store the command line opens (`--store`; refused against
  `--server`), acting for `--user`, with `--read-only`. Read-only now means write-free in
  memory-mcp-server too: every tool outside the read set (`McpMemoryServer.READ_TOOLS`) is refused
  before it runs, whatever principal or `agentId` the call names (an `agentId` call used to bypass
  the user's read-only attachment), and searches recall with `touch` false, so `memories.log` does
  not grow. memory-cli now depends on
  memory-mcp-server and the MCP Java SDK (MIT). The e2e `mcp` step takes `via: cli` to launch it.
- An authored `stale_after` can take effect at read time (#58, owner decision "read-time + one
  setting"). `memory.server.retrieval.exclude-stale` (`MEMORY_RETRIEVAL_EXCLUDE_STALE`, off by
  default) makes recall leave out a memory whose `stale_after` has come by the recall's
  valid-time instant, the instant a STALE claim would close it at, without writing anything.
  A recall `validAt` an earlier instant still serves it. Read by id, in versions or in records,
  such a memory is served with `stale: true` (others `stale: false`). Maintenance still closes it
  under `STALE` and journals that. Off, nothing changes: a passed date takes effect when
  maintenance runs, and responses carry no `stale` field. `/api/v1/config` reports `excludeStale`,
  and `authoredLifecycle` adds `recall=excludes-stale-at-read` when it is on. One setting for
  every type, because the date is the author's, per record. Library: `MemoryStore.excludeStale`.
  `AuthoredLifecycleTest`, `ExcludeStaleHttpTest`, `AuthoredLifecycleHttpTest`; e2e scenarios 230
  and 231.
- The scope items of #85 the owner chose ("all three"). Each is opt-in, reported on
  `/api/v1/config` and covered by tests through its surface.
  - **Query selector for the scoped forget.** `POST /api/v1/memories/forget/preview` takes
    `query`, with an optional `limit` (1 to 100, default 10). The CLI takes `memory forget --query
    TEXT [--limit N]`, and the library `ForgetSelector.query`/`queryLimit`.
    - It selects what recall answers the caller for the text, read without recording an access,
      combined with any type, predicate or window.
    - The dry run stays mandatory. An apply still takes only ids from it, and the certificate
      names the query.
    - `/api/v1/config` describes the selectors as `forgetSelectors`.
    - Tests: `ScopedForgetTest`, `ForgetEndpointTest`, `InterchangeCommandsTest`; e2e 235.
  - **Per-type decay as a profile setting.** A profile's optional `lifecycle.decay`, or
    `memory.server.lifecycle.decay` (`MEMORY_LIFECYCLE_DECAY`) for the adhoc profile, sets named
    types' expiry and decay (`TypeDecay`, memory-core).
    - Values: `reference` (episodic and workflow only), or `ttl`, `half-life` and `floor`; a
      `half-life` needs a `floor` above 0. Durations read back in ISO form (`P7D` as `PT168H`). See
      `docs/profiles.md`.
    - Empty by default. Nothing decays, and a profile without the section keeps its YAML and hash.
    - `/api/v1/config` reports `profile.lifecycle.decay` and each type's `type.<id>.ttl` and
      `type.<id>.forgetting`.
    - Tests: `TypeDecayTest`, `ProfileLoaderTest`, `LifecycleDecayHttpTest`,
      `LifecycleDecayDefaultHttpTest`; e2e 251.
  - **"Strengthen on repetition" as an admission counter.** Set with
    `memory.server.admission.repetition-counter` (`MEMORY_ADMISSION_REPETITION_COUNTER`, off by
    default; library `MemoryStore.repetitionCounter`).
    - An exact duplicate is still not written. The memory it repeats counts it in
      `memory.repetitions` and `memory.repeatedAt` (`Repetitions`).
    - Both keys are outside the content hash and reserved to the engine
      (`EngineProvenance.RESERVED_KEYS`).
    - Under a decaying type, a memory repeated n times decays with n+1 times the half-life, from
      its last repetition. The multiplier saturates rather than overflowing.
    - An update (`PUT`) is a new version and starts a fresh count, even with the same text.
    - Unmeasured: neither dataset records repeated statements.
    - `/api/v1/config` reports `repetitionCounter`.
    - Tests: `RepetitionCounterTest`, `RepetitionCounterHttpTest`; e2e 237.

- **Behaviour change: secrets are redacted on write, on by default** (#463; owner decision: redact
  on write, approved as a user-visible default). Before a memory or a conversation turn is stored,
  each secret `SecretRedactor` finds is replaced by a typed placeholder: `[REDACTED:aws-key]`,
  `aws-secret-key` (named by `aws_secret_access_key=`), `github-token`, `anthropic-key`
  (`sk-ant-` plus 32 or more), `openai-key` (`sk-proj-`/`sk-svcacct-`/`sk-admin-`, or `sk-` plus 32
  or more base62), `stripe-key` (`sk_live_`/`sk-live-`/`rk_test_` and the like), `slack-token`
  (`xoxb-`/`xoxp-`/`xoxa-`/`xoxo-`/`xoxs-`/`xoxr-`), `google-api-key` (`AIza` plus 35),
  `huggingface-token` (`hf_`), `gitlab-token` (`glpat-`), `npm-token` (`npm_`), `private-key` (a
  PEM block, to its END line or to the end of the text), `jwt`, and `high-entropy-token` (40 to 128
  token characters mixing upper case, lower case and digits, at least 4 bits of Shannon entropy per
  character, class runs averaging under 2.5 characters, less than half in word-like runs; never
  inside a `data:` URI or an `sha256-`/`sha384-`/`sha512-` integrity hash, and never base64 that
  decodes to at least 90% printable ASCII). A run is split at `=` and `/` and each segment of 40 or
  more is tried first, so a key after `api_key=` or as a URL's last segment is replaced and its
  name kept. Identifiers with digits, base64-encoded text and GraphQL relay ids at any length,
  base64 over 128 characters, object-store paths, playlist ids, wallet addresses, git SHAs, UUIDs,
  ULIDs and ObjectIds are left alone (`SecretRedactorTest`). Until now a pasted key was stored at `INTERNAL`
  and served verbatim by recall, get and records to every reader of the segment. The rewrite runs
  where the PII policy runs (`SecuredMemoryStore`), on the content and on every metadata value
  (subject, object, topics, entities, any caller metadata) except the keys only the engine writes
  and the keys that name records by id (`SecuredMemoryStore.redactsMetadataKey`: a redacted link
  would break silently), before the text is embedded; a stated
  claim's subject and predicate are redacted before they are keyed, since keying lower-cases them.
  So REST, MCP, the CLI and the facade are covered. On the sessions tier
  (`WorkingMemorySessions.turnRedactor`, installed by the facade) it covers turns over REST and MCP,
  the Spring AI and LangChain4j adapters, a saved session's summary, data and staged memories, and
  staged memories at promotion. An OKF import refuses a concept carrying a secret, as it refuses any
  concept the admission checks would rewrite. Switch: `memory.server.secrets.redact`
  (`MEMORY_SECRETS_REDACT`, default `true`) and `Memory.builder().secretRedaction(boolean)`.
  `/api/v1/config` reports `credentialRedaction` (`on`/`off`) and `credentialsRedacted` (since
  start; a turn a framework sends again in its next window is counted once). A low-entropy password
  in prose, a lower-case hex key and a token over 128 characters are not detected. Text stored
  before this change is not rewritten. `SecretRedactorTest`, `SecretRedactionFacadeTest`,
  `SecretRedactionSwitchTest`, `SessionTurnRedactionConformanceTest`, `SecretRedactionHttpTest`,
  `SecretRedactionOffHttpTest`, `SecretRedactionMcpTest`, `SecretRedactionCliTest`,
  `SecretRedactionSpringAiTest`, `SecretRedactionLangChain4jTest`, scenarios 225 and 72-ent-13.
  `aws-secret-key` (named by `aws_secret_access_key=`), `github-token`, `anthropic-key`,
  `openai-key` (any `sk-` key with a digit, such as `sk-live-...`), `private-key` (a PEM block, to
  its END line or to the end of the text), `jwt`, and `high-entropy-token` (32 or more token
  characters mixing upper case, lower case and digits, switching between them at least every four
  characters; hex hashes, UUIDs, paths and identifiers are left alone). Until now a pasted key was
  stored at `INTERNAL` and served verbatim by recall, get and records to every reader of the
  segment. The rewrite runs where the PII policy runs (`SecuredMemoryStore`), before the text is
  embedded, so it covers REST, MCP, the CLI and the facade, and on the sessions tier
  (`WorkingMemorySessions.turnRedactor`, installed by the facade), so it covers session turns over
  REST and MCP, the Spring AI and LangChain4j adapters, and staged memories at promotion. An OKF
  import refuses a concept carrying a secret, as it refuses any concept the admission checks would
  rewrite. Switch: `memory.server.secrets.redact` (`MEMORY_SECRETS_REDACT`, default `true`) and
  `Memory.builder().secretRedaction(boolean)`. `/api/v1/config` reports `credentialRedaction`
  (`on`/`off`) and `credentialsRedacted` (since start; a turn a framework sends again in its next
  window is counted once). A low-entropy password in prose is not detected. Text stored before
  this change is not rewritten. `SecretRedactionFacadeTest`, `SecretRedactionSwitchTest`,
  `SessionTurnRedactionConformanceTest`, `SecretRedactionHttpTest`, `SecretRedactionOffHttpTest`,
  `SecretRedactionMcpTest`, `SecretRedactionCliTest`, `SecretRedactionSpringAiTest`,
  `SecretRedactionLangChain4jTest`, scenarios 225 and 72-ent-13.
- A record's invalidation claims are bounded (#503; owner decision: refuse the next claim). Each
  REST `DELETE` of a retired memory landed one more `RETRACTED` claim, and a library caller could
  keep adding retroactive claims, each growing the record and the vectors `_claims` column (about
  280 KB at 10,000 claims). `memory.server.claims.max-per-record` (`MEMORY_CLAIMS_MAX_PER_RECORD`,
  default 64; `MemoryStore.maxClaimsPerRecord`) refuses the claim that would take a stored record
  past it with `MemoryStore.ClaimLimitException` (409 over HTTP, naming the limit and the setting)
  and changes nothing. A claim the record already holds is not refused. `/api/v1/config` reports
  `claimsMaxPerRecord` and `claimLimitRefusals` (since start). At 64 the worst case, every claim
  retroactive, is a 1,793-byte `_claims` column (`ClaimsColumnAtTheLimitTest`). A new record (an
  import) keeps the claims it brings. `ClaimLimitHttpTest`, `ClaimLimitTest`, scenario 220.
- Spring AI Session on memory's store (#444). A new published module, `memory-spring-ai-session`,
  compiled against Spring AI 2.1.0 (the line that introduced the Session API; `memory-spring-ai`
  stays on its 2.0 baseline). `MemorySessionRepository` implements
  `org.springframework.ai.session.SessionRepository` over memory-store-embedded's `DocumentStore`
  and passes Spring AI's `AbstractSessionRepositoryContractTests` (`spring-ai-test` 2.1.0,
  unmodified) over the in-memory and the file-backed store. A repository is bound to one memory
  tenant: no session, principal or event id of one tenant is readable, appendable or deletable
  from another over the same store. `principalOf`/`scopeOf` map
  `SessionAttributes.PRINCIPAL_NAME` onto memory's `Principal` and `MemoryScope`. An append writes
  its events before the session record that commits them, so a crash mid-append leaves nothing
  visible; an event id is taken by one session of a tenant only, under concurrent appends too; a
  delete or an expiry sweep compacts the store, so the session's words leave a file-backed log.
  Opt-in (owner decision 2026-12-06): only with `integrallis.memory.session.enabled=true` does
  `MemorySessionAutoConfiguration` register it as the application's `SessionRepository` (under
  `integrallis.memory.data-dir`/`spring-ai-session` when a data directory is set, in memory
  otherwise; an application's own repository is kept); without it nothing is registered and an
  application's JDBC or other repository is untouched. Enabled, Spring AI's `SessionServiceAutoConfiguration` builds the
  `SessionService` on it with the expiry `spring.ai.session.time-to-live` sets. Nothing schedules
  `deleteExpiredSessions`, as in Spring AI. New CI compat cell. `InMemorySessionRepositoryContractTest`,
  `PersistentSessionRepositoryContractTest`, `MemorySessionRepositoryTest`,
  `MemorySessionAutoConfigurationTest`.
- Security hardening (#610): `MemoryResources.read` takes the user (and agent) the surface is bound to,
  and a resource uri naming another user or tenant reads as nothing. It used to take the user from
  the uri. memory-mcp-server passes its bound user, the REST projection route the user it resolved,
  and memory-mcp's multi-user `McpMemoryServer` reads each resource only as the user it registered
  it for. That server still registered several users in one unbound process; binding it to one
  user is the later #610 entry above. **Breaking** for library callers: `read(uri)` and `read(uri, agentId)` are replaced by
  `read(uri, userId, agentId)`.
- **Security fix:** a write under the id of a record the writer may not reach no longer replaces
  that record (#613). The store keys a record by its segment and id only, and admission compared
  ids only within the writer's view, so under agent privacy an agent remembering (or superseding
  into) the id of another agent's private record replaced it, gone from current memory and from
  history. The same happened to a record private to another user, or above the writer's clearance.
  Admission (`MemoryStore.admit`, `admitForSupersession`, and with them `Memory.remember`,
  `SecuredMemoryStore.admit`, session promotion, task settlement, the OKF import and projection
  write-back) and `supersede`'s replacement now refuse such a write with
  `AdmissionDecision.Refused`, reason `the id '<id>' is already in use`
  (`MemoryStore.idInUse`, the words projection write-back already used for a visible id), at the
  point the decision would write: a write that stores nothing (an exact duplicate, a quota
  refusal) answers as it does for a free id, and a refused supersession closes nothing. The answer
  names no owner and is the same for an id the writer reads through a grant but may not write. Over
  REST a refused write is the 403 every refused admission gets. The refusal's journal line names
  the id, so it is shown only to principals who may read the record holding it, and to the agent
  that wrote the candidate (the line names it), so an agent sees its own refusal whether it may read
  that record or not; a user's or service's refusal line names no writer, and only the record's
  readers see it. The
  engine's `write` now throws rather than replace a record outside the caller's view, should a path
  reach it without the check. A promoted session memory's id (`x-...`) now mixes in the agent when
  the staged memory has one, so two agents saying the same words keep a record each instead of one
  agent's promotion being refused (which would tell it another agent said them); memories with no
  agent keep the id they had, and when the id that named no agent already holds a record of the
  same agent (a store written before this), that id is reused, so the same words are not stored
  twice. The refusal still tells the writer the id is taken, which a write
  that succeeds would not; the store cannot both refuse and keep that from the writer. Tenants
  never collided (keys name the tenant). `HiddenIdCollisionTest` (memory-facade),
  `HiddenIdCollisionHttpTest` (memory-server), e2e scenario 250.
- Supersession can be scoped to memory types (#39, code part).
  `memory.server.admission.supersede-types`, or the optional profile key
  `admission.supersede-types`, is a comma list of type ids; a claim of a listed type retires the
  incumbent on its key, and a claim of any other type is stored beside it
  (`MemoryStore.typeConflictBearing`, installed by `ProfileApplier.afterBuild`). Empty, the
  default, is every type, as before; a profile without the key loads unchanged and keeps its
  `profileHash`, and one that sets it enters the hash. An unregistered type, an empty list entry,
  or a scope with `supersede=false` stops the server. `/api/v1/config` reports `supersedeTypes`
  (`all` when unscoped) and `profile.admission.supersede-types`; a profile that discards the
  property names it in `profile.overridden`. Unmeasured: the AR and CR arms that gate a scoped
  default have not run, so no shipped profile sets it. `ProfileLoaderTest`,
  `ScopedSupersessionHttpTest`, e2e scenario 239.
- A deployment profile sets the retrieval defaults, the dreaming cadence and stages, and the HTTP
  surfaces (#36). Three optional sections: `retrieval` (`mode`, `graph-hops`,
  `narrate-expansion`, `recency`, `source-channel`, `fusion`, the `memory.server.retrieval.*`
  properties), `dreaming` (`every-turns`, `every-admissions`, `on-session-end`, `schedule`, and
  `stages` as a comma list of `DreamStages.NAMES`) and `surfaces` (`tools`, `projection`). A
  section that is present must carry every key and is checked like the others, with the file and
  line; one that is left out keeps its properties in force, so every existing profile file loads
  unchanged and keeps its `profileHash`. A section the profile sets enters `profileHash`, wins over
  its properties (each one it discards is named in `profile.overridden`), and is reported field by
  field as `profile.<section>.<key>` on `/api/v1/config`, with `profile.<section>` saying
  `profile` or `properties`. New properties `memory.server.surfaces.tools` and
  `memory.server.surfaces.projection` (default `true`, as the routes always were): a surface
  switched off answers every route under it with a 404 naming its switch (`SurfaceGate`):
  `surfaces.tools` covers every agent tool route (`/api/v1/memories/tools`, and the structured and
  guarded-structured modules' tool routes when those modules are on), `surfaces.projection` covers
  `/api/v1/projection`; `/config` reports both. The memory API's "request mode ignored" warning now
  compares against the mode the server applies, the profile's when it sets one. No default
  changes. `memory.server.retrieval.recency` (and the profile's `retrieval.recency`) must be `off`
  or a number in [0, 1]; this was already a startup failure (`RetrievalSettings` requires its
  recency weight in [0, 1]), and it is now refused before the settings are built, naming the key. `ProfileLoaderTest`, `ProfileSettingsHttpTest`,
  `SurfaceToolsAcrossModulesTest`, e2e scenario 236.
- Adaptive fusion reports its gate (#12, the reporting part). `RetrievalSettings.describe()` under
  `fusion=adaptive` now reads `fusion=adaptive gate=separation(top,second,min)`, naming the inputs
  each channel's weight is derived from. `/api/v1/config` reports `fusion.gate` (the rule, or
  `off (fusion=<type>)`) and, under adaptive, the counts `fusion.gate.fusions`,
  `.channelZeroed` and `.allFlat` since the store opened (`MemoryStore.fusionGate`,
  `AdaptiveGateLog`). No recall's scores, candidate count or weights are kept or reported: they
  belong to whoever recalled, and `/config` is store-global. The ranking is unchanged:
  `AdaptiveFusion.gate` computes the weights `fuse` always used, including weight 0 for a
  single-candidate channel. Nothing changes under the default `rrf`. Unmeasured: the LongMemEval-S
  and QA-set arms have not run. `AblationTest`, `RetrievalKnobsHttpTest`, e2e scenario 216.

- A recorded recall can be replayed and compared (#523). `POST /api/v1/memories/search/replay`
  takes `{request, manifest}`: the `/search` body a manifest was recorded for (refused with 400
  when it hashes differently) and the manifest `/search/explain` returned. It re-runs the search at
  the manifest's `validAt` and `knownAt`, scores it at its `evaluatedAt`, never touches, and reads
  as the caller may read now, and answers with `results`, the replay's `manifest`, `identical` and
  `differences`: each record `MISSING`, `ADDED`, `MOVED` or `VERSION_CHANGED`, with its cause.
  `ERASED`: the segment's erasure epoch moved, and erased records never come back. `WRITTEN_IN_PLACE`:
  metadata the store writes into a record in place (a later supersession's `supersededBy`, a
  verification) changed its content hash, since known-at reads version validity, not metadata.
  `RANKING`: still readable but ranked differently, from access-time write-back (`lastAccessedAt`
  and the access count are updated in place and feed recency), a changed importance, or a
  different index build. `POLICY`: the recall policy version differs. `GONE`: no longer readable
  or no longer stored, deliberately not told apart. Writes recorded after `knownAt`, and
  retractions and supersessions recorded after it, cause no difference in which records are
  served. A replay writes nothing but journal lines dated when it ran: it runs the validator as a
  pure check (it withholds what the validator refutes, as recall does, and records no
  verification), never touches, and refuses a manifest whose `evaluatedAt` is
  in the future or which holds more than `RecallReplay.MAX_ENTRIES` (10,000) admitted or excluded
  entries (400). A record missing after the erasure epoch moved is `ERASED` only if it is no
  longer stored. A replayed request that asks for `explain` (#71) explains each result it
  serves, as `/search` does. Java:
  `Memory.replayRecall`, `Memory.compareReplay`, `RecallReplay`. The e2e runner can send a
  saved object back whole (`SavedTreeStepTest`). `RecallReplayTest`, `RecallReplayHttpTest`, e2e
  scenario 187.
- `install.sh` verifies fail-closed, takes `--sudo`, and can be tested without a release (#404).
  A release with no `checksums.txt`, an artifact it does not list, or a host with no SHA-256 tool
  used to install with a warning; each now exits 1 before anything is written, as a mismatch did
  (`openssl dgst -sha256` is accepted besides `sha256sum` and `shasum`). `--sudo` installs into
  the chosen directory with sudo (`--prefix DIR`, else `/usr/local`, since the default `~/.local`
  never needs sudo). An install directory that is not writable without `--sudo` stops the install
  with exit 3, naming the directory and suggesting `--sudo`; it never switches to another
  directory. Exit codes:
  0 installed; 1 not verified; 2 unsupported OS or architecture (the message names the supported
  ones) or a bad option; 3 any other failure (a download, the install directory, sudo; these
  exited 2 before). A release counts as having no `checksums.txt` (exit 1) only when the server
  answers 404 or a `file://` release has no such file; any other HTTP status, a server that cannot
  be reached, or a local file that cannot be read is a failed download (exit 3).
  `MEMORY_INSTALL_BASE_URL` fetches the release assets from another base URL (`file://` for a
  release copied to a local directory). A dry run no longer creates the install directory.
  `InstallScriptTest` serves a fake release over loopback HTTP and covers the install (the
  installed `memory --version` is run), each fail-closed case, the failed-download cases, both
  unsupported-platform exits and the `--sudo` plans. Its `ubuntu:latest` container test runs where
  a Docker daemon answers. `docs/install.md` documents the script; no GitHub Release exists yet, so
  there is nothing to download.
- The CLI's embedded backend reaches fusion, the reranker, the difficulty-gated rerank and the
  intent gate (#468). Four settings, resolved like `--tenant` (flag, environment, profile, default)
  and reported by `memory config` with their source: `retrieval.fusion` (`--fusion`,
  `MEMORY_RETRIEVAL_FUSION`), `rerank.enabled` (`--rerank`, `MEMORY_RERANK`),
  `rerank.difficulty-gate` (`--rerank-difficulty-gate`, `MEMORY_RERANK_DIFFICULTY_GATE`) and
  `retrieval.intent-gate` (`--intent-gate`, `MEMORY_RETRIEVAL_INTENT_GATE`): memory-server's property
  names and variables. Defaults unchanged (rrf, no reranker, gate 0, intent gate off). The server's
  rules are usage errors naming the setting: a gate without the reranker, `intent-gate=model`, an
  unknown value, a gate outside [0, 1]. The reranker is memory-server's MS MARCO MiniLM-L6
  cross-encoder (`RerankerSource`, `LazyReranker`); only its marker ships, and the weights are
  fetched and verified on the first recall that reaches the rerank stage, never with rerank off.
  Embedded `config` reports `fusion`, `intentGate`, `rerank`, `rerankModel` and
  `rerankDifficultyGate` under the server's keys. With `--server` a setting given is checked
  against the server's `/api/v1/config` as a #242 policy variable is, and refused (exit 2) when the
  server differs; the error says how to remove the setting by where it came from (drop the flag,
  `env -u` the variable, or take the key out of the profile), since `config` is refused too.
  `--rerank=BOOL` takes the server's boolean spellings, as `MEMORY_RERANK` does. The native smoke
  (`packaging/native/smoke.sh`, also run against the JVM launcher) runs a `--rerank` recall with the
  real cross-encoder; the native binary refuses `--rerank` with its reason (exit 1), because GraalVM
  cannot run the cross-encoder's Vector API loads from memory segments beside the store's shared
  arenas (the smoke showed `UnsupportedFeatureError` at the first rerank).
  `docs/cli/schema.json` gains the four global flags and variables.
  `RetrievalSwitchesTest`, `CliParityTest.aRetrievalSettingTheServerContradictsIsRefused`,
  `CliRetrievalParityTest`; `RealRerankerCliTest` is opt-in (`-Pcli.realReranker=true`).
- The agent types and predicate consolidation are reachable over REST (#40, #53, #54, #448).
  - `task`, `skill`, `decision` and `identity` records (registered with
    `memory.server.types.verticals`) take their fields through `POST /api/v1/memories` and `PUT
    /api/v1/memories/{type}/{id}` under a new `metadata` body field, accepted only for those four
    types and only with each type's own keys (`AgentTypes.fieldsOf`); anything else is 400. Their
    views are read under `GET /api/v1/views/tasks` (with `/ready`), `/skills`, `/decisions` and
    `/identity`, assembled through access control (`Memory.taskGraph`, `skillIndex`,
    `decisionLog`, `identityProfile`). The unsecured `assemble(MemoryStore, ...)` factories are
    removed; `of(records, at)` remains. No MCP tool is added.
  - `GET /api/v1/memories/predicates/consolidation?signal=domain-agreement&threshold=t` runs the
    dry run under `PredicateEquivalence.fromDomainAgreement` over the segment's own claim objects
    (`MemoryStore.proposePredicateConsolidationByDomainAgreement`). A dry run only: admission keeps
    the installed equivalence, and the threshold has no default (#53's labelled sweep has not run).
  - `POST /api/v1/memories/predicates/consolidation/review` queues a plan as a new review item kind,
    `PREDICATE_CONSOLIDATION`; `ACCEPT_CANDIDATE` on `/api/v1/review/{id}/resolve` applies it as a
    compare-and-set (409 when the segment moved, the item staying open), `DISMISS` and
    `KEEP_INCUMBENT` discard it, `KEEP_BOTH` is 400. `POST .../consolidation/{planId}/revert` undoes
    an applied plan. Queued plans are held in memory like dreamed proposals and discarded by a
    segment erasure. Only a user, or a reviewer credential with the operator role, accepts or
    reverts a plan; an agent may queue one (owner decision 2026-12-06). The authority recorded is
    the principal's (`HUMAN`), never the request's (`SecuredMemoryStore.requireNotAgent`).
    Reverting a plan no record carries is 404. `AgentTypeViewsHttpTest`, `PredicateConsolidationReviewHttpTest`, e2e
    scenarios 200-204.
- Construction record (#55): a projection's root `index.md` front matter now carries
  `memory.construction.fingerprint` (the scope's construction fingerprint, or `"none"`),
  `memory.construction.revision` and `memory.construction.since`, on disk and in the projection
  the server serves over REST and MCP alike, documented in
  `docs/projection-format.md`. `run_beam.py` and `run_longsession.py` now write the `construction`
  block into their result files like the other memory-server runners, and `check_construction.py`
  requires it of all four.
- A user-level compaction fold under agent privacy folds per owner (#574). With
  `memory.server.isolation.agent-private=true`, `POST /api/v1/memories/maintenance` with
  `consolidateType` (and `Memory.consolidate`) selected every episode in the segment and wrote one
  summary in the user's scope, so several agents' private episodes were restated in a record no
  agent owned and each agent's own view was left without them. Each agent's episodes now fold into
  a summary in that agent's scope carrying their access policy, episodes no agent wrote into a
  summary of their own, and an owner with fewer than `minimumToFold` episodes is not folded; the
  stand-in journalled for a kept source is its own owner's summary, and the owner's scope passes
  the write-policy check too. `Compaction.consolidateOlderThan` takes `perOwner`; without agent
  privacy the segment folds as one owner, as before. `CompactionFoldsPerAgentHttpTest`,
  `CompactionPerOwnerTest`, memory-e2e scenarios 240 and 241.
- Credential-bound identity, slice S1 of #458 (docs/proposals/credential-identity.md). New
  `memory.server.auth=principals` (`MEMORY_AUTH`) reads a per-principal token file,
  `memory.server.principals.file` (`MEMORY_PRINCIPALS_FILE`, JSON, mode `0600`): a token
  `mem_<keyId>_<secret>` resolves to its entry's principal, tenants, partitions, agents, sources
  and authorities, and request fields may narrow that and never widen it. A credential for one user
  cannot act as another by changing `userId` or `agentId`, reach another tenant by naming its
  `namespace`, or write under a `source` or `authority` its entry does not list: each is 403 before
  anything is read or written. The file is re-read when it changes, so revocation needs no restart;
  a change that does not load fails closed. A file that parses but is refused (permissions wider
  than `0600`, as an atomic swap under the default umask leaves it) only takes away from the
  entries in force: what it revokes, removes or changes is denied, nothing it adds is admitted,
  and a later refused file cannot restore what an earlier one took away. A file that does not parse
  refuses every token until one loads; `/config` reports `identityReloadError`. The file's
  attributes are read once per second at most (inode, modification and change time, size,
  permissions), so a `chmod 600` alone is seen. `revoked` must be a JSON boolean, the instants
  ISO-8601 strings, and a key given twice is refused. The tool catalog acts in the credential's
  tenant. With `auth=principals`, a call outside any request is refused rather than served as
  asserted. New `GET /api/v1/whoami`; `/api/v1/config`
  reports `identity`, `identityPrincipalsFile`, `callerPrincipal`, `callerKeyId` and
  `callerTenants`. `memory.server.identity` (`MEMORY_IDENTITY`) is checked against the mode. With
  `auth=token` on a bind address that is not loopback the server warns at every start that identity
  is asserted (owner decision D1). Every route builds its principal through one resolver
  (`RequestIdentity`), and `RoutePrincipalConformanceTest` refuses a principal minted from request
  fields anywhere else. `MemoryTools` and `MemoryResources` take a `ToolCallers` so the HTTP tool
  route narrows the same way. The projection sync (`POST /api/v1/projection/sync`, #15), the agent-type views
  (`/api/v1/views/*`, #40) and the predicate consolidation routes (#54) narrow the same way; a sync
  needs a credential listing `FILE_EDIT`, the authority its edits carry, and a revert one listing
  `HUMAN`. Not changed: `auth=token` (the default) and `auth=none` behave as
  before, with asserted identity, and embedded, MCP stdio and CLI use are unaffected; no breaking
  change. Not in this slice: `scope`/`actingFor` (S2), membership of shared partitions (#459, S3),
  author stamping (S4), OIDC (S7), and a command that issues tokens. `CredentialIdentityHttpTest`,
  `AssertedIdentityHttpTest`, e2e scenarios 180-184, and a Globex step in `62-ent-03`.

- A recall can say what it served and why each other candidate was left out (#519).
  `POST /api/v1/memories/search/explain` takes the `/search` body and answers with `results` (as
  `/search` returns them) and a `manifest`: each record served with its id, type, owner, the
  version (content hash) it was shown at, when that version was recorded and its estimated tokens;
  each readable candidate a retriever returned and the recall left out, with its rule (`LIFECYCLE`:
  held for review, or not current at the instants read; `CONFLICT`: refuted by the validator on
  read; `BUDGET`: below the cut to the budget, over a grant's cap or the trust quota, or outside the
  requested page; `FILTER`: dropped by the topic or entity filter); how many candidates the caller
  may not read, never which, told to users and operators only (for an agent the field is absent,
  so it cannot probe whether other agents hold matching memories; owner decision 2026-12-06); and the request hash (principal, scope, query, budget, filter, page
  and filters), the recall policy version, the evaluation, valid-time and known-at instants, and
  the segment's erasure epoch. `/api/v1/config` reports `recallPolicyVersion`, the policy a
  manifest taken now would record. Java: `Memory.recallWithManifest`, `RecallManifest`.
  Nothing is stored, so there is no switch and `/search` is unchanged. Not listed: a record the
  index's time filter already removed (retired before `validAt`), which never becomes a candidate,
  and one the store no longer holds. No recall stage drops a duplicate (fusion merges a record two
  channels return; near-duplicates are handled at admission), so there is no dedup rule.
  `RecallManifestTest`, `RecallManifestHttpTest`, e2e scenarios 185 and 186.
- **Breaking (security, #577):** an adapter bound to a tenant and subject never resolves to a
  scope outside them. `MemoryChatMemoryStore.defaultScopes(tenant, subject)` (and so
  `conversationScoped(tenant, subject)` on `MemoryChatMemoryProvider` and
  `ConversationCaptureListener`) and Spring AI's `ConversationCaptureAdvisor.conversationScoped`
  (and so the auto-configured advisor, bound to `integrallis.memory.tenant`/`subject`) read any id
  shaped `tenant/subject/session` as that scope, so a store configured for acme/jordan read,
  overwrote and deleted globex/mallory's conversation through `getMessages`, `updateMessages`,
  `deleteMessages`, `replaceMessages` and the `*Async` forms, a provider's chat memory did the same, and the
  listener and advisor wrote turns into it. Such an id is now accepted only when it names the
  binding's own tenant and subject (it is then the same session as its plain `session` part);
  otherwise it is refused with an `IllegalArgumentException` (the store, chat memory and advisor
  throw it to the caller before anything is read or written; the listener, which never throws
  into an invocation, writes nothing and counts it in `failures()`). Applications that served
  several tenants through one binding from full-scope ids must opt in explicitly:
  `MemoryChatMemoryStore.trustedScopeIds(defaultTenant, defaultSubject)` (pass it to
  `scopes(...)` or a store constructor) or
  `ConversationCaptureAdvisor.trustedConversationIds(defaultTenant, defaultSubject)`, both
  documented as trusted-ids-only: the previous resolution, for ids the application builds itself,
  never ids from end users. Plain ids, and full ids naming the binding's own tenant and subject,
  resolve as before. `StoreScopeIsolationTest` (every store method, constructor- and
  provider-built, LangChain4j's `MessageWindowChatMemory` and the provider's chat memory, on
  1.6.0, 1.17.2 and 1.23.0), `LangChain4jAdaptersTest.aBoundListenerNeverCapturesIntoAnotherTenantsSession`,
  `ConversationScopeIsolationTest` (Spring AI, through a `ChatClient` and the auto-configured
  advisor).
- `memory shell` keeps one backend open for the session (#402). It opened a backend at start and
  then ran every line through a fresh single-shot invocation that opened (and closed) its own, so
  the embedder loaded again for every command; it now opens the backend once, runs each command on
  it and closes it on exit. Embedded, the shell creates the store directory if missing and holds the
  store lock for the session (another `memory` process on that store exits busy, 7, meanwhile).
  Each line takes the shell's global options (`--store`, `--server`, `--user`, ...) as its
  defaults. A line is split as a POSIX shell splits it (it was split on whitespace): quotes group
  words, `""` is an empty argument, a backslash escapes the next character, and an unclosed quote is
  a usage error rather than text. Tab completes each command's options and option values from the
  picocli parser (it offered only command names and global options). A line that selects another
  backend or principal than the shell's is refused as a usage error, and so is `shell` inside the
  shell. The shell exits 0 when every line succeeded, otherwise with the last failing line's code.
  `ShellCommandTest` drives the real shell through a headless JLine terminal: remember and recall
  (also under `--store`, `--user` and `--server`), completion, history across a restart, one
  embedder open for the session. The under-2-s warm start is not measured.
- Removals reach the server's consolidation tiers after a restart, and deduplication and
  maintenance retirements reach them at all (#566, #567). Tiers are built on a segment's first
  admission, so after a restart a `DELETE`, a forgotten turn, a forget apply or a compaction fold
  arriving before any write found no tier, and the section that condensed what it removed kept
  serving it. `Memory.Builder.tierBuilder` now names how a host builds the tier a removal must
  reach; the server installs `ConsolidationService.buildTier`, so the tier of each removed record's
  scope is built (from the derivation trail) before the removal is handed to it. `Memory.deduplicate`
  and `Memory.maintain` now hand what they retire (merged copies; stale, expired and forgotten
  memories) to the tiers (`Compaction.deduplicate` and `LifecycleMaintenance.maintain` take an
  overload with a retirement callback); claim trunks are untouched, as those retirements are not
  removals. A merged copy keeps the stand-in rule of #532: it leaves the section that condensed it,
  and its current survivor (`MemoryStore.mergeSurvivorOf`, now public) is offered in its place only
  when the tier does not already hold it, so the survivor's content stays in exactly one current
  section. `RemovalAfterRestartReachesTierHttpTest`, `CurationRetirementsReachTierHttpTest`,
  `ConsolidationCorrectionTest.aMergedCopysSurvivorTheTierNeverHeldStandsInForIt`.
- The framework-compatibility matrix (#48) moved to a reusable workflow, `framework-compat.yml`, which both
  CI and `release.yml` call. `release.yml`'s publish job now `needs` it, so a failing Spring AI or
  LangChain4j line blocks a release. `tools/release/check_release_gates.py` (run in the harness
  self-checks) fails CI if any publishing job stops waiting for the matrix, is forced to run after
  a failure (`if: always()`), or if CI or release stops calling the shared matrix.
- The end-to-end suite is shown to fail against a deliberately broken server (#186, test only).
  `BrokenServerTest` (memory-e2e, part of `e2eTest` and so of the CI e2e job) runs the isolation
  story `08-isolation-agents.yaml` through the real `ScenarioRunner` against the real bootJar,
  first through a pass-through `FaultProxy` (it must pass, every request through the proxy), then
  through one applying the named fault `BY_ID_IGNORES_CALLER`: the #175 defect, by-id routes acting
  in the record owner's user and namespace whatever the caller named. That run must fail at step 7
  (another user's GET, status 200 expected 404) and nowhere else. The fault lives in test code only;
  the server has no setting that breaks it. The run's outcome is committed as
  `memory-e2e/src/e2eTest/resources/broken-server/08-isolation-agents.BY_ID_IGNORES_CALLER.txt`,
  and the test fails when a run produces a different one. `ScenarioRunner` can send a scenario's
  requests through another client (`ScenarioRunner(Scenario, RunningServer, ServerClient)`). One
  story is shown red so far, not every scenario.
- The legacy summary rebuild (`POST /api/v1/memories/consolidate/rebuild-legacy`, #488) journals a kept
  summary's REFUSED line once: a later run still reports it kept, and writes the refusal again only
  once the summary has been written since, judged by journal order, not timestamps (#551). `MemoryStore.retireByCompaction` gains a `refuseOnce`
  overload for passes that are run repeatedly.
- LangChain4j: `MemoryChatMemoryStore.replaceMessages(memoryId, messages)` replaces a
  conversation's transcript with a window and keeps the session's staged memories, summary and data,
  as the store's save did before #539 (#294, #555). Since #539 a window of new objects saved through
  `updateMessages` adds to a conversation, and clearing first (`deleteMessages`) discards the staged
  memories. It is an explicit replacement: turns other writers stored since the caller's last read
  are replaced too. `StoreReplaceMessagesTest`, on 1.6.0, 1.17.2 and 1.23.0.
- The server's consolidation tiers see every admission, not only REST writes (#561). With
  `memory.server.consolidation.enabled=true` (still off by default), episodes a session promotion
  admits and compaction summaries (`POST /api/v1/memories/maintenance`) now reach the segment's
  tier, as does every other admission the facade reports to its governor (accepted dream proposals
  and task commits among them; those two routes have no test of their own here); before, only
  `POST`/`PUT /api/v1/memories` and the batch route did, so a promoted episode was never condensed and forgetting its turn could not
  re-derive a section (#553) over REST. `ConsolidationService` is now the engine's admission
  governor (`Memory.Builder.governor`) and no controller offers a decision itself. On a request
  thread the tier's work runs after the handler returns and before the response is written, so no
  admission waits for a summary and a promotion does not hold its session's lock across one; a
  failure there is still counted (`consolidationFailures`) and never fails the write.
  `Memory.consolidate` hands each compaction fold to the segment's tiers
  (`Consolidation.onFolded`: the folded episodes are retired from the tier, and a tier that held
  all of them is offered the summary in their place) and then reports the summary to the governor
  as `Admitted` (`Compaction.consolidateOlderThan` takes an `onWritten` callback), so a summary is
  never condensed beside the episodes it restates. A tier built over records it is then offered
  completes a section at their offer instead of at some later one, does not condense again a
  record a section already holds, condenses a backlog in sections of the section size (the
  legacy-summary rebuild still makes one section of its tail, #488), and leaves out a pending
  source that is no longer current. Claim trunks are no longer offered to a tier, nor pending in
  one rebuilt from the store: they restate claims the tier already condenses. The reachability
  allowlist takes an entry for one overload (`class#method(descriptor)`).
  `EngineWritesReachTierHttpTest`, `ConsolidationFailureHttpTest`, `ConsolidationCorrectionTest`
  (`aTierBuiltOverRecordsItIsThenOfferedCondensesEachOnce`,
  `aBacklogIsCondensedInSectionsOfTheSectionSize`,
  `aSectionLeavesOutAPendingSourceThatIsNoLongerCurrent`), e2e
  scenario 175 (slow: real local summariser).
- Packed recall context with a library-enforced, exact budget, and a second packing strategy
  (#73). The ceiling now lives in memory-core (`ContextAssembler`): the `ContextPacker` chooses
  entries in ranked order against the budget less the header and profile, then the whole rendered
  text, separators and footer included, is measured by the same estimator and the last entry is
  dropped while it exceeds the budget (owner decision 2026-12-06). `PackedContext.tokensUsed` is
  that measured cost and the footer states it; the result lists every recalled memory it dropped.
  Entries map back to their memories by id, so a packer may answer with equal copies.
  `MemoryRecallAdvisor` delegates to it. **Behaviour change:** at a set budget the advisor's
  injected text now counts separators and the footer exactly, so it can carry slightly fewer
  memories than before at the same budget, and the footer reports the measured cost of the whole
  text (before, it summed the header, profile and memory texts only). With no budget (the
  default) nothing changes. `PackingStrategy.INDEX` injects one line per memory
  (`[id] (type) first line`) instead of the body, to be opened by id through the existing read
  path; `GREEDY` (whole memories) stays the default, and the budget defaults to 0 (no ceiling).
  Reached through `Memory.Builder.contextPacking` and `Memory.packContext(who, ranked)`, which
  leaves out what `who` may not read (`mayRead`); the server's new `POST /api/v1/memories/context`
  (the `/search` page, packed) under `memory.server.context.packing` and
  `memory.server.context.budget-tokens`, reported on `/api/v1/config` as `contextPacking` and
  `contextBudgetTokens`; and the Spring AI starter's `integrallis.memory.recall.budget-tokens` and
  `integrallis.memory.recall.packing`. Unmeasured: the judged runs at three budgets and the W1.5
  arm (#10) have not been run. `ContextAssemblerTest`, `ContextAssemblerExactBudgetTest`,
  `AblationTest`, `ContextPackingFacadeTest`, `ContextPackingHttpTest`,
  `MemoryAutoConfigurationPackingTest`, `MemoryRecallAdvisorBudgetTest`, e2e scenarios 214 and 215.
- A caller's retraction citing a derived record is no longer taken for a compaction fold (#562).
  `Memory.invalidate(who, scope, id, reason, provenanceRef)` lets a caller name any record id;
  a retraction citing a tier section made the section pass for a compaction summary (it carries
  the `CONSOLIDATION` authority), and forgetting a turn then un-folded it, dropped the caller's
  `RETRACTED` claim and brought the retracted memory back as current. Under `retire-exclusive` the
  same citation kept the section current after every source was retracted. Only a claim a fold
  wrote now counts (`MemoryStore.isFoldClaim`): reason `SUPERSEDED`, caused by a memory named by
  content hash, naming a version of the summary by id or hash; a provenance reference alone never
  does. Un-folding drops only such claims, and a consolidation tier follows only fold claims when
  deciding whether it held what an un-fold reinstated. `ProjectionWriteBack.apply` refuses a
  system authority (`CONSOLIDATION`). `SecuredMemoryStore.invalidate(principal, scope, id, claim)`,
  public through `Memory.secured()`, refuses a claim that states a cause hash
  (`IllegalArgumentException`) or names a writer other than the principal (`AccessDeniedException`),
  so a library caller cannot build a fold claim; a facade consolidation tier's supersession claims
  reach it without the replacement's hash. Java facade API only: REST `DELETE`, MCP `delete` and
  the CLI `retract` pass no provenance reference. `FoldClaimFacadeTest`, `ProjectionWriteBackTest`.
- Un-fold and stand-in follow-ups (#553, #554), under `memory.server.derived.on-source-retired=flag`
  and `retire-exclusive`; under `off` nothing changes but the `/config` description.
  - A consolidation tier that condensed promoted episodes directly, before compaction folded them,
    kept a forgotten turn's text in its section, arc and global, so recall and the current
    projection files served it (#553). `Memory.forgetTurn` now hands each tier the un-folded
    summaries, the episodes folded into them and the reinstated versions
    (`Consolidation.onUnfolded`, `TurnForgotten.unfolded`): a tier that condensed any of them
    re-derives without the forgotten turn. A tier is offered a reinstated version only when it
    condensed, or held pending, the folded version that version reinstates or a summary that
    version was folded into; a tier that held just the forgotten turn's episode is offered none.
    `UnfoldReachesTierFacadeTest`.
  - An un-fold is all or nothing (#554). The episodes are reinstated before the summary is
    retired, and the write policy (retiring the summary, closing each folded version, admitting
    its new version as `CONSOLIDATION`, each in its own scope) and every folded version's stored
    embedding are checked before anything is written. A refusal journals and flags the summary, as
    before; a missing embedding used to throw after the summary was retired, leaving episodes
    folded in a retired summary. A version an earlier attempt reinstated is not written again, so
    forgetting the turn again finishes an un-fold that failed partway.
  - A summary the caller edited (`PUT /api/v1/memories/{type}/{id}`) is un-folded like the version
    it replaced: the fold follows the `supersededBy` chain (#554), and the `reinstates` link of a
    version a task revert wrote, so a summary a revert brought back is un-folded too. Before, the
    edited or restored summary kept the forgotten text and the forget reported nothing.
  - Only a compaction summary is un-folded (#554): a record carrying the engine's
    `compactionSummary` mark, on it or on a version it was edited from, or a summary compaction
    wrote before that mark (#508) that carries the `CONSOLIDATION` authority and whose every source
    is closed by a claim naming it by id, as compaction's fold does. Another record that folded the
    episodes is flagged or retired as any record derived from the turn.
  - Reinstated versions take a fresh `mem-<UUID>` id, with `unfoldedFrom` naming the folded version
    they reinstate; the id used to grow by about 41 characters with every un-fold cycle, which
    pushed projection filenames past 255 bytes after about six (#554).
  - A task revert retires a reinstated version when it would retire the write that version
    reinstates (its writer and window), instead of never (#554).
  - A task revert that reinstates a merged copy leaves what was derived from the copy current and
    unflagged: a copy a revert reinstated counts as believed. Retiring that reinstated version later
    reaches what was derived from the copy, and a forget's dry run lists it (#554).
    `RevertReinstatedStandInTest`; scenario 161.
  - `/api/v1/config`'s `derivedCascade` names the policy in force and describes only what it does:
    `policy=off triggers=none erasure=deletes-derived-under-every-policy` under `off` (#554). It used
    to describe every reaction under every policy. Scenario 160.
  - `taskRevert` and `reinstates` are engine provenance (review of #558): every caller write path
    refuses them (`EngineProvenance.RESERVED_KEYS`), as it refuses `supersededBy`. A caller stating
    `taskRevert` made a write immune to a later task revert (also on main), and stating both on a
    copy of a retired record kept what was derived from it current under the believed rule above.
    An update of a version a revert wrote is still admitted and does not inherit them.
    `RevertStampsAreEngineProvenanceTest`, `EngineProvenanceConformanceTest`.
  - `UnfoldFollowUpsTest`, `ForgetFoldedTurnHttpTest`, `ConfigEndpointTest`.
- **Behaviour change under `memory.server.derived.on-source-retired=flag` and `retire-exclusive`:**
  duplicate merges and forgotten folded turns (#532, #530). Under `off` the cascade is unchanged;
  `mergedInto` is still stamped on a merged copy and the REST forget answer gains `reinstated`.
  - A duplicate merge no longer cascades (#532, owner decision "no cascade plus stand-in"). The
    merge may be compaction's `deduplicate` (`POST /api/v1/memories/maintenance`) or an accepted
    dreamed merge. The retired copy's content lives on in its survivor, so a summary or trunk
    derived from the copy is no longer marked `staleSource` or retired as `SOURCE_RETIRED` when the
    copy is merged away. The copy now carries `mergedInto` (engine provenance, refused on every
    caller write path) naming its survivor beside `supersededBy`. For derived reach it stands in
    for that survivor: retiring or forgetting the survivor later reaches what was derived from the
    copy, as `staleSource` naming the copy under `flag`, or retired under `retire-exclusive` when
    no source is left. While the survivor is current, the copy counts as a current source, and a
    forget's dry run (`derived`) lists what the copy stands in for. `MergeCascadeTest`; scenarios
    143 and 144.
  - Forgetting a turn whose episode compaction folded into a summary now un-folds the summary
    (#530, owner decision "un-fold"). Before, the summary stayed current, carrying the forgotten
    turn's text, and was only marked `staleSource`; nothing ever re-derived it. Now
    `DELETE /api/v1/sessions/{id}/messages/{turnId}` retires the summary as `SOURCE_RETIRED`,
    naming the turn. Every episode the summary folded that carries no forgotten turn is
    reinstated as a new version (a fresh id, marked `unfoldedFrom` naming the folded version, with
    its own turns and claims; #554), and a summary folded into it is un-folded in turn. No summariser runs at the forget;
    the next compaction folds the reinstated episodes again. The answer lists the new versions
    under `reinstated`. What the forget retired is handed to each consolidation tier over the
    segment with the folded episodes and their reinstated versions (`Consolidation.onUnfolded`,
    #553), which re-derives a section that condensed the summary or a folded episode. A reinstated
    episode carries the authorship of the version it reinstates for a task revert (#554).
    `UnfoldOnForgetTest`, `UnfoldOnForgetFacadeTest`, `ForgetFoldedTurnHttpTest`; `ForgetTurnTest`
    now expects the un-fold.
  - `/api/v1/config`'s `derivedCascade` now says so: `duplicate-merge` among what the cascade
    ignores, `mergedCopy=stands-in-for-survivor` and `turnForgotten=unfolds-compaction-summary`.
- A record a caller may read no longer names a record it may not read (#493). Under agent
  privacy the user's claim superseded by the planner's private record carried `supersededBy`
  naming it, so another agent learned that the private record existed and its id; an unreadable
  record has answered as a missing one since #469. `SecuredMemoryStore.shownTo` now drops, from
  every record a read hands out (`get`, every `recall`, `history`, `since`, `verify`), each id under
  `SecuredMemoryStore.RECORD_ID_KEYS` (`supersededBy`, `supersedes`, `derivedFrom`, `staleSource`,
  `sourceId`, `reinstates`, `rekeyedFrom`, `rekeyedTo`, `dreaming.patternOf`) that names a stored
  record the caller may not read, removing a key left empty. Every surface reads through those
  methods: REST, MCP tools and projection resources, the embedded and remote CLI, explain, history,
  versions and the projection. A journal line visible to the caller whose other record it may not
  read loses that id, and its detail says `(a record you cannot read)` in its place. The content
  hash of a record so shown is the hash of what was shown, and a conditional write by the same
  caller matches either hash (`MemoryStore.CandidateAccess.showing`); a conflict reports the shown
  hash. `RecordIdKeysConformanceTest` classifies every metadata key constant in the library and
  requires every public read of the secured store to show records this way.
  `SupersededByRedactionHttpTest`, `SupersededByRedactionMcpTest`, `SupersededByRedactionCliTest`,
  e2e `131-superseded-by-names-no-unreadable-record`.
- Legacy mixed-agent summaries are rebuilt per agent when agent privacy is on (#488). `POST
  /api/v1/memories/consolidate/rebuild-legacy` (`Memory.rebuildLegacySummaries`) retires every
  segment-scope summary, arc and global a privacy-off tier wrote over agents' records (journalled
  RETIRED with the reason, kept in the user's history), after each agent's tier and the segment's
  own have condensed the sources they now find pending (`Consolidation.rebuildPending`: one section
  per tier, an arc and the global only at the tier's own cadence). Pins, the write policy and the
  trust gate apply, as for compaction (#268): a pinned summary, or one trusted above its sources,
  is kept with a REFUSED line; a policy that does not let consolidation retire answers 409 and
  changes nothing. 409 when consolidation or agent privacy is off, 403 for an agent or a read-only
  attachment. A second run retires and writes nothing. `/api/v1/config` reports
  `consolidationLegacyRebuild` (`available`, or why it is off). Scenario 142 (slow: the summariser).
- Trust follow-ups from the #533 review (#537, #536, #490):
  - The trust audit's thread failing to be created or started (a factory returning null, the JVM
    out of native threads) now leaves `trust.raisedWithoutCredentialAtStart` at `failed` instead of
    `pending` for ever, and no longer escapes the `ApplicationReadyEvent` listener, which could
    close the context. A count over a closed store is `failed`, not `0`. "trust audit failed" is
    printed only when the count fails; a failure reporting a taken count keeps the count. The
    counter keeps its name; its javadoc and `docs/rest-api.md` now say what it counts: one count
    per server run, taken after the server is ready and already accepting writes, never refreshed.
  - `MetadataFlow`, behind `TrustWritePathConformanceTest`, now finds the six shapes the #533
    review got past it: a metadata map stored in a field (fields a tainted value is stored into
    are tainted, settled to a fixpoint), a builder holding it in a field (found where the field is
    read back), `Method.invoke`, `Constructor.newInstance` and `MethodHandle.invoke` /
    `invokeExact` / `invokeWithArguments` with a tainted argument, an instance helper outside
    `com/integrallis` handed a record, and an anonymous or inner class's method (a call on an
    object the method created resolves to its class). All fifteen of the reviewer's probes are in
    the negative-control fixture `EvasionFixture2` and each is found; production code still has no
    finding. The remaining limits are written in `MetadataFlow`'s javadoc.
  - Editing a projected file of a record held below REPORTED keeps the lower trust
    (`ProjectionWriteBack`), as PUT does; it was lifted to REPORTED.
  - The embedded CLI `memory update` keeps the lower trust when the record is below REPORTED
    (#536); an UNTRUSTED record came back REPORTED.
  - A deleted projected file retires its record only through the gates every other retire path
    applies (#490): the scope's write policy for the editor's authority, then the pin and the
    trust gate against the editor's REPORTED trust (`MemoryStore.retireAsCaller`). A refusal is
    journalled REFUSED, nothing is retired and the file is restored on re-render.
    `RetirePathConformanceTest` no longer lists it as an exception. `ProjectionWriteBack` still
    has no surface (#448).
  `TrustAuditTest`, `TrustAuditThreadFailureHttpTest`, `TrustWritePathConformanceTest`,
  `ProjectionWriteBackTest`, `RetirePathConformanceTest`, `UpdateKeepsUntrustedTest`.

- The native-image workflow smokes real commands and reads the executable's header (#509).
  `packaging/native/smoke.sh` runs `--help` on every command `docs/cli/schema.json` lists, diffs
  `schema -o json` against that file, creates and lists a profile in a temporary `MEMORY_HOME`, and
  remembers and recalls one memory over a temporary embedded store with the shipped embedder
  (fetched on first use). `packaging/native/check-executable.py` replaces the `file` text match:
  it reads the ELF type and `PT_INTERP` (or `DF_1_PIE`), or the Mach-O file type, and is first
  shown to pass the JDK's `java` and refuse its `libjava` shared library. The workflow now runs on
  pull requests that touch the facade, api, core, security, embedded store, vectors store or
  inference modules, the build files, `packaging/native` or the workflow, not only `memory-cli` and
  `install.sh`. The image now includes the embedder's resources (`META-INF/modeljars/*`,
  `META-INF/models/*`) and enables https for the first-use weight download, both found by the new
  remember step. The embedder maps through `Arena.ofShared`, so the image is built with
  `-H:+SharedArenaSupport` on GraalVM 25.6 (the workflow pins it): on 25.0.4 that option failed the
  build ("... AbstractLayout.varHandleInternal was not inlined and could access a session",
  oracle/graal#13321, fixed from 25.1.3). GraalVM refuses shared arenas with its Vector API
  intrinsics, which 25.6 turns on by default, so the image sets `-H:-VectorAPISupport`, as 25.0.4
  had by default. The embedder's FFM downcalls (every descriptor in Models' `NativeKernelLibrary`)
  are registered in `memory-cli`'s `reachability-metadata.json`. Not done here: a Windows job, release assets named as `install.sh`, Homebrew and
  Scoop expect, and the cold-start measurement (#183), which needs a dedicated host.

- Session provenance follow-ups to #512 (#527, #531, #528):
  - Dreaming dates a promoted fact only at a turn of the session incarnation promotion stamped
    (`wm.sourceSession`): `Transcript` carries the session's incarnation (a fourth component;
    **source-incompatible** for callers constructing a `Transcript`), and `DreamStages.statedAt`
    skips another incarnation's turns, so a reused session id whose turn carries the same id no
    longer dates the fact (and lets a retraction made before it was said reach it). A fact promoted
    before incarnations were stamped matches by session id as before (#527).
  - `moveStaged` (a child task's notes joining its parent's) resolves each moved memory's source
    turns against the session it was extracted in, and keeps them with its incarnation in the
    target's engine-only session data (`wm.movedProvenance`), so promotion stamps the true origin
    instead of the target's turns with the same ids and the target's incarnation (#531).
  - A compaction fold names its summary's id on the claim that retires each folded source, and
    the cascade's folded-into check (`cascadeFrom` and the forget-turn walk) matches that id, so a
    later change to the summary's metadata (a pin, a mark) no longer hides the fold; folds written
    before match by content hash as before (#528).
- A task revert no longer strands what the task's write closed (#535, #491):
  - A copy retired in favour of the task's write by a dreamed duplicate merge, or by compaction when
    the survivor's valid-from is no later than the copy's, is closed as of the pass, not at the
    task write's valid-from, so `TaskRevertPlan` left it closed ("closed since by a SUPERSEDED
    claim ..., not by the task") and the revert left no copy of the fact current. The claim that
    made a record name a task write under `supersededBy` (the latest supersession recorded since
    that write) is now the task's, whatever its instant. Scenario 140.
  - A late write valid from before the task's write, which admission bounded where the task's
    write began, stayed closed there after the revert. The dry run now lists it under `reinstate`;
    the apply reopens it as a new version and settles it against the belief the task replaced as
    admission would have without the task's write (history bound, trust gate, write policy). When a
    gate refuses, both stay current and a CONFLICT review item names the revert. As-of reads before
    the revert are unchanged. Scenario 141.
- A failed (#296) or hidden (#349) turn keeps its place in the transcript when a framework's
  window is saved (#510). `WorkingMemorySessions.replaceMessages` put such a turn back by a strict
  `createdAt` comparison, so one that shared its instant with the turns after it (a fixed clock,
  two saves in one millisecond) was moved after them. It now goes right after the stored turn it
  followed, the nearest earlier turn the window keeps (first, after any leading system message,
  when none did). Reached through LangChain4j's `MemoryChatMemoryStore` when a save takes the
  replacement path. `WorkingMemorySessionsTest` (`aFailedTurnKeepsItsPlaceAmongTurnsWithTheSameCreatedAt`,
  `aFailedTurnStaysAfterTheTurnItFollowed`) and `StoreFailedQuestionTest`
  (`aFailedQuestionKeepsItsPlaceUnderAFixedClock`).
- **Breaking:** accepting a review item's candidate over a more trusted incumbent needs a reviewer
  (#518). `POST /api/v1/review/{id}/resolve` took the resolver and its write authority from the
  body, so a writer holding only the server token could accept its own challenge over the
  AUTHORITATIVE claim the trust gate had just refused it. `MemoryStore.resolve` now holds
  `ACCEPT_CANDIDATE` on a conflict to admission's trust rule: the higher of the candidate's trust
  and the trust the resolver vouches at must reach the incumbent's, or it is refused
  (`ResolutionRefusedException`, 403, journalled REFUSED, the item stays open). The server vouches
  above REPORTED only for an `X-Trust-Credential` with the verifier or operator role, at the trust
  `memory.server.trust.*` gives its id, and the resolution then runs as and names that reviewer.
  `MemoryStore.resolve` and `Memory.resolve` take the vouched `Trust` after the authority; the
  signatures without it are removed, so every caller states what it vouches for (REPORTED for a
  resolver nothing authenticated). `KEEP_INCUMBENT`, `DISMISS` and
  `KEEP_BOTH` are unchanged. The body's `authority` is still the write policy's to judge; binding
  it to the caller needs credential identity (#458). `ReviewQueueTest`,
  `ReviewResolveTrustHttpTest`, e2e `130-review-accept-over-trusted-needs-a-credential`; scenario
  03 now accepts with a reviewer credential.

- Session turns (#278, owner decision "full"):
  - `ExtractedMemory` gains `sourceTurnIds`: the turns a memory came from. The five-argument
    constructor keeps its meaning (no sources named); the canonical constructor names them.
    **Source-incompatible for record deconstruction patterns** over `ExtractedMemory`, which now
    has six components.
  - `TurnExtractor` (the session path's extractor) names each memory's own turn, so a promoted
    session-path fact's `derivedFrom` and `wm.sourceTurns` name one turn rather than every turn of
    the extraction pass. An extractor that names none keeps the old behaviour (every offered turn).
  - `WorkingMemorySessions.forgetTurn`, `Memory.forgetTurn` and
    `DELETE /api/v1/sessions/{id}/messages/{turnId}` forget one turn and cascade to what was
    promoted from it through `wm.sourceTurns`, under the derived-source policy. Session responses
    carry each turn's `id`.
  - The cascade reaches only what this incarnation of the session promoted, by the agent that
    owns the session or by the caller's own agent (the principal's, whatever agent the scope
    names; owner decision 2026-12-05), never by another agent. In a session the user opened, an
    agent forgetting a turn retires its own fact. A turn id is a time and the session key names no agent, so a session id
    cleared and opened again (by the same agent or another) would otherwise reach facts an earlier
    incarnation promoted. A session now carries an engine-kept incarnation id in its data
    (`wm.incarnation`), and promotion stamps it on each fact (`wm.sourceSession`, a new reserved
    engine-provenance key a caller cannot state). Facts promoted before this change carry no
    incarnation and are not reached by forgetting a turn; forget them by id.
  - A summary consolidation folded the episodes into is reached through them: retired when none of
    its sources has a supporting turn left, flagged otherwise.
  - A turn compaction folded out of the transcript can still be forgotten (found through what was
    promoted from it), and counts as live until it is forgotten. A turn of a session that was
    cleared, expired or erased answers 404; what that session promoted is forgotten by id.
  - The forgotten turn is recorded in the session (`wm.forgottenTurns`) before the cascade runs, so
    forgetting it again, after a failed cascade or a policy change, runs the cascade again.
  - The answer adds `downstreamRetired` and `downstreamFlagged` (what the usual cascade then did)
    and names only memories the caller may read.
  - Forgetting a turn retires; it does not erase. Retired facts stay in history and the journal, and
    under the default `off` policy nothing long-term changes (the facts are listed as `untouched`).
  - `GroundedExtractor` does not name source turns, so a fact it extracts names every turn its pass
    was offered, and forgetting one of them flags rather than retires it until all are forgotten.
  - New: `WorkingMemoryListener.Discard.FORGOTTEN_TURN`, `Discards.stagedForgottenTurn`, and the
    `/api/v1/config` counter `sessionStagedForgottenTurn`.
  - `DerivedLeakSweep` gains the `session-facts:<policy>` arms (C12,
    `benchmark-results/2026-12-04-c12-session-facts/`), with a per-loss breakdown. C12 fails its
    frozen rule on one LoCoMo-10 question (`conv-26/qa12`) and passes the owner's amendment of
    2026-12-05, re-scored from the recorded artifacts (`rescore_amended.py`); LongMemEval-S's
    collateral population is 0 (no data), so #278 stays open for a sample that can measure it.
  - `DerivedLeakSweep` selects its datasets (`leak.datasets`, Gradle `-PleakDatasets`; unset, the
    recorded LongMemEval-S and LoCoMo-10 pair; the output's `datasetsSelected` names what ran), reads
    MemoryAgentBench's LongMemEval contexts (`mab-ar-lme`, exported at the pinned revision by
    `memory-bench/harness/export_mab_lme_turns.py`), and stops past a time budget
    (`leak.budgetSeconds`) without writing a result. Its first run
    (`benchmark-results/2026-12-05-c12-mab-collateral/`) was stopped by its 3600 s budget before
    MemoryAgentBench finished: no verdict, and #278's collateral criterion is still unmeasured.
- LangChain4j bound store: a window saved after an empty read no longer duplicates turns another
  writer stored since that read (#524, #546). `MemoryChatMemoryStore` (from
  `MemoryChatMemoryProvider.chatMemoryStore()`) saved every message of such a window as new, so an
  application's own `[q1, a1, q2]` after another thread wrote `[q1, a1]` was stored as
  `[q1, a1, q1, a1, q2]`. Such a window is now saved through the new
  `WorkingMemorySessions.extendWindow`: when the stored conversation turns are, position by
  position, the window's first turns and the window has more, only the rest is appended; otherwise
  the window is appended whole. Turns are never collapsed by words alone, so two writers that each
  read the conversation empty and each save the same exchange (`[hello, hi]` through
  `MessageWindowChatMemory.set` on 1.17.2 and later, `addAsync(List)` on 1.23.0, or an
  application's own save on any line) keep both exchanges, as before. No stored conversation turn
  is evicted. System messages follow LangChain4j's own rule: one equal to a stored system message
  is that one, and a continuing window's other system message takes the stored one's place.
  A window no read is recognised in (computed from an empty read, from a read whose objects are
  gone, or from no read at all, which the store cannot tell apart) is now always saved this way,
  never as a replacement: a replacement deleted turns other writers stored that the window was never
  computed from. The thread-local "last read was empty" flag that chose between the two is gone, so
  nothing depends on which thread reads or saves: two `addAsync(List)` calls with different words
  on the default executor keep both exchanges (#546), and a save from a thread with no read, a save
  long after its read, a burst of first questions, and an asynchronous save beside a synchronous
  one all keep the turns other writers stored, as main does. The cost is a turn stored twice where
  a window of new objects repeats stored turns without continuing them: a window that slid past
  the front of the conversation (stored `[q1, a1, q2]`, window `[a1, q2, a2]`), or one that starts
  before what is stored because another writer's window slid (stored `[a1, q2]`, window
  `[q1, a1, q2, q3]`). **Behaviour change:** `MessageWindowChatMemory.set` with new objects on a
  conversation that already holds turns, through a provider's store, now adds to them rather than
  replacing them; clear the conversation first (`deleteMessages`) to replace it, which also
  discards the session's staged memories (a replacement used to keep them). A window whose
  objects come from a read is saved as a change to that read, as before. Another writer's exchange
  that is exactly the start of the window (it stored `[hello]`, the window is `[hello, hi]`) is
  taken for the window's own. A system message the window carries that differs from the stored
  one takes its place when the window continues the stored conversation, as LangChain4j's
  `MessageWindowChatMemory` keeps a single system message: a stored system message the window does
  not carry is then retired, even one another writer stored (stored `[sysA]`, window `[sysB, qB]`
  keeps only `sysB`).
  `StoreStaleEmptyReadTest`, on 1.6.0, 1.17.2 and 1.23.0, and `WorkingMemorySessionsTest`.
- LangChain4j bound store: a window mixing the message objects of two reads no longer drops a turn
  another writer stored after both reads (#555). `MemoryChatMemoryStore` (from
  `MemoryChatMemoryProvider.chatMemoryStore()`) saved such a window as a replacement matched by
  role and words, so reads `[q1, a1]` and `[q1, a1, q2]`, another writer's `q3`, and the window
  `[q1, q2, qM]` stored `[q1, q2, qM]`. It is now saved as a change to all of its reads: the turns
  any of them handed out and the window left out are evicted, its new messages are appended, and
  staged memories stay, so the same window stores `[q1, q2, q3, qM]`. Only a turn stored after the
  newest read the window came from is sure to stay: a turn stored between two of its reads is
  evicted when a later read handed it out and the window left it out. A regression test now pins
  #547 (two concurrent first exchanges carrying one system message store it once), which #539
  fixed.
- #517 (answered questions marked failed on LangChain4j 1.6.0 under virtual-thread load) does not
  reproduce as a misattribution. `ConcurrentVirtualThreadAttributionTest` compares each question's
  mark with whether its own `chat` call threw, over 400 virtual-thread invocations on 8
  conversations, on both provider routes and every matrix line: no question is marked wrongly. The
  review probe's model failed a call when the request's last user message said FAIL, and on 1.6.0
  that message is often another invocation's question, because 1.6.0 adds the question and then
  reads the memory back as the request (`DefaultAiServices.java:310-312`); the probe then compared
  the marks with the question text rather than the call's outcome. The test keeps that model as a
  second case, and `docs/framework-compatibility.md` records the 1.6.0 request behaviour and
  recommends 1.17.2 or later for concurrent invocations sharing a conversation.

- Trust follow-ups from the #515 re-review (#529):
  - `PUT /api/v1/memories/{type}/{id}` no longer releases a record held below REPORTED: new text
    over an UNTRUSTED record keeps the lower of its trust and what the request's credential earns
    (`TrustCredentials.Grant.over`), with nothing recorded as raising it, even with a source's own
    credential. A plain writer's PUT returned it at REPORTED. A record at or above REPORTED still
    lends new text nothing.
  - The trust audit (`trust.raisedWithoutCredentialAtStart` on `/api/v1/config`) is counted on its
    own thread once the application is ready, not while the server's beans are created: it decodes
    every record, history included, so it held start-up for a time that grew with the store.
    `/api/v1/config` reports `pending` until the count is done (`failed`, with the cause logged,
    if it throws), never a number it has not counted. A `trustAuditThreads` `ThreadFactory` bean
    may supply the thread. The count still covers every tenant, as for `attachments`; revisit it
    with #458.
  - `TrustWritePathConformanceTest` follows a record's metadata instead of matching per method
    (`MetadataFlow`, a bytecode data-flow over the operand stack, locals, lambdas and helpers in
    memory-server and memory-mcp, and static helpers elsewhere in the codebase). A write is any
    `MemoryRecord.create`, canonical constructor or `withMetadata` handed a value that came from
    `MemoryRecord#metadata` through any map copy (`HashMap`, `LinkedHashMap`, `TreeMap`,
    `ConcurrentHashMap`, `Map.copyOf`, `putAll`), a lambda or a helper on either side of the write;
    any `withContent`; and a `withMetadata` whose key is not a constant. Findings are keyed per
    write site. The reviewer's evasion shapes are in the negative-control fixture and each is
    found; production code has no finding, and the allowlist stays empty.
  `UpdateDoesNotInheritTrustHttpTest`, `TrustAuditStartupHttpTest`,
  `TrustWritePathConformanceTest`, and e2e `100-trust-update-earns-its-own-trust`.

- A write to the persistent vectors index no longer rewrites the whole collection (#339).
  vectors' `FLAT` commit writes every document into a new generation, so each remembered memory
  cost a copy of the collection (E129 measured 2.4 to 3.9 MB per write at 10^3 records and 23 to
  30 MB at about 10^4, across its two datasets).
  `VectorCollectionIndex` opened on a directory (the server's data directory, the CLI's store) now
  appends each commit's writes to `vectors/memory-writes.log`, one CRC-checked frame per commit,
  synced before the commit returns (the directory is synced when the log is created and when it is
  unlinked), and folds the log into a generation once it holds a quarter of
  the generation's bytes (never below 1 MiB, and at once while no generation holds a document, so
  the embedding recipe is recorded on disk as before). Searches, lookups and `size()` read the
  logged writes over the collection, scored with the same arithmetic, so rankings do not depend on
  whether a write has been folded. Opening replays the log without writing anything. A commit is
  one frame, so a crash mid-append replays it whole or not at all, never an upsert without the
  deletions committed beside it. Only the last append can be torn, since each commit is synced
  before the next begins: a frame that fails its checks is dropped as a torn tail only when no valid
  frame starts after it (a zero-filled tail, or a commit whose first page never reached the device,
  is dropped), and refuses the open with nothing deleted when one does (a damaged length or garbage
  in a middle frame). A frame's header carries its own checksum, over the log's random salt (drawn
  when the log is created) and the frame's file offset as well, so a frame a caller writes into a
  record's metadata, or a frame's bytes at another offset, never validate. The scan after a bad
  frame starts at the end of the span its header states when that header's checksum holds, and
  otherwise costs one header checksum per remaining byte of the log. A log whose header is all zero
  is read as no log. The log format is version 4; a data directory a development build left with a
  version 2 or 3 write log (`vectors/memory-writes.log`) is refused at open and needs a rebuild
  after upgrading (`memory.server.vectors.rebuild=true` once, or moving the CLI store's `vectors/`
  aside); no release wrote one. The erasure compaction folds and deletes the log before it compacts, so an erased
  record's bytes leave the log within the same pass. Measured by test (bytes written, not time):
  2,500 writes into 2,500 records of 64 dimensions (one record is 487 bytes in a generation) wrote
  1,828,941 bytes per write on average before (4,572,351,490 in all; the first write 1,218,496) and
  write 1,427 now, folds included. On the
  server's index, the first remember into 500 records wrote 179,358 bytes before; 200 remembers now
  average 461 bytes. A collection shipped to an object store, or given to `over`, commits a
  generation per commit as before. Write and recall latency are not measured here.
- A vectors document written before #379 with the record's text is reported by `needsRefresh`, so
  the reindex the server and CLI run on open rewrites it without the text, keeping its vector
  (#330). The commit that rewrites or deletes such a document compacts the collection, so the text
  leaves every generation on disk, the retained predecessor included. The pending compaction is
  recorded in `vectors/memory-legacy-text.pending` until one completes, so it survives a restart;
  one that fails before rewriting the collection is retried at the next commit, and one that fails
  after it runs again at the first commit after the next open. The marker is written before any
  change is applied, so a marker that cannot be written refuses the write or delete whole, and a
  compaction clears it only when no such rewrite landed while it ran (review of #516). Each commit
  that rewrites such documents compacts once; the store's reindex rewrites them all and commits
  once.
- **Breaking (#277, owner decision "episodic only + prompt"):** `Compaction.consolidateOlderThan`
  and `Memory.consolidate` fold episodic memories only; any other type is refused with an
  `IllegalArgumentException`, and `POST /api/v1/memories/maintenance` answers 400 for a
  `consolidateType` other than `episodic`, before the pass runs anything. A caller that
  consolidated `semantic` (or another type) must stop: those memories now stay as they are. The
  summariser is asked for an account of the episodes (`Compaction.EPISODE_SUMMARY_INSTRUCTION`)
  instead of "one factual summary ... keep every name, date, number and stated preference": it
  keeps every name, date and number exactly and recounts a fact stated in an episode as what was
  said ("Jordan said ..."), rather than restating it as a standing fact or dropping it. The new
  instruction is unmeasured (the C6 survival record's results used the old one). A
  `consolidateType` that is not a string is a 400. `/api/v1/config`'s `compaction` adds
  `consolidate=episodic-only`.

- **Behaviour change (CLI, #242, owner decision option C):** with `--server`, an embedded policy
  variable set in the shell (`MEMORY_ADMISSION_*`, `MEMORY_ISOLATION_*`,
  `MEMORY_TASKS_OUTCOME_GATE`, `MEMORY_ERASURE_ENABLED`, `MEMORY_ERASURE_SHARED_SECRET`) is checked
  against the server's `/api/v1/config` before the command runs. A variable describing what the
  server applies passes silently; one that does not, or whose policy the server does not report, is
  a usage error (exit 2) naming the variable and what the server reports. The shared secret is
  compared by presence only and never printed. This replaces the stderr warning that named the
  variables and carried on. Every policy variable has a check, and a test enumerates them. Booleans take the spellings the
  server accepts (`on`/`off`, `yes`/`no`, `1`/`0`), in embedded mode too; grants compare as a set. `MEMORY_ADMISSION_SCOPE_POLICIES` compares its count with
  `admissionPolicyOverrides` (#504), with a one-line notice that the per-scope contents cannot be
  verified remotely.
- LangChain4j (#349): `MemoryChatMemoryProvider.chatMemoryStore()` gives a `MemoryChatMemoryStore`
  whose saves are attributed to the provider's invocations, so with the `ConversationCaptureListener`
  built on that provider a question LangChain4j's own `MessageWindowChatMemory` saved through the
  store is marked failed when its model call fails (tested through `AiServices` on 1.6.0, 1.17.2 and
  1.23.0). `WorkingMemorySessions.replaceMessages` takes a `beforeWrite` hook that receives the new
  turns, with their ids, under the session's lock. A store built with its constructors keeps no
  failure semantics. The Spring AI adapter has no chat-memory store and is unaffected.
  Review fixes: a store from the provider applies each save as a change to what the saving thread
  last read (`WorkingMemorySessions.saveWindowChange`), so invocations sharing a conversation
  neither drop nor re-claim each other's turns; failed and hidden turns are matched to no window
  message in `replaceMessages` (a failed question asked again is a new turn); and the store's read
  takes a streaming invocation off the caller's thread on 1.6.0.
- `Compaction.deduplicate` keeps the copy `MemoryStore.duplicateSurvivor` elects, as the dreamed
  duplicate merge does: the highest trust, then the earliest `recordedAt`, then the smallest id
  (owner decision "highest trust everywhere"). It kept the earliest copy and never retired one
  recorded earlier than the copy it compared from, so a later copy of higher trust left both
  copies current, and the two paths disagreed. Now a REPORTED copy is retired in favour of a later
  AUTHORITATIVE one, whether they were recorded at one instant or apart. Trust can come first
  because raising it needs a credential (#515), so a writer cannot win by it.
  Review fixes (owner decisions):
  - **Behaviour change: a pin no longer elects the survivor**, on any path (compaction, the
    dreamed merge, its regrouping). Any writer may post `pinned: true`, so with a pin breaking
    ties at equal trust a plain writer's pinned near-duplicate made maintenance retire the copy it
    restated. A pinned copy is still never retired: a later pinned copy of equal trust is now kept
    beside the earlier survivor, and both stay current (#498's pinned-survivor rule is withdrawn).
  - **Behaviour change: `deduplicate` compares copies of one scope (tenant, user, agent, session)
    and one access policy only**, as the dreamed merge does. It compared every copy in the
    segment, so one agent's memory, or one under an access policy its owner could read, was
    retired in favour of another agent's copy or a copy under another policy, including at equal
    trust (the earlier copy won). Such copies now all stay current.
  - A deduplicate retirement names its survivor under `supersededBy`, as a dreamed merge's does,
    and its RETIRED journal line names it as the other record. A task revert follows that link:
    reverting the task that wrote the survivor left no copy of the fact current, because the
    revert plan could not see the retired copy; it now brings it back. For that, a copy retired in
    favour of a survivor that began later is closed at the survivor's valid-from, as a supersession
    closes its incumbent at the replacement's; a copy that restates an earlier survivor is closed at
    the pass, as before.
  - The trust gate inside `retireByCompaction` stays: a verification that lands between the pass
    reading a candidate and retiring it raises the candidate above the survivor, and it is kept.
  `CompactionSurvivorTest`, `CompactionTrustTest` (memory-core), `DreamMergeSurvivorTest`,
  `DreamRegroupSurvivorTest`, `CompactionRevertTest` (memory-facade), `CompactionPinTakeoverHttpTest`
  (memory-server) and e2e `105-compaction-pin-cannot-take-over`.
- The vectors index's erasure compaction returns only once the retention bound holds (#481). It
  waited until every generation older than the compacted one was gone, so a pruner tick that fell
  between its two extra commits let it return with the compacted generation still on disk beside
  both successors: three generation directories where the bound is two. That is the
  `ErasureCompactionTest` flake seen under load. No erased document was exposed (the compacted
  generation is clean); the bound the class documents was not met. It now waits until the oldest
  generation on disk is inside the retention window of the generation its last commit wrote.
  `ErasureCompactionTest.theRetentionBoundHoldsWhenThePrunerTicksBetweenTheExtraCommits` puts the
  tick there deterministically. Follow-up: the pass certifies the erasure once no generation older
  than the compacted one is left, as before, and only its failure to get there fails the pass
  (with the message that deleted documents may remain); a lag in reaching the retention bound
  after that is logged, not failed, since the compacted generation holds no deleted document.
- The vector collection's retention is configurable (#329): `memory.server.vectors.retain-generations`
  (`MEMORY_VECTORS_RETAIN_GENERATIONS`, default 2: the current generation and one predecessor).
  vectors' pruner, the prune a writer runs as it closes, and the erasure compaction keep that
  many. The erasure compaction writes as many extra generations as the retention (never fewer than
  two), so exactly the R newest generations are left, all written after the compacted one, for
  every R, odd or even; its extra commits run under the pass's deadline, and a pass out of time
  stops writing and fails, so the erasure stays pending. Values from 1 to 16
  (`VectorCollectionIndex.MAX_RETAIN_GENERATIONS`) are accepted; anything else refuses the start,
  whatever the index. The store records the retention an opener names (`vectors/memory-retention`),
  and an opener that names none, the CLI's embedded backend among them, keeps it rather than
  pruning to the default. `/api/v1/config` reports `vectors.retainGenerations` and
  `vectors.generationsOnDisk`. Refused at start with an object-store floor, whose bucket retention
  is `memory.server.storage.retain-generations`. In code: `VectorCollectionIndex.persistentIn(path,
  dimension|recipe, retainGenerations)` and `rebuildIn(path, recipe, retainGenerations)`;
  **breaking (unreleased API):** `rebuildIn(path, recipe)` is removed, since no surface reached it
  once the server passes the retention; pass `DEFAULT_RETAIN_GENERATIONS` for its behaviour. Other
  values than 2 are unmeasured.
- Compaction's consolidated summaries get unique ids (#508). They were named
  `consolidated-<type>-<epoch millis>`, so two segments consolidating the same type within one
  millisecond minted the same id, and one segment consolidating twice within one millisecond wrote
  its second summary over its first, leaving the first summary's sources retired in favour of a
  record that no longer held their summary. Summaries are now minted as every other write path
  mints an id, `mem-<UUID>`; the type is the record's own type and the sources stay in
  `derivedFrom`. A summary carries the `compactionSummary` metadata marker, whose value is the
  type it folded (`Compaction.SUMMARY_KEY`); anything that recognised a summary by the
  `consolidated-` prefix should read that marker. `authority=CONSOLIDATION` alone does not
  identify a summary: claim trunks carry it too. Only summaries written from this change on carry
  the marker; earlier `consolidated-*` summaries, and `mem-` summaries written between #513 and
  this change, do not. The marker is engine provenance (`EngineProvenance.COMPACTION_SUMMARY`, one
  of `RESERVED_KEYS`): every caller write path refuses it, and a caller's update of a summary does
  not carry it into the new version.

- **Breaking:** raised trust is bound to a credential, never to the request (owner decision
  "restrict first" on the #504 review). The server token proves only API access, which every writer
  holds, so before this any writer could raise trust:
  - `POST /api/v1/audit/verify` requires an `X-Trust-Credential` with the `verifier` or `operator`
    role, and `conferred` may be at most the trust `memory.server.trust.*` gives the verifier's id;
    the verification is recorded as that verifier. Without one it is 403. **A deployment with no
    credentials configured can no longer record verifications** over REST.
  - A source listed in `memory.server.trust.authoritative` or `corroborated` writes only with its
    own credential; a `POST /api/v1/memories` naming it in `source` without one is 403, nothing
    written. When `okf-import` is listed there, `POST /api/v1/okf/import` needs its credential.
    Sources listed as `untrusted`, and every source in a deployment that lists none (the default),
    are unaffected.
  - New `memory.server.trust.credentials` (`MEMORY_TRUST_CREDENTIALS`), entries
    `sha256hex:role[|role]:tenant|*:id` with roles `source`, `verifier`, `operator`; a tenant binds
    the credential to it (#458's tenant binding, for this credential). `/api/v1/config` reports the
    count as `trustCredentials`. The shape is credential identity's binding (`sources`,
    capabilities) for this one question, so S1 (#458) can absorb it.
  - `Principal.service(id, tenant, subject)`: a credentialed service acting for one subject.
  - `PUT /api/v1/memories/{type}/{id}` and the embedded CLI's `update` no longer copy the old
    version's `trust` and `verified` onto new text (#515 review): new text is recorded at the trust
    its own credential earns and unverified; the same text keeps both. Before, a plain writer could
    put its own words at a source's AUTHORITATIVE trust, or under an auditor's verification of
    other words. A projection write-back no longer carries `verified` either.
    `EngineProvenance.forNewVersion` is the one way adapters copy metadata onto a new version, and
    `TrustWritePathConformanceTest` (memory-server) and `UpdateCarriesNoTrustTest` (memory-cli)
    fail on any adapter that sets or copies trust or verifications without it or
    `TrustCredentials`.
  - Every record raised above REPORTED names what raised it in `trustRaisedBy` (the source
    credential, the verifier, or `okf-import`). **Records raised before this change keep their
    trust**: the server counts the current ones it holds at start above REPORTED with no
    `trustRaisedBy` (derived records excepted) and reports the number on `/api/v1/config` as
    `trust.raisedWithoutCredentialAtStart`, logging it at start when it is not 0.
  - An `X-Trust-Credential` that matches nothing, or is bound to another tenant, is 403 on any
    write that carries it. Two entries may not share a digest.
  - The CLI in remote mode sends `MEMORY_TRUST_CREDENTIAL` (environment only, never a flag) as
    `X-Trust-Credential` on `remember`, `update` and `import`, under the token's transport rule.
    The Spring AI and LangChain4j adapters run in process and take no trust credential.
- Index entries are keyed by segment and id (#500, #501, #502):
  - **Breaking (SPI):** `VectorIndex.delete`, `contains` and `vectorOf`, and `TextIndex.delete`
    and `contains`, take the segment (`MemoryScope`) beside the id, and `MemoryStore#vectorOf`
    takes the scope. Record ids are unique within a segment only: the summary tier numbers its
    summaries per segment (every consolidating user gets `sum-s1`), compaction names its
    summaries by type and millisecond, and `Memory.remember(Principal, MemoryRecord)` takes a
    caller's id. `BruteForceVectorIndex`, `Bm25TextIndex` and `VectorCollectionIndex` keyed
    entries by the bare id, so one user's summary replaced another user's index entries (their
    own search could no longer find it) and erasing one user deleted the other's entries until a
    restart (#500). All three now key by segment and id; `VectorCollectionIndex` stores documents
    under `<segment key>U+001F<id>` and returns bare ids from `search`. `VectorIndex` gains
    `needsRefresh(record)` and `needsReembedding(record)`, both default false.
  - A vectors collection written before this change keeps working: a document under a bare id is
    read for the segment its `_segment` column names, and `MemoryStore#reindex` (run by the server,
    the MCP server and the CLI on open) embeds that record again, once, and writes it under the
    segment-qualified id (`VectorIndex#needsReembedding`). Its stored vector is not reused: when one
    tenant's upsert had replaced another's entry and the first tenant's record was later refreshed
    (an invalidation, a verification), the bare document held the first tenant's attributes over
    the second tenant's vector. A tenant whose entry was replaced outright is embedded by the same
    reindex. Documents already under the qualified id are never re-embedded. If that embedding
    fails, `reindex`/`reindexAll` throws and the records not yet reached keep their bare-id
    documents: a library caller that catches the failure and keeps serving keeps serving vectors
    that may belong to another tenant, until a reindex completes. The server, the MCP server and the
    Spring AI autoconfiguration do not catch it, so their startup fails instead.
  - The vectors index no longer serves a document deleted since the last commit from its vector
    cache (every commit of the collection, the erasure purge's included, ends that window), and a
    record rewritten under another agent of its segment is one search candidate, not
    two.
  - The same reindex rewrites documents written before #486 without a `_claims` column, so a
    known-time recall no longer gives a closed record a slot that hydration then drops (#501).
  - A `_claims` value that is the bare `2:` marker or holds an unparseable segment no longer makes
    every known-time search over its document throw; it is read as holding fewer claims (the
    document is over-included and hydration's exact check removes it), counted in the vectors
    index's `diagnostics()` as `malformedClaims` until the document is rewritten, and rewritten by
    the reindex (#502).
  - The check that refuses a system derivation citing a source in another segment reads a
    store-level id-to-segments lookup instead of the vector index's bare-id `contains`. The lookup
    fills itself from the document store's record keys on first use, so the check holds on a store
    opened without a reindex and on one that reindexed only some segments, as the CLI does.
- **Breaking (`/api/v1/config`):** `admissionPolicy` reports only the default write policy
  (`default: admit=... supersede=...`); the per-segment overrides it used to list after `; ` are
  reported as a count in the new `admissionPolicyOverrides`, and `profile.admission.scopes` reports
  the profile's override count (`0` with none) instead of its `tenant/scope=...` entries. Both
  named every segment with its own policy, and a segment's name is a tenant's user id; this applies
  the owner's count-only decision for `attachments` (#499 review). `profileHash` hashes each
  override's policy but not the segment it names, so it cannot confirm a guessed segment; renaming
  an override's segment, or moving policies between segments, no longer changes it, while
  changing the default policy, any other profile field or the set of override policies does. The
  boot log prints the default policy and the override count instead of every override (#504
  review).
- Native image (#409): `:memory-cli:nativeCompile` builds the `memory` executable on Linux x86_64
  and macOS aarch64; it built `memory.so` / `memory.dylib` because the native build tools plugin
  (0.10.6) sets the main binary's `sharedLibrary` convention to true whenever `java-library` is
  applied, which the root build does for every module. The CLI states `sharedLibrary.set(false)`,
  and picocli's annotation processor (`picocli-codegen`, compile time only) now writes the command
  classes' reflection configuration, without which the executable failed creating its version
  provider. The `native-image` workflow's smoke test fails unless the image is an executable that
  answers `--version` and `--help`; it no longer passes on a shared library or a binary that fails
  at runtime. The `-H:+BuildReport` diagnostic is removed.
- Follow-ups to the #489 review (#496, #497, #498):
  - Erasing one segment no longer drops another segment's admission lookups (#496). The erasure
    removed the erased record ids from every segment's claim-key, content-hash and derived-source
    lookups, so another tenant holding a record with the same id lost its duplicate detection,
    supersession, derived-source cascade and fact-extraction vocabulary for that record until a
    restart. Only the erased segment's entries are removed now.
  - `RoutePrincipalConformanceTest`'s configuration-report filter drops only `MemoryStore`
    accessors that take no argument and return a primitive, a `String`, a `Map<String, String>`,
    an `Optional<String>` or a store (#497); before, it dropped every `MemoryStore` call without a
    memory model type, including `vectorOf(id)` and writes such as `applyPredicateConsolidation`.
    `ErasureLedger` is checked as a store, so `erasureLedger().entries()` (every tenant's
    certificates) on a route is a finding. The report's existing reads are each allowlisted by call
    site with the reason they are safe.
  - The dreamed duplicate merge keeps the highest-trust copy, and the earliest among equals (#498;
    a pinned copy no longer wins at equal trust, see the `Compaction.deduplicate` entry above). It always kept the earliest, so a later
    copy of higher trust was never merged. `deduplicate` now elects by the same rule (see the
    entry above).
  - When one proposal invalidates a duplicate group's survivor, the group is regrouped around a
    survivor elected by the same rule (`MemoryStore.duplicateSurvivor`, shared by the stage and
    the regrouping) over every open copy of the group, a pinned one included, not around the
    earliest proposed copy still open (#499 review, #504 review). Before, the regrouped merge
    could close a CORROBORATED copy in favour of a REPORTED one, which acceptance refused, or miss
    a pinned copy of higher trust, and the real merge waited for the next run.
- **Breaking:** `GET /api/v1/attachments` requires `userId` (and takes `namespace`); without it
  the answer is 400. It lists only the caller's attachments and those onto its segment. A client
  that listed every attachment must now ask per user. `/api/v1/config` reports `attachments` as a
  count (`0` with none), never the list. Both are owner decisions on the #489 review.
- Principal bypasses (#474, #157, #473, #268):
  - Erasure runs as the approver the `ErasureAuthority` established, a service principal acting
    for the subject (`ErasureAuthority.Decision.Allowed#principalFor`), on the REST route and the
    embedded CLI alike. Before, it ran as `Principal.user(subjectId)`, so the certificate's
    `issuedBy` was the subject whose data went. The certificate and the response now name the
    approver; the body's `issuedBy` (CLI `--issued-by`) is an unauthenticated claim the authority
    receives and is never certified. `ErasureAuthority.sharedSecret` approves as
    `shared-secret-holder` instead of echoing the request's `issuedBy`, and an `Allowed` naming
    nobody is refused. The capability check before the authority is asked needs credential
    identity (S1, #458).
  - `RoutePrincipalConformanceTest` reads the bytecode of every server route, and of the memory-mcp
    catalog behind `/memories/tools/{name}`, and fails when one reaches the memory without the
    caller's principal (an unchecked twin of a checked method, a raw store call, an operator route
    acting as the data subject). `RetirePathConformanceTest` enumerates every call outside
    `MemoryStore` to a retiring method and requires each to state its gate.
  - `POST /api/v1/audit/verify` records the request's principal as the verifier (stamped in
    `SecuredMemoryStore.verify`, so every path does); the body's `by` is optional and ignored, and
    a read-only attachment refuses the verification. Fact extraction on `POST /memories` is offered
    only the predicates of claims the caller may read (`Memory.knownPredicates`), so another
    agent's private relations never reach it. `GET /api/v1/attachments` takes `userId` (required)
    and `namespace` and, like the answer to `POST`, lists only the caller's attachments and those
    onto its segment (`Memory.attachments`); before, both listed every tenant's.
  - An accepted dreamed merge (`MemoryStore.retireInFavourOf`) keeps a pinned target and one above
    the survivor's trust, as compaction does, with a `REFUSED` journal line, and the outcome says
    `not applied`. The duplicate-merge stage no longer proposes such a target, so it is not proposed
    and refused on every run.
  - The vocabulary offered to an agent's fact extraction leaves other agents' claims out through an
    owner index, without reading them; a call reads about one record per relation offered.
  - `Attachments.describe()` (every tenant's attachments) is removed; `describeFor(principal)` and
    `count()` replace it.
  - Without `X-Erasure-Credential` (CLI: `MEMORY_ERASURE_CREDENTIAL`) an erasure or its status is
    refused before the authority is asked (`ErasureAuthority.decide`): holding the credential is the
    erasure capability until S1 (#458).
  - Working-memory tests #157 asked for: read-only, cross-user, cross-tenant and stray-agent
    appends and clears refused (`WorkingMemoryPrincipalTest`), the MCP server's read-only and
    other-user tests extended to `working_memory_add` and `working_memory_clear`, and e2e scenarios
    85 (erasure issuer) and 86 (working-memory writes under a read-only attachment).
- #226 blend normalisation measured: three scales for the relevance fed to the recency and
  importance blends (raw, divided by the candidate maximum, rank mapped to [0, 1]) on
  LongMemEval-S, HotpotQA and 2WikiMultihopQA. No arm differed from the shipped one (divide by
  the maximum, #377) beyond two questions' worth, so it stays the only behaviour and the
  alternatives are not shipped. Record:
  [`benchmark-results/2026-12-03-226-blend-normalisation`](benchmark-results/2026-12-03-226-blend-normalisation/README.md).
- Vectors index: default recall no longer comes back empty when closed records crowd the query
  (#494). A short answer from the engine's filtered search, plus the tombstones, was read as "no
  more results", so with 90% of 20,000 records closed and nearest the query, `MemoryFilter.any()`
  and valid-time recall returned 0 where the exact scan returned k (the engine's traversal returned
  0 of the 2,000 matches at a fetch of 18,011). Now one rule serves every filter path: a short
  answer is final only when it holds every live record; otherwise the engine gets one widening to
  twice the fetch, and then (or at once when that would reach the filter's candidates or half the
  collection) the candidates are scanned exactly, so a filter matching fewer than k costs at most
  two engine passes and one scan. The `_claims` column rounds a claim's recordedAt up, so a claim
  recorded later in the known-time's millisecond no longer closes a window `MemoryFilter.matches`
  leaves open, and keeps only claims that change some known-time's answer (lossless; claims that
  arrive in time order keep one; not capped, since a cap made a closed record take a k slot and
  left recall short). New values carry a version marker; a value without one, written by
  d18fb7b2 with recordedAt floored, is read one millisecond later, so collections written before
  this fix need no rewrite (`CrowdedClosedRecordsTest`, `ClaimsEncodingTest`,
  `RetroactiveClaimsRecallTest`, `ShortFilteredAnswerCostTest`, `LegacyClaimsEncodingTest`,
  `RecallBehindClosedRecordsHttpTest`).
- Recall and PII fixes (#478, #480, #479):
  - Recall fills k behind unreadable records (#478). When records the caller may not read
    (another agent's private ones, ones held for clearance, pending ones, a granted owner's beyond
    the cap) filled a retriever's `k × overFetch` window, secured recall returned fewer than k, or
    none. Now, only when the first window comes back short: an isolated agent's readable owners
    travel into the index as a filter (`MemoryFilter.ownedByAnyOf`, pushed down by the vectors
    index), and what cannot travel is fetched at twice the depth up to
    `memory.server.retrieval.deepening` (default 16) times the first depth. A recall that stops at
    the cap returns what it found and is counted (`recallDeepening` and `recallDeepeningCapped` on
    `/api/v1/config`). The window and the deepening count with one rule (readable, current, known,
    not pending, within a grant's cap), and each record is decoded once per recall. A recall whose
    first window fills ranks exactly as before. Small tenants got empty semantic results from a
    shared vectors index: a filtered search answered from the engine's post-filter pool, so a filter
    matching few records came back short or empty (measured in the review on a 60k collection: a
    6-record segment got 0 of 6, a 50-record one 0 of 40). The vectors index now scans a selective
    filter's candidates exactly (a segment's ids, by agent, kept beside the collection), with no
    engine search, when they are at most an eighth of the collection or four times what was asked
    for; otherwise a short filtered answer widens the engine's pool until it covered the collection
    (`SmallSegmentSearchTest`; `RecallFillsKBehindUnreadableTest`, exact scan and vectors,
    semantic and hybrid, with bounded search counts; `RecallFillsKBehindPrivateHttpTest`; e2e
    scenarios 94, 95 and 96, which also cover `memory.server.index` and the deepening cap).
  - Under agent privacy, a stored summary, arc, global or trunk that names no agent but whose
    derivation trail reaches another agent's record is read as that agent's (#480): written while
    agent privacy was off, it restated several agents' records and every agent read it once privacy
    was switched on. It is hidden from that agent's recall, get, since and history and journalled;
    the user still reads it, and nothing is retired or re-derived (the rebuild is #488). Only engine
    derivations (CONSOLIDATION authority) count, never a caller-stated `derivedFrom`. Each engine
    derivation that names no agent is stamped at write time with the agents it restates
    (`restatesAgents`, a key only the engine writes), so reads never walk it; a legacy record
    without the stamp is walked once per version and hidden past 1,000,000 records
    (`LegacySummaryAgentPrivacyTest`, `DerivedOwnersStampTest`).
  - `RegexPiiProtector` no longer flags Unix timestamps (a bare 13-digit run starting with 1, or a
    bare 10- or 13-digit run from 2000 to 2033-05-18 after a timestamp label) or ISBNs (ISBN-13 by
    prefix and check digit, ISBN-10 only after an ISBN label) as phones, nor ISBNs as cards (#479).
    A phone label (tel, phone, mobile, ...) before the number wins over both, and a bare 10-digit run
    with no label stays a phone. Corpus rows for both, and every phone main flagged still flagged.
- Admission correctness (#64, #125, #293):
  - Every admission decision now names the record that holds the posted text, checked for each
    decision kind on the engine (`AdmissionOutcomeConformanceTest`, which fails when a new kind is
    added without a case) and over REST (`AdmissionResponseConformanceHttpTest`). The journal line
    of a claim left standing because it was less trusted (`SUPERSESSION_REFUSED` from
    `ContradictsUntrusted`) now names the incumbent as `otherId`, as the policy-denied case already
    did; before, it named nothing, so the incumbent's journal history missed the line.
  - New: `POST /api/v1/memories/task-revert/preview` and `/apply` (#293), on the facade as
    `Memory.previewTaskRevert` / `applyTaskRevert`, undo one task's direct writes: a dry run bound
    by fingerprint, then retirement of the task's records and reinstatement of the beliefs only
    the task superseded as new versions (the original closed at its own valid-from), with a review
    item where another writer changed the belief since or a task write is pinned. Held to
    `invalidate`'s per-record checks; an agent reverts only its own writes and the user names an
    agent's task with `writerAgentId`; a non-HUMAN authority may not retire a HUMAN-authored
    record. Replaces `MemoryStore.revertRecords`, which no surface reached. Not exposed over MCP or
    the CLI. A retired task write that was held for review has its review item withdrawn (resolved
    DISMISS, reason naming the revert); settling a resolved item is refused with how it was
    resolved.
  - A record's journal history (`AdmissionJournal.history`, `GET /api/v1/audit/journal`) now also
    includes lines about other records that name it as `otherId` (a claim that superseded it, one
    it left standing, a duplicate of it), following a supersession forward. `Memory.journalHistory`
    filters every returned line as the journal itself does, so a line about a record the caller
    may not read never comes back (`JournalReadPathsConformanceTest`).
  - A time-travel read with a known-time now reads validity as known then: a claim recorded after
    `knownAt` no longer closes the window. Fixed in recall, `MemoryFilter.matches` (and so
    `GET /api/v1/records?validAt=&knownAt=`) and the CLI's `--as-of --known-at`. The vectors index
    stores each record's claims in its document metadata (`_claims`) so its exact path reads the
    same way; its pushdown leaves the validTo bound out under a known-time, and the index checks
    every candidate exactly before cutting to k, deepening until k hold, so recall returns what
    the brute-force index returns (`KnownAtParityTest`, `ClosedNeighboursDoNotUnderfetchTest`).
    Before, recall `asOf(t)` after a later retraction returned nothing.

- CI hygiene and tests that could not tell on from off:
  - The e2e job runs on pushes to main as well as on pull requests; before, a merge never ran it.
  - New nightly workflow `e2e-slow.yml` (also `workflow_dispatch`, and any PR that edits it) runs
    the `slow:` scenarios alone (`-Pe2e.slow=only`, new) on one cached copy of the weights (about
    3 GB, mostly Qwen3.5 4B), lists every scenario it ran in the job summary, and fails when a slow
    scenario is skipped, fails or is missing from the results. ent-09 is one of them. `-Pe2e.slow` now refuses a value
    other than `false`, `true` or `only` instead of reading it as `false`.
  - The tool-loop test of the Spring AI advisors (`ToolLoopTest`) runs on every supported line, the
    2.0 baseline build included, through the framework's advisor-level tool loop. Before, it ran
    only in the 2.1 matrix cell because it was written against the 2.1-only `SessionAdvisors`;
    `SessionToolLoopTest` keeps that recipe on 2.1 and reuses the same driver.
  - `RealEmbeddingRecallTest`, `IndexRouteParityTest` and `ReadmeSnippetsTest` fail under CI (the
    `CI` variable set) when their model cannot load, instead of skipping. They read MiniLM from the
    model-weights cache the build job restores (#477).
  - The build and e2e jobs each write their own weights cache entry (`modeljars-build-*`,
    `modeljars-e2e-*`). With one shared key the build job, which runs first, saved it holding only
    the weights it loads, and the e2e job could never add its own.
  - Stronger assertions, each shown failing against a mutation main's version passed:
    `MemoryRecallAdvisorBudgetTest` (a budget that fits two of three memories drops the tail and
    says so), the LangChain4j retriever test (relevant memories only, the limit, the caller's
    segment) and `OneProcessPerDataDirTest` (a reopened store keeps what was written, accepts
    writes and holds the lock).
  - Removed: the unused Mockito test dependency; the workbench's QUERY and DELETE step types, which
    no scenario used and whose handlers did nothing; the workbench's `expectedOutcome` field, which
    nothing read (its text is kept as comments); and the `SweFailureGateSweep` stub, which had no
    loader, runner or task (#295 stays open; the experiment README says it has not run).
- Three retrieval switches that existed only inside the engine are reachable, all off by default
  and unmeasured: `memory.server.retrieval.fusion` = `rrf` (default) | `additive` | `adaptive`
  (#71, #12; `RetrievalSettings.withFusionType`), `memory.server.rerank.difficulty-gate` = a cosine
  in `[0, 1]`, `0` off (#289; `withDifficultyGateThreshold`), and
  `memory.server.retrieval.intent-gate` = `off` (default) | `heuristic` (#391;
  `HeuristicIntentClassifier`). `/api/v1/config` reports `fusion`, `rerankDifficultyGate` (blank
  with rerank off) and `intentGate`, and counts what the precision stage did since start as
  `rerankRuns`, `rerankSkippedByGate` and `rerankSkippedByIntent` (`MemoryStore` accessors of the
  same names). The server refuses to start on a difficulty gate without
  `memory.server.rerank.enabled=true` or over lexical-only retrieval, and on `intent-gate=model`,
  since no model-backed intent classifier exists. The intent gate no longer raises claim-walk depth
  for an entity query: `graph-hops` means the same with the gate on or off (an operator's `0` stays
  `0`), and the unused `Intent.isEntity`/`Intent.isTemporal` are removed (the temporal channel boost
  they were meant for is unbuilt, #391). The facade gains `Memory.Builder.intentClassifier`, and
  `MemoryStore.intentClassifier()` reports what is installed.
  `ClaimGraph.depthFor` applies `graph-hops` as a hard cap with nothing under it: `graph-hops=1`
  walks exactly one hop (it walked two, because the question-derived minimum of 2 was applied
  after the cap). Caps of 2 and above are unchanged.
  From the #451 review:
  - The difficulty gate decides from the served records' semantic scores only: a record held for
    review, or one the caller may not read (another agent's private memory), no longer skips the
    caller's rerank. `MemoryStore.recall` gains an overload that takes a `served` predicate, and
    `SecuredMemoryStore` passes its read check.
  - `AdaptiveFusion` keeps the candidates of a zero-weight channel, ranked last, instead of dropping
    them. Every fusion now returns the union of its inputs truncated to k.
  - The server refuses `intent-gate=heuristic` without `rerank.enabled=true`, and a non-default
    fusion with a single retriever.
  - `HeuristicIntentClassifier`'s temporal rules are bounded. Conditional "when", "whenever",
    numerals, units, sizes and "what happened to X" are no longer TEMPORAL; this is checked by a
    labelled functional corpus (since extended, below).
  - `describe()` prints `rrfK=` for rrf only.
  - The Spring AI starter gains `integrallis.memory.retrieval.{fusion,difficulty-gate,intent-gate}`
    and `integrallis.memory.rerank.{enabled,over-fetch}`, which uses the application's `Reranker`
    bean. A gate with no reranker stops the context.
  - Secured recall skips records the caller may not read before the result is cut to k and before
    the reranker sees it. An agent now gets up to k of its own memories when another agent's private
    ones rank above them; before this it could get none. The read still journals what isolation
    withheld. Each retriever still fetches `k × overFetch` candidates.
  - From the #451 re-review: an unreadable record is removed from every channel's ranking before
    fusion, so it shapes neither the rank nor the score of what is served. The claim walk builds its
    graph only from claims the caller may read, so a walk narration never carries another agent's
    private claim. A granted owner's records over the grant's cap take no result slot and are not
    touched. The access-denied journal line counts only records withheld from the result: those
    that held one of the first k fused positions, or were over a cap. `MemoryStore.recall` takes a
    `RecallAccess` (readable / admit / withheld) instead of a predicate. A claim walk counts claims
    read through a grant against the grant's cap together with the served records, so a walk never
    narrates more of a granted agent's claims than the cap allows. `ClaimGraph.assemble` no longer
    has an unfiltered overload: every graph is built through a readable predicate.
  - The heuristic intent gate is deliberately narrow. It skips rerank only on "when did/was/were",
    "how long ago", an ISO date or an explicit calendar date (TEMPORAL), and "is that still true"
    or "does this contradict" (CONTRADICTION); every other query reranks, plainly temporal ones
    included. The labelled corpus has 75 queries and requires zero false skips.
  - A grant spent by a claim walk is journalled as GRANT_USED whether the walk is narrated or
    listed (`RecallAccess.walked`). The REST walk route builds its graph with the same read
    predicate as recall (`SecuredMemoryStore.mayRead`: evaluator READ, clearance included, and
    agent isolation), not agent ownership alone. A trunk, built or re-derived, takes the highest
    sensitivity and the narrowest visibility of the claims it narrates, so a CONFIDENTIAL claim's
    text no longer lands in a default-access trunk. Summaries and trunks share one rule:
    #477's summary-access helper moves from `Consolidation` to `AccessPolicy.narrowest`.
- memory-e2e gains an enterprise scenario suite (`60-ent-01` .. `80-ent-21`,
  `memory-e2e/ENTERPRISE-SCENARIOS.md`): a Slack-like workspace driven over HTTP against the booted
  server, using synthetic functional fixtures rather than a benchmark. Fourteen scenarios pass,
  among them ent-11 and ent-21, whose gaps (#462, #466) #477 fixed. Six fail on open gaps, each
  marked `expectedToFail` with its issue: #476 (the REST slice of #388), #459, #460, #461, #463 and
  #464. The mapping gap is filed as #457 and identity as #458. One (`slow:`) needs the local
  extractor. The harness gains `expectedToFail:` (a gap scenario runs and must fail at the named
  step with the named status, failed expectation, optional response text and no unlisted failure;
  failing otherwise, aborting, or passing fails the build) and a `parallel` step kind.
- Concurrency, PII and request-field fixes (#466, #470, #471, #462, part of #473):
  - `ModelJarsEmbedder` serialises every call into its model (#466). The pure-Java
    `GgufEmbeddingBackend` is documented not thread-safe, and the server's pool of one handed a bare
    instance to concurrent writes: CI saw 17 of 50 concurrent writes fail with 400 "batchIndex out
    of range". Concurrent calls on one instance now return vectors bit-identical to sequential ones
    (`ConcurrentEmbeddingTest`, EmbeddingGemma and MiniLM; e2e scenario 38 at one worker). The
    javadoc's "the handle is thread-safe" claim is corrected. `LocalReranker`, `LocalDecisionGate`
    and `LocalChatModel` (batch 1) already serialised their calls; the summariser and extractors go
    through `LocalChatModel`.
  - `MemoryStore#forget(scope, id)`, the single-record hard delete, is removed (#470, owner decision).
    The workbench's delete retracts (a journalled invalidation); records leave the store's bytes only
    by segment erasure.
  - Every route that binds a JSON body refuses a field it does not take with a 400 naming it (#471):
    record bodies (store and search included, which used to accept and report unknown fields),
    nested records, map bodies (each declares its keys with `@RequestKeys`), and `/tools/{name}`
    (the tool's declared parameters). Search fields bound for the reference harnesses but not
    applied are still accepted and named in `Memory-Ignored-Fields`. The MemoryAgentBench adapter
    stopped sending `enableMacroAttention` and `authority` on search, which had no effect.
  - PII patterns no longer flag versions, dates, semver, ports or private hosts (#462), pinned by a
    labelled corpus (`RegexPiiCorpusTest`, 50 rows). Owner decision (2026-12-02): only a public
    IPv4 address is PII; private, loopback, link-local, CGNAT, documentation and reserved addresses
    are not. When PII handling
    raises a record's sensitivity, its metadata carries `piiSensitivity` (e.g.
    `INTERNAL->CONFIDENTIAL (PHONE)`) and the write response's message says agents cannot read it; a
    finding no longer lowers a record already above `CONFIDENTIAL`.
  - A record withheld from a recall because the caller is not cleared for it leaves no hint in the
    response (#462, owner decision 2026-12-02). Operators get a count only:
    `recallWithheldByClearance` on `/api/v1/config`, and one `ACCESS_DENIED` audit-journal line per
    such recall with the count and the caller's id, never a record id or content
    (`SecuredMemoryStore.recallWithheldByClearance`).
  - Review of the above (#477):
    - The phone pattern again catches every real number main's pattern caught
      (`NoRegressionAgainstMainPhonesTest`, main's pattern as the oracle): `612 345 678`,
      `+1.415.555.0192`, `tel:+14155550192`, `Phone:415-555-0192`, `415-555-0192x123`,
      `https://wa.me/14155550192`, `01.23.45.67.89` and slash-separated pairs. A global unicast
      IPv6 address outside `2001:db8::/32` is now PII like a public IPv4 address. The corpus has 66
      rows.
    - PII notes and the raised sensitivity are recomputed on every update, never copied forward
      (REST `PUT`, the CLI's `update`, both through `SecuredMemoryStore.supersede`). Projection
      write-back, which runs on the unsecured engine with no PII protector, drops the notes and
      keeps the old reading's access policy, so an edit never lowers a record's sensitivity.
    - The stdio MCP server in memory-mcp no longer strips arguments a tool does not declare, so the
      catalog's refusal names them there too.
    - Unknown fields are refused inside records held in a `Set`, an array, a `Map` with string keys
      or an `Optional`, and the route guard fails on a body shape the check cannot descend into.
    - Every `/api/**` route refuses a query parameter it does not declare, with a 400 naming it
      (`QueryParametersGate`): a misspelt `agentid` read as the user.
    - Search refuses `includeRaptorSummaries` or `includeRaptorLeaves` set to false: there are no
      RAPTOR tiers to exclude. True, the reference's default, is still accepted and reported.
    - Consolidation under agent privacy runs one tier per writing agent: it reads as that agent and
      writes summaries into its scope, so they are exactly as private as their sources. Before,
      every agent store answered 403 although the record was written. A tier is now built over its
      whole segment, not the first caller's narrowed scope. A consolidation failure after an
      admitted write never fails that write: it is counted (`consolidationFailures` on `/config`)
      and logged.
    - CI's build job restores the model-weights cache, so `ConcurrentEmbeddingTest` runs its
      EmbeddingGemma cases there; scenario 38 checks the stored vectors semantically.
  - Re-review of #477:
    - Per-agent consolidation tiers number summaries in their own namespace (`sum-<agent>-s1`), and
      every summary id, the global's included, is checked against the whole segment under the
      system view (`Consolidation.Backend.idTaken`), never as a principal that can be refused.
      Before, only the first tier in a segment consolidated and `POST /consolidate` could answer
      403. A summary takes the highest sensitivity of its sources.
    - The withheld-by-clearance journal line (`recall withheld-by-clearance caller=... count=...
      level=... clearance=...`) is shown by `Memory.journal`, `journalHistory` and the projection
      log only to a reader cleared for its level; operators read it in the journal file.
    - A model failure is an `InferenceFailedException` (memory-api), raised by `ModelJarsEmbedder`
      and `LocalReranker`, and the server answers it with 503 instead of 400. An input longer than
      the model's context is still the caller's 400.
  - Final review of #477:
    - Consolidation tiers and admission-quota counters are keyed by records, not joined strings:
      user `xk#agent:bob` shared a tier with user `xk` writing as agent `bob`, and the second
      segment was never consolidated.
    - EmbeddingGemma 2's over-length refusal ("sequence length must be in [1, N]") is recognised
      beside "context length", so the text is split, not answered 503 (integrallis/models#565 asks
      for a typed exception).
    - A summary takes the narrowest visibility of its sources as well as their highest
      sensitivity: a summary of an agent's PRIVATE records is PRIVATE to that agent, of two
      owners' private records SHARED with only the grants every source carries.
  - `POST /api/v1/memories/consolidate` acts as the caller (part of #473): it takes an optional
    `agentId` and is refused, as `/maintenance` is, to an agent while agent memories are private and
    through a read-only attachment (`Memory.requireMayConsolidate`).
- Object-store floor, fourth review (#455 follow-up): every commit attempt whose outcome is not
  settled stays in the floor's marker until a commit of the process lands (keeping only the latest
  forgot an earlier one, whose late landing after a restart then looked like another writer's: the
  directory refused to open or fenced itself). The per-process session in attempt keys is a full
  UUID. The fault simulation replays any request still in flight, not only the latest, models a
  twin with the writer's id committing first (first to commit wins, nothing committed is lost) and
  weights the 412-after-apply fault up; `tools/floor-mutations/mutate.sh` reports a mutation as
  caught only when a seed fails with the invariant that mutation breaks.
- Infrastructure for representative usage tests (test only; nothing changes for a deployment):
  - **Recorded-model replay**, `ChatReplay` in memory-inference: `record` writes a real local
    model's answers to a versioned fixture (format `memory-chat-replay` version 1, naming the
    coordinate, the weights' SHA-256, backend and chat template), `replay` serves them without
    opening the model and fails loudly on a prompt nobody recorded. `LocalChatModel` names its
    artifact (`provenance()`). memory-inference now declares jackson-core, already on its runtime
    classpath through ModelJars.
  - memory-server: `memory.server.testing.enabled` (default false) and
    `memory.server.testing.chat-replay.mode` / `.dir` (default off). Any chat replay mode stops
    the server unless the test-only switch is on. `/api/v1/config` reports `testing`,
    `chatReplay`, `chatReplayDir`, `chatReplayFixtures`, `chatReplayServed`,
    `chatReplayRecorded` and `chatReplayMisses`; a replayed stage's route starts with `replay`.
  - memory-e2e: an `agentTest` source set and CI job (pull requests and main) for scripted
    agents against the booted server; ScenarioRunner step kinds `task.begin`, `task.note`,
    `task.end`, `task.status`, `corpus` (a published, SHA-256-pinned dataset slice with pinned
    per-item outcomes) and `mcp` (memory-mcp-server over stdio on the server's data directory);
    scenarios 90 to 93.
- Fixes from the review of #456 (admission):
  - **Admission quota.** The quota is per writer, keyed on the segment's user, never on the
    `authority` a write claims, so naming another authority no longer gets round it. Agents share
    their user's count until agent identity is bound to a credential (#458 S1): an unauthenticated
    `agentId` could otherwise be rotated to reset it. `AdmissionQuota`'s methods take that writer
    (`AdmissionQuota.writerOf(scope)`) instead of a `WriteAuthority`.
  - Exact duplicates, and updates that change nothing, are neither refused nor counted.
  - A PUT past the quota is a 429 that leaves the old version current. Before, the old version was
    closed and nothing was stored.
  - A session promotion past the quota keeps the refused memories staged, listed in
    `PromotionResult.keptStaged()`. `POST /api/v1/sessions/{id}/promote` answers 429 when it
    admitted nothing, and otherwise names what it kept.
  - The in-lock quota refusal reaches the governor, as the fast-path refusal does.
  - **Typed decision gate.** The gate is never asked about a closed record, so an update cannot be
    dropped as a duplicate of the version it replaces.
  - The gate is asked about exactly the incumbent adjudication acts on: the most-trusted open claim
    whose text differs. Ties between equally trusted claims now fall to the one valid from latest,
    then recorded latest, then id, on both the gated and the ungated path.
  - A gate DUPLICATE passes the same validity check exact dedup applies. A gate NEW means no
    supersession and nothing more: near-duplicate handling and the write run as they do when the
    rule finds no incumbent.
  - A perfect-oracle gate now decides as the ungated rule does over 150 random sequences of writes.
  - The gate is asked before the write lock on every write route: admit, PUT (`supersede`),
    `admitForSupersession`, and the OKF re-import through the new
    `MemoryStore.atomicallyGated`. The answer is re-validated under the lock on the incumbent's id,
    content hash and validity.
  - Every lookup the gate and quota path makes goes through one candidate lookup with an access
    view (all records for now), which also keys prepared answers. Prepared answers are keyed on the
    segment, claim key, text and view rather than the record id, so an OKF re-import whose carried
    verifications change still uses the answer asked for it. A dreaming proposal's acceptance
    prepares its answers before taking the lock, too, on each record as admission will store it
    (the secured store's `admissible`, PII rewrite included) and, for a SUPERSEDE, with the version
    it closes (`MemoryStore.GateCandidate`). Answers are kept by position, so two records sharing a
    claim key no longer misalign.
  - Every read admission makes goes through the candidate lookup and its view: the update path's
    exact-duplicate check, the reasserted-reading lookup, the known predicates used for widening,
    the gate's incumbent, and the near-duplicate neighbours. The neighbours are over-fetched until
    enough visible ones are found, so hidden neighbours cannot push a visible near duplicate out.
    A view's id names one rule for the life of the process.
  - `/config` adds `decisionGateDiscarded` (stale or late answers), `decisionGateModelCalls`,
    `decisionGateStaleFallbacks` and `decisionGateUnderLockFallbacks`; `decisionGateCalls` counts
    answers applied. A timed-out classification is not interrupted; its late answer is discarded.
  - A gate that throws, answers nothing usable or exceeds
    `memory.server.admission.decision-gate.timeout` (default `PT10S`) no longer fails the write:
    the (subject, predicate) rule decides, and `/config` adds `decisionGateFailures` and
    `decisionGateTimeout`.
  - `LocalDecisionGate` still serialises its one runtime, behind a lock it waits for no longer than
    that timeout. It sends the two memories as one JSON object, so neither text can pose as the
    other.
  - The one-argument `MemoryStore.typedDecisionGate` uses `DEFAULT_GATE_CONTRADICTS_AT` (0.8) as
    every other entry point does.
- Fixes from the review of #454. **Agent isolation in admission:** while agent memories are
  private, admission compared a candidate with every record of the segment, so one agent's
  `remember` of a claim closed another agent's private claim and its decision named that record;
  an OKF import, reading a concept's history segment-wide, superseded and re-verified another
  agent's reading and reported its id. Admission now compares a caller's write only with records
  the caller may write (`SecuredMemoryStore.mayTouch`: write permission plus agent ownership), the import reads a concept's history through the same filter, and an
  agent-scoped import's record id mixes in the agent, since the content hash covers the segment
  but not the agent and two agents importing one text named, and overwrote, one record. **Every
  engine write that compares with existing records now takes the acting reach explicitly**
  (`MemoryStore.CandidateAccess`, one type with #475's view, #469 review): `MemoryStore.admit`, `supersede`, `admitForSupersession`,
  `supersedeReading`, `addVerifications`, `WorkingMemorySessions.promote` and
  `ProjectionWriteBack.apply` cannot be called without one, so a supersede's replacement (REST
  PUT, a dreaming replacement), a session or task promotion (REST promote, the Spring AI and
  LangChain4j capture) and an import are held to the writer's reach like a `remember`; the
  system's own writes (consolidation, benchmarks, tests of the engine) pass
  `CandidateAccess.system(reason)`. **Security fix, a behaviour change with isolation off too:** the
  reach is write permission, which includes clearance and visibility, so a writer no longer closes
  a record it cannot write (a lower-clearance agent's claim used to supersede a CONFIDENTIAL
  incumbent), and a record it cannot write is not deduplicated against either: the same text from
  that writer is stored again, as its own record, rather than reported as a duplicate (which named
  the record). Cross-agent supersession with isolation off is unchanged between writers who may
  write each other's records. **Trust:** an imported verification
  conferred CORROBORATED for any `by` in the bundle; it now confers the trust the receiver gives
  the import (`TrustPolicy` source `okf-import` on the server, REPORTED embedded), which is also
  the records' own trust. **Erasure route:** the controller is registered only when
  `memory.server.erasure.enabled` is true (the `ErasureRouteGate` interceptor is deleted), so a
  disabled server answers every method and path variant exactly as for any unknown path; the
  CANTOR restore guard moved to `ErasureRestoreGuard` so it stays registered; the CLI recognises
  the disabled route by a 404 without the memory-server envelope. **Import bounds:**
  `memory.server.okf.max-files` (default 1000) and `memory.server.okf.max-bytes` (default
  10,000,000) answer 413 before anything is written, colliding paths (a file that is also a
  directory, names differing only in case) answer 400 instead of 500, and `/api/v1/config`
  reports `okf.maxFiles` and `okf.maxBytes`. **Forget:** applying a dry run that listed only part
  of what matched (more than 100) without naming ids is refused, nothing retired. **Embedded
  erase:** a purge pass that fails after the erasure reports "erased, purge pending" as a warning
  with exit 0. **Erasure switch:** `memory.server.erasure.enabled` is parsed once
  (`ErasureSwitch`), strictly: `true` or `false`, anything else refuses to start; the route's
  registration, `/api/v1/config` and the startup line read the same value (before, "on" reported
  enabled on a server with no route). **Paths:** collisions are checked after NFC normalisation and
  case folding, so names a case- or normalisation-insensitive file system would merge are refused
  with 400; a path's bytes count toward `max-bytes`. **Request bodies:** every API request body is
  capped before it is parsed, `memory.server.max-request-bytes` (default 32 MiB), 413 unread,
  reported as `maxRequestBytes`. **With #475 (round c):** the access view is one type,
  `CandidateAccess`, required on `admit`, `supersede` (no longer hardwired to every record),
  `admitForSupersession`, `supersedeReading`, `addVerifications` and `atomicallyGated`; its
  identity is its id, a value, with no process-wide registry (the registry refused a second request
  with a fresh lambda and never shrank). The structure guard now follows every method reachable from
  those entry points and forbids any reference to the raw indexes (`idsBy*`, `documents`,
  `rawDocuments`, `index`, `textIndex`) or a direct read by id; the few methods allowed to are named
  with a reason. Admission's lookups name a `Lookup` kind, not an index. The near-duplicate search no
  longer stops at 5,120 neighbours: it widens to the whole segment if it must, counted and logged.
  Existence oracles closed: a stale If-Match update or retraction follows the superseded-by chain only through
  versions the writer may see, so a chain ending in another agent's private record names neither its
  id nor its hash; an update or retraction (REST PUT, DELETE, `SecuredMemoryStore.supersede`) of a
  memory the caller may not read answers as for a missing id (404), the refusal journalled without
  the id; a decision log's sources count only if the writer may see them. A GET by id of another
  agent's private memory answers 404 too, the same answer as a missing id: an owner decision that
  **supersedes #83's 403** (and `SecuredMemoryStore.get`, `Memory.get`, `verifications` and
  `journalHistory` answer such a memory as absent instead of throwing; `SecuredMemoryStore.verify`,
  both `invalidate`s and `retireInFavourOf` return empty or `false` for it, so the MCP
  `memory_get` and `memory_delete` tools and the CLI answer it as a missing id). A consolidation
  tier now rebuilds its pending sources from what the principal may read, not the whole segment. The refusal is still an
  `ACCESS_DENIED` journal line for operators, but **no agent reads `ACCESS_DENIED` lines** any more,
  its own included, since a refusal names what was refused. **A caller's derived write** citing an id
  that exists in another segment is now answered exactly as one citing an id that exists nowhere
  (allowed, unless it is a decision whose every source is absent); the cross-segment refusal stays
  for the system's own writes (`CandidateAccess.system`), whose derivations read only their segment.
  The #467 engine paths `SecuredMemoryStore.admitDerived` and `supersedeDerived` admit under the
  principal's view; `admissibleDerived` compares with nothing.

- Dreaming stages, review of #452. Each problem was reproduced by a failing test first.
  - A pattern note no longer closes its source. It used to copy the source's metadata, including
    `subject`/`predicate`, so admitting it was read as a contradiction. It now carries only
    `derivedFrom` and `patternOf` and takes the source's access policy.
  - A job of stages composes its stages' changes into a proposal acceptance takes whole. An
    INVALIDATE wins on its target, no record is closed twice, no survivor is closed, and a VERIFY
    or ADD about a record another stage closes is dropped (precedence in `StagedDream` and
    docs/dreaming.md). Before, two retractions of one fact, or a merge plus a retraction of one
    duplicate pair, made a proposal that preflight refused, and every later run proposed it again.
  - stale-invalidation reaches only records recorded before the retracting turn, so a fact
    re-asserted after a retraction stays.
  - duplicate-merge compares only records in one scope (tenant, user, agent, session) and under
    one access policy.
  - Pattern-note ids are a SHA-256 of the source id and the sorted session ids, where they were a
    `List.hashCode`. When the sessions a memory recurs in grow, its note is superseded instead of
    joined by another.
  - pattern-notes no longer counts a turn that retracts the text (`No, X`, read by the same parser
    stale-invalidation uses) as a recurrence, so a fact retracted in two sessions is not noted as
    recurring.
- Dreaming stages, review of #467. Each item was reproduced by a failing test first, and
  `DreamInvariantTest` is the acceptance test: multi-round, multi-owner, all 15 stage combinations,
  fixed seeds.
  - A session's turns act only on records its owner owns. The owner is the session's agent, or the
    user, and the owner must match any private owner (`Transcript` now carries the session's agent).
    One agent's turn never retracts, confirms or notes another agent's memory.
  - A pattern note is recognised only by provenance: `dreaming.patternOf` under authority
    CONSOLIDATION. The key moves from `patternOf` into the reserved `dreaming.` namespace, and
    `SecuredMemoryStore` refuses any other write that sets a key there.
  - When a merge's survivor is retracted, the group is merged into the next-earliest open member
    in the same proposal. A note's text names its source, so two notes are never duplicates.
  - A SUPERSEDE writing a replacement is dropped when it cites a record another stage closes.
  - Markers match whole words: "In Reno, X" does not retract X, and "Incorrect, X" does not confirm
    it.
  - verification-backfill reaches only records stated before the turn. A fact extracted from a
    session is dated at its source turn (`derivedFrom` turn ids), so a retraction later in that
    session reaches it.
  - Acceptance preflight checks write permission on every record a proposal writes or closes
    (`SecuredMemoryStore.permits`), so a note the reviewer may not write refuses the proposal before
    anything is written.
- Engine provenance can no longer be stated by a caller (review of #467, third pass). This is a
  breaking change for callers that stated CONSOLIDATION themselves.
  - `EngineProvenance` (memory-api) names the system authority, CONSOLIDATION, and the keys only
    the engine writes: `supersededBy`, `supersedes`, `proposal`, `wm.sourceTurns` and `dreaming.*`.
    PIPELINE and IMPORT stay caller authorities. `derivedFrom` stays a caller's key, because a
    decision cites its evidence with it.
  - `SecuredMemoryStore`'s caller paths refuse both with `IllegalArgumentException`; over REST that
    is a 400. Those paths are `admit`, `admissible` and `supersede`, which `Memory.remember`,
    `Memory.supersede` and every surface use.
  - The engine's own writes move to new `admitDerived` and `supersedeDerived`: dreaming
    acceptance, consolidation's summaries and derived trunks.
  - REST and CLI updates, and projection write-back, no longer carry reserved keys from the old
    version into the new one.
  - Promotion stamps `wm.sourceTurns` (the session's turn ids). Dreaming dates an extracted fact
    only by it, never by `derivedFrom`.
  - A pattern note is recognised by `dreaming.patternOf`, the `proposal` stamp
    (`ProposedGeneration.PROPOSAL_KEY`) and CONSOLIDATION.
  - Client derivations are held to the erasure rule on every surface (#340), which removes the
    read-epoch overloads' last two reachability-allowlist entries.
    - REST reads (record GET, search, session GET) carry `Memory-Erasure-Epoch`.
    - `POST`/`PUT /api/v1/memories` accept `If-Erasure-Epoch`; MCP `memory_store` accepts
      `readEpoch`; the Java API is `Memory.remember(principal, record, readEpoch)`.
    - A write whose epoch is older than the segment's current one gets 409, and nothing is written.
      The epoch is checked again under the store's lock when each record is written: a
      single-record POST, a PUT (new `Memory.supersede(..., readEpoch)`), every fact of a split POST
      and its source (new `Memory.remember(principal, record, settings, readEpoch)`), and MCP
      `memory_store`. An erasure that races the write is caught.
    - The epoch protection is cooperative: it holds clients that send the header, and a write
      without it is not checked. It is also conservative: an erasure of an empty segment advances
      the epoch too, so a write from before it is refused. docs/rest-api.md says both.
  - Staged records are caller writes (review of #467, fourth pass).
    `WorkingMemorySessions.stage` (and so `TaskScope.note`) refuses engine provenance, and
    promotion refuses any staged record that carries it.
  - The engine paths `admitDerived`, `supersedeDerived` and `admissibleDerived` take
    `SecuredMemoryStore.EngineToken`. `Memory` claims the token once when it builds the store
    (`claimEngineToken`), so `memory.secured()` cannot reach them. `ProposalReview`'s constructor
    takes the token.
  - The threat model is documented (`EngineToken` javadoc, docs/dreaming.md) and asserted
    (`EngineTokenTest.inProcessCodeIsTrustedByDesign`). Engine provenance is enforced against
    every surface and caller path. Code in the embedding JVM is trusted and can bypass it by
    design.
    - e2e scenario numbers are unique: the loader refuses two files sharing a numeric prefix.
      `12-token-required` and `13-loopback-only` become `54-token-required` and
      `55-loopback-only`.
- Admission switches the server could not reach are properties now (#448 WP2), every one off or
  at the library default, reported on `/api/v1/config`, and documented in `application.yml`:
  - The typed decision gate (#69): `memory.server.admission.decision-gate.enabled` (off) asks, for
    each claim on an incumbent's (subject, predicate), whether it duplicates, contradicts or adds
    to it. DUPLICATE and NEW act at or above `duplicate-threshold` (0.7), CONTRADICTS at or above
    `contradiction-threshold` (0.8) decides a correction in place of the relation's cardinality
    (trust and valid-time rules still apply), and anything below falls back to the (subject,
    predicate) rule. `MemoryStore.typedDecisionGate(gate, duplicateAt, contradictsAt)` replaces the
    hard-coded 0.7. The model (`decision-gate.model`, a new `StageModels` entry, Qwen3.5 4B by
    default) runs locally as `LocalDecisionGate` through ModelJars' decision runtime; an
    application's own `@Primary` `TypedDecisionGate` bean replaces it. `/config` adds `supersedePath`,
    `decisionGate`, `decisionGateModel`, `decisionGateRoute`, `decisionGateEvidence` (unmeasured)
    and `decisionGateCalls`; `supersede` stays a bare boolean. The gate is asked outside the
    store's write lock, so a pending classification blocks neither other writes nor reads; its
    answer is applied only if the incumbent it was asked about (the current claim on the key) is
    unchanged under the lock, else it is asked again, at most `MemoryStore.MAX_GATE_ATTEMPTS` (3)
    times, after which the (subject, predicate) rule decides (`decisionGateReRuns`,
    `decisionGateFallbacks` on `/config`). Unmeasured, and the confidence is
    uncalibrated (#33).
  - The per-writer admission quota (#56): `memory.server.admission.quota.max-per-writer` bounds
    the records one write authority admits into one segment (in memory, reset on restart). The
    write past it is a 429 (a write-policy refusal stays 403) and a REFUSED journal line;
    `/config` reports `admissionQuota`. `AdmissionQuota.describe()` and `REFUSAL_PREFIX` are new.
  - `memory.server.admission.near-duplicate-similarity` (0.90), `reject-near-duplicates` (#389,
    0 = off), `update-gate` (#70, 0 = off), `memory.server.facts.salience` (#269, `all`) and
    `memory.server.facts.attribution` (#269, `off`), all in `/config`'s `admission` line. Salience
    reaches both extractors; `HostedModels.factExtractor(model, resolver, salience)` is new.
- Removed, as unreachable and unsafe to reach (#448 WP2): `MemoryStore#batchAdmit` and
  `BatchAdmissionDecision` (its in-store duplicate check never matched, a MERGE never wrote the
  merged record, which carried no `derivedFrom`, and results lost candidate order),
  `AdmissionSettings.groupedPerSessionExtraction` (read by nothing) with its `with...` method and
  canonical-constructor component, `FactExtractor#extractBatch` (`LocalFactExtractor` keeps its
  batch method for memory-bench's probe), and the claim index: `ClaimIndex`,
  `InMemoryClaimIndex`, `MemoryStore#claimIndex` and its constructor parameter, and the seeded
  `ClaimGraph.assemble(ClaimIndex, ...)`, which was written, never read, and took no access
  predicate.
- `GET /api/v1/memories/predicates/consolidation` (#54) answers the predicate consolidation dry run
  for a segment under the declared vocabulary: merges, key moves, supersessions that would start or
  stop firing, totals and the rendered plan. Read-only; refused to an isolated agent. Applying a
  plan is not exposed.

- The four dreaming stages (#28) are reachable. Before this, `DreamStages` had no surface: a server
  run, manual or triggered, was the identity stage alone and proposed nothing. Each stage is now a
  server property, `memory.server.dreaming.stages.{duplicate-merge,stale-invalidation,verification-backfill,pattern-notes}`,
  and a facade builder option, `Memory.Builder.dreamStages(names)`; all off by default (unmeasured).
  `/api/v1/config` reports `dreaming.stages`, `dreaming.stage.<name>` and `dreaming.stagesEvidence`.
  A stage switched on beside an application's `Dream` bean stops the server; `dreamStages` beside
  `dream` fails `build()`. `Dream.stageNames()` and `DreamCadence.dreamStages()` report a job's
  stages; `DreamStages.NAMES`, `stage(name)` and `dream(names)` build one by name. No stage needs a
  model.
- Duplicate merge (#28) no longer perpetuates itself. It superseded each later duplicate with a new
  copy of the survivor, so an accepted merge left two current records with the same text (the
  survivor and the copy) and every later run proposed another merge. It now follows
  `Compaction.deduplicate`: only records of one type are compared, and each later one is closed in
  favour of the earliest. A SUPERSEDE change can name a `survivor` (`Change.supersedeBy`), an
  existing record, instead of a replacement. Acceptance closes the target through
  `SecuredMemoryStore.retireInFavourOf` / `MemoryStore.retireInFavourOf`: a `SUPERSEDED` claim
  caused by the survivor's content hash, `supersededBy=<survivor>`, and a RETIRED journal line.
  Preflight refuses a survivor that is missing, closed, or closed by another change of the same
  proposal. Proposal format v1 gains an optional `survivor` member that is omitted when absent, so
  existing v1 lines and their ids are unchanged. A new fixture, `proposal-v1-survivor.ndjson`, pins
  the new member.
- Every dreaming stage now settles (#28). After a proposal is accepted, a run over the same inputs
  proposes no changes and succeeds; this is tested for each stage alone and for all four together.
  Before this:
  - stale-invalidation re-proposed invalidating the record it had closed, and acceptance refused
    the whole proposal for it
  - verification-backfill re-verified from the same turn on every run
  - pattern-notes re-proposed the id it had minted, which `StagedDream` refuses, so every later run
    failed (a 500 on `POST /api/v1/dreaming/run`)

  Now every stage acts only on open, current records:
  - verification-backfill skips a record already verified from the same turn; its rationale names
    the session and turn
  - pattern-notes skips a note whose id the generation holds, and never notes a pattern note (new
    `DreamStages.PATTERN_OF_KEY`)
  - a pattern note reads `Recurs across N sessions (ids): <text>` instead of repeating its source
    verbatim, which would make it a duplicate for duplicate merge
- OKF interchange (#19, #20) and the CLI's removal verbs are reachable from every surface; until
  now the import and export were a memory-core API only and the CLI had no forget or erase. The
  facade gains `Memory.exportOkf(who, scope)` (the scope as the caller may read it) and
  `Memory.importOkf(who, scope, bundle)`, which refuses the whole import with nothing read when the
  scope's write policy does not admit `IMPORT`, and passes each concept's record through the new
  `SecuredMemoryStore.admissible` (the checks `admit` runs: attachments, access policy, agent
  ownership, the PII policy) via a new `OkfImport.importBundle` overload; a PII policy that would
  rewrite a concept (`REDACT`) refuses that concept rather than store it rewritten, so a re-import
  stays a no-op. memory-server serves `GET /api/v1/okf/export` and `POST /api/v1/okf/import` (a
  bundle travels as a `files` object, relative `.md` path to text; an import's paths are checked to
  stay inside a temporary directory) and reports `okf` in `/api/v1/config`. The CLI gains `memory
  export --okf DIR`, `memory import --okf DIR`, `memory forget` (a dry run; `--apply
  --expect-state STATE` applies only against the state that dry run showed) and `memory erase`, in
  both modes. Erasure keeps its gates and its deny-by-default authority: remote it calls
  `/api/v1/admin/erasure`, which stays 404 unless `memory.server.erasure.enabled`; embedded it is
  off unless `MEMORY_ERASURE_ENABLED=true` and authorised only by an `ErasureAuthority` on the
  classpath or `MEMORY_ERASURE_SHARED_SECRET`, with the credential in `MEMORY_ERASURE_CREDENTIAL`,
  and runs the purge pass before it returns. An import is validated first: a bundle `OkfValidator`
  finds errors in is refused whole with its findings (REST 422, CLI exit 1). `memory erase --status`
  reads an erasure's purge state in both modes, and `/api/v1/config` (and the embedded `config`)
  report `erasure.pending`, `erasure.oldestPurgeDeadline`, `erasure.ledgerEntries` and
  `erasure.purgePasses`. With erasure disabled, every request to `/api/v1/admin/erasure` now
  answers a bare 404 before its body is bound (`ErasureRouteGate`); a body missing `dryRun` used
  to get a 400 that revealed the route. The unused 4-argument `MemoryStore.erase` and
  `SecuredMemoryStore.erase` overloads are removed (pass `complete = true`), and
  `OkfExport.exportScope`, the 6-argument `OkfImport.importBundle` and the `validate(Path)` and
  `validate(Path, LocalDate)` conveniences are package-private. No MCP resource was added: the projection the MCP
  resources already serve is an OKF v0.2-conformant bundle, and a second, export-shaped tree under
  the same `memory://tenant/user/` uris would collide on `MEMORY.md` and `index.md`.

- **Object-store durable floor (#61), off by default.** `memory.server.storage.backend=s3|local-file`
  (with `bucket`, `prefix`, `endpoint` for MinIO/R2, `region`, `path`, `commit-interval`,
  `retain-generations`) ships the records, sessions, attachments and erasure ledger (local
  append-only logs, still the working copy in `memory.server.data-dir`) to the bucket as immutable
  segments grouped into generations, each published by a conditional put of vectors'
  `StorageManifest` (the commit point; a second writer loses it and stops). With
  `memory.server.index=vectors` the collection ships to `<prefix>vectors/` through vectors' own
  `GenerationShippingSubscriber`, its `recipe.json` first. A server started on an empty data
  directory restores the scope from the bucket alone, byte for byte (`ObjectStorageRestoreHttpTest`,
  MinIO in `S3FloorRestoreTest`). Group commit every second; every erasure-ledger write commits
  before it returns. An erasure purge pass now also deletes every older generation, unreferenced
  segment and older vectors generation from the bucket and lists the prefix to prove it before
  certifying `PURGED`; bucket-side object versioning is not reached (#328). `azure` is refused:
  vectors 0.1.36, which this build resolves, has no Azure backend. Credentials come only from the
  AWS SDK's default chain. `/api/v1/config` reports `storage.*` (`storage.backend=none` when off).
  Library: `Memory.Builder.persistentIn(DurableStorage)` (new SPI in memory-api),
  `ObjectStoreFloor` in memory-store-vectors (`open`, `commit`, `generations`, `restoreAt` for a
  point-in-time copy with the newest ledger), `FileDocumentStore.readCommitted`. The object-store
  `VectorCollectionIndex.persistentIn` openers now hydrate an empty cache from the bucket and apply
  the same recipe checks as the file-backed ones. No timing is claimed; restore times are printed by
  the tests only. After an adversarial review: every object written before the conditional put
  (descriptor, segments) is keyed by its commit attempt and never overwritten; a put whose response
  was lost, or that a retry answered 412, is resolved by reading the manifest back (adopted when it
  names the attempt, fenced when it names another writer); a local log that is a strict prefix of the
  committed one gets its tail back from the bucket and a divergent one is accepted only when this
  directory recorded the compaction that produced it; a restore hydrates the vectors generation the
  descriptor records; erasure-ledger writes wait at most `ledgerCommitWait` for their commit and
  never fail because the bucket is down (the erasure response says `durableFloor: pending`); the lag
  is reported (`storage.lagMillis`, `storage.lagBytes`), logged at WARN on every failing commit, and
  readiness goes DOWN past `memory.server.storage.max-lag` (default five commit intervals); an
  endpoint's user information is redacted from `/api/v1/config`. After a second review: every
  compaction writes the log's next incarnation as its first record, so a compacted log is never a
  prefix of the log it replaced and opening compares incarnations before bytes (no local
  compaction bookkeeping); the writer's id is kept in the floor's local marker and any attempt by it
  found on read-back is this writer's own (a late-applied put no longer fences the writer); objects
  of abandoned attempts are collected after every later successful commit; the lag is the age of
  the oldest unshipped write; with no commit interval a failed commit is retried with backoff; the
  vectors generation is read before the logs, so a restore never brings vectors back ahead of their
  records. `FloorFaultSimulationTest` checks the floor's invariants under randomized faults.
  After a third review, the floor fences on any doubt: an attempt is this process's own only if it
  carries this process's session (a fresh token per open, in every attempt key) or is an attempt a
  previous process of this directory had in flight (kept in the marker); a manifest naming this
  directory's writer id with another session (a copied directory, a restored marker) fences. A local
  log holding writes or a compaction the bucket lacks is shipped only when the bucket still names
  the generation this directory last saw; otherwise opening refuses, naming both generations and
  the other writer. `tools/floor-mutations/mutate.sh` reintroduces each defect the reviews found and
  checks that the simulation catches it.
- `SummarySurvivalSweep` (#265) selects its cases: `-Psurvival.caseIds=<id,..>` runs exactly those
  cases in that order (an unknown id is an error), `-Psurvival.sample=<n>:<seed>` draws a
  deterministic sample stratified by question type (proportional by largest remainder, at least
  one per type when `n` allows, a seeded shuffle within each type); the chosen ids are written to
  the result as `caseIds`. The C6 record gains Amendment 1 (the sampled run: 20 cases, arms
  `extractive`, `fanin:8` and the budgeted `fanin:32`, one JVM per case per arm) and
  `run-sample.sh`, the box script that runs it. No result is claimed.
- Dependencies: ModelJars 0.1.81, which pins Models 0.5.23 and Vectors 0.1.45 (from 0.1.80 /
  0.5.22 / 0.1.36). Models 0.5.23 brings the opt-in prompt-prefix cache and the performance-core
  thread default to the local models this server opens through ModelJars; nothing in this
  repository changes behaviour by itself.
- The source layer (#266) gains its two remaining halves, both switches off by default. The
  **source channel**, `memory.server.retrieval.source-channel=true`
  (`RetrievalSettings.withSourceChannel`), makes text recall search `source` records as a third
  retriever, fused with the semantic and lexical channels and appended after them, so the
  difficulty gate still reads the semantic ranking first; it applies only when the caller named no
  types, and `describe()` ends in ` source` when on. The **span validator**,
  `memory.server.validation.validator=source-span`, re-reads a fact's citation on read: confirmed
  while the span still holds the fact's text, refuted when it no longer does (sources are immutable,
  so that means the fact was rewritten under its citation), unresolvable without a citation, when
  the source is gone, or when the extractor rewrote the claim and left no span. No arm has run; the
  decision rule in `experiments/keep-the-source/README.md` is unchanged.
- `Compaction.consolidateOlderThan` gains a bounded fan-in (#265): an overload with `maxFanIn`
  writes `ceil(n / maxFanIn)` summaries in recorded order, each deriving from and retiring only its
  own sources, a chunk whose summariser fails keeping its sources current; `0`, the existing
  signature's behaviour, is unbounded. A switch, not a default. `SummarySurvivalSweep` in
  memory-bench measures gold-answer survival through each summarising pass (consolidate, bounded
  fan-in, the extractive control, recursive working-memory compaction) on LongMemEval-S and
  LoCoMo-10 with the local summariser; protocol frozen in
  `benchmark-results/2026-11-25-c6-summary-survival/README.md` before any run, no result yet.
- The source layer (#266) is real: with `memory.server.admission.source-layer=true` (default
  false) the server stores the text facts were extracted from as an immutable `source` record and
  each fact cites it (`sourceId`, plus `sourceSpan` as `from:to` when the fact's text occurs in the
  source verbatim; extractors rewrite claims, so a span is recorded only when found, never guessed).
  Recall hides the `source` type unless a query names it (`memoryType=source` on REST, the new
  read-only `memory_source_search` MCP tool); `MemoryFilter.withoutTypeIds` carries the exclusion
  and the vectors store pushes it down as a negated membership clause, so it costs no hit budget. A
  `PUT` on a source answers 409; the same text sent again is one source. A source leaves with its
  segment. Before this the switch existed and did nothing (PR #426). The source *channel* and the
  span validator remain open on #266; `/config` reports the switch in `admission`.
- Session attachments now carry erasure epochs: the write-ahead step hides old attachments,
  and restore/purge removes them even when their session is missing. Fresh uploads survive,
  including an explicit re-upload of identical bytes. Erasure also releases adapter views through
  the session-gone hook (#365, #364). Stamped attachments use a separate key namespace;
  legacy raw text is always epoch zero, even when it looks like an internal epoch header.

- **OKF imports honor erasure epochs (#365, #369).** Mapping and embedding capture a read epoch;
  admitting, adding verification events, superseding and settling repair intents require that
  epoch under the write lock. An erasure during a concept's import produces a `FAILED` outcome
  without restoring its records. A fresh import after erasure remains allowed.

- Persistent facade instances now acquire the same `writer.lock` as the CLI before opening logs
  or running restart maintenance (#249). A second writer, including one using a directory alias,
  is refused. Closing or a failed open releases the lock; abandoned builders create no files.
  **CLI behavior change:** log-only commands also take the lock, because opening their facade can
  dismiss orphaned proposals or repair logs. Use `--server` to read a running server's store.

- LongMemEval resume retains model-drift and retry counters from every checkpointed process,
  including the sufficiency judge, and reports the combined drift. Hypothesis and verdict JSONL
  files are rebuilt from checkpointed rows so interrupted appends cannot duplicate questions (#248).

- Pending invocation outcomes retain their invocation ids, so two turns with equal message
  values but distinct identities cannot release each other's extraction hold (#349).
- **OKF supersession repair uses a reserved store marker (#367).** Ordinary admissions and direct
  writes refuse `supersessionPending` metadata. `MemoryStore.admitForSupersession` creates the
  marker for a deliberate two-step supersession; the import uses that path and still applies the
  trust and write-policy gates when settling it. Single-line unknown values retain trailing
  whitespace through export and re-import.

Nothing has been released: there is no published artifact, no GitHub release and no version claim.
The build's version (`gradle.properties`) is a development snapshot; artifacts publish to Maven
Central with the first release (#49). Production readiness, API stability and completeness are not
claimed. `PORTING.md` records what has been ported from the reference system and what has not.

### Behaviour change
- **LangChain4j invocation outcomes remain held through persistence (#349).** Failure marks and
  deferred clears are saved under the session lock before turns become extractable. Failed outcome
  writes are retried by sweeps while the turns remain held. An append whose write acknowledgement
  fails retains turn ownership, since the store may already have committed it. A question added
  after its invocation becomes stale is still claimed and indexed.
- **LangChain4j: `ChatMemory.clear()` no longer erases the conversation (#349).** With
  `MemoryChatMemoryProvider`, `clear()` removes nothing from working memory. Called by an
  application (no AI Service invocation on the thread), it hides every turn of the conversation but
  its system message: the turns stay in working memory for erasure and audit, are left out of
  later views and of extraction (owner decision 2026-11-10), and adding one of their message
  objects back shows it again. Called inside an
  invocation (LangChain4j's output guardrail clearing and adding back what it keeps), it hides the
  turns that invocation did not add back, at the invocation's outcome. To erase a conversation,
  staged memories included, call `MemoryChatMemory.forget()`, which deletes the session through the
  discard path. An application that called `clear()` to start over and expects the turns gone
  must call `forget()` instead. `docs/framework-compatibility.md` opens its migration guide with
  this.
- **LangChain4j: extraction lags one exchange (#349).** With the capture listener built on
  `MemoryChatMemoryProvider`, the turns an AI Service invocation adds (its question, answers and
  tool rounds) are not offered to extraction until the invocation's outcome, or, for an answer,
  until its output guardrails accept it: LangChain4j stores an answer before its guardrails judge
  it, and a rejected answer must never become memory. Turns added with no invocation to own them
  (an asynchronous service's, an application's own) are offered as before.

### Upgrade note: rollback
- Working-memory sessions written by this version may use codec format `v3` (#349: a turn id
  that cannot be derived from its time, as after compaction or a saved window retired a turn).
  A build before this one cannot read them and fails with "unknown working-memory format
  version: v3", as builds before #296 could not read `v2`. Roll back only with an empty working
  memory, or not at all.

### Documentation
- The README is the product's front page (#185): what the library does, quick starts for the
  library, Spring AI, LangChain4j, the server and the command line, features, a generated benchmark
  table, architecture, compatibility, profiles and a documentation index. Its internal status notes
  moved here, to `PORTING.md` and to `AGENTS.md`. The module table no longer lists
  `memory-store-graph`, which was removed from the build on 2026-09-07, and describes each module
  as it is.
  - `ReadmeSnippetsTest` (memory-facade) compiles every Java block in the README against the
    current modules, through a `readmeSnippets` configuration holding memory-inference, both
    adapters at the `gradle.properties` baselines and the embedder marker, and runs the library
    quick start (skipped, like `RealEmbeddingRecallTest`, when the model cannot be loaded). A Java
    block without a `<!-- readme-snippet ... -->` marker fails the test, and so does a
    `com.integrallis:memory-*` coordinate or jar name at another version than the build's.
  - `regenerate_table.py --readme` writes the README's benchmark block from the same manifests
    `docs/evidence.md` reads, with each row's standing under E120 (the #209 index fix) derived from
    `benchmark-results/2026-11-04-index-scale-impact/summary.json`. `--check` fails on a stale block,
    and the hand-typed-measurement scan now covers `README.md` outside that block.
  - `docs/rest-api.md` maps memory-server's routes to what they do and to their docs.
  - `AGENTS.md`'s quality gates now say what the build enforces: the JaCoCo floor is declared and
    not attached to `check`, and the MFCQI gate is advisory (`failOnGate` false).

### Security
- memory-server is secure by default (#187). Before this it listened on every interface and
  served every endpoint without authentication, so anyone who could reach the port could read,
  write, retire and erase memory.
  - **Bind:** `127.0.0.1` unless `memory.server.bind` (`MEMORY_BIND`) names another address. The
    container image sets `MEMORY_BIND=0.0.0.0`, because a loopback bind inside a container cannot
    be published; `docs/container-image.md` says why and how to read the token there.
  - **Token:** every request except `/actuator/health` and its `readiness` and `liveness` groups
    needs `Authorization: Bearer <token>`. A missing or wrong token gets 401 with an empty body and
    `WWW-Authenticate: Bearer`, from a servlet filter, before any controller, body parser or
    validator runs. The token is compared by SHA-256 digest with `MessageDigest.isEqual`. On the
    first start the server generates 256 bits from `SecureRandom` and writes them, mode `0600`, to
    `<data-dir>/token`, or `~/.memory/token` without a data directory; later starts reuse the file.
    A token file that group or others can read stops the server. `memory.server.token`
    (`MEMORY_TOKEN`, at least 32 characters) supplies the token instead. The token is never logged
    or reported.
  - **Delegated routes:** the opt-in structured, guarded and CANTOR routes already authenticate
    with their own deployment credentials in the same header. While switched on, the filter checks
    those credentials for those prefixes instead of the server's token. Switched off, their
    prefixes need the server's token like any other path.
  - **Opt-out:** `memory.server.auth=none` (`MEMORY_AUTH`) serves without a token and logs a
    warning at every start. Setting it together with a token stops the server.
  - **Reporting:** `/api/v1/config` reports `bind`, `auth` (`token` or `none`), `authTokenSource`
    (the file or the property, never the token) and `authDelegated`.
  - **Readiness:** readiness is `/actuator/health/readiness`, from Spring Boot Actuator. Only the
    health endpoint is exposed, without details or components. `/api/v1/config` now needs the
    token, so it no longer serves as a readiness probe.
  - **Callers updated:**
    - the CLI's remote backend looks the token up in one place, `ServerToken`: `MEMORY_TOKEN`,
      then `MEMORY_TOKEN_FILE`, then `$MEMORY_HOME/token`, then `~/.memory/token`. A token file
      that exists but is empty is an error. A 401 is exit 1, and the message says where the CLI
      looked;
    - the e2e suite waits on readiness and reads the token from the server's data directory;
    - the container smoke test checks the 401s and uses the generated token;
    - every memory-bench harness script that calls the server sends the token through
      `server_auth.py`, which reads `MEMORY_AUTH=none`, `MEMORY_TOKEN`, `MEMORY_TOKEN_FILE`,
      `MEMORY_DATA_DIR` or `~/.memory/token`, and stops with that list when it finds none;
    - `replicates.sh`, `bench-box.sh` and the W0 `run-arm.sh` read the token file.
  - **Tests:** a route-coverage test calls every handler mapped in the default, structured and
    guarded-plus-CANTOR deployments without a credential and with a wrong one, so a new controller
    cannot ship unauthenticated.
- The CLI no longer sends a local server's token to another server (#253). Before this, the token
  found in `$MEMORY_HOME/token` or `~/.memory/token` went as `Authorization: Bearer` to whatever
  `--server`, `MEMORY_SERVER` or a profile named, including plain `http://` to another host.
  - One method, `ServerToken.authorizationFor`, decides the header for every remote request from
    that request's URI.
  - **Found token files** (`$MEMORY_HOME/token`, `~/.memory/token`) go only to a loopback server:
    `localhost`, `127.0.0.0/8` or `[::1]`, judged from the URL without a DNS lookup. To any other
    server the request goes without the header; a 401 from it now says the file was not sent and
    why.
  - **Named tokens** (`MEMORY_TOKEN`, `MEMORY_TOKEN_FILE`) go to the server named, as before.
  - **Plain http:** a token that would go over `http://` to a non-loopback host is refused before
    anything is sent, with the new exit code 8 (`INSECURE_TRANSPORT`). The new root flag
    `--insecure-token` sends it anyway. It is a flag only: neither a profile nor an environment
    variable can set it.
  - **Redirects:** the client is set to follow none, which is also the JDK client's default, so a
    server cannot forward the request and its header to another origin. A 3xx answer is now an
    error naming the `Location` it pointed to, instead of "a body that is not a memory-server
    response".
  - **Behaviour change:** a remote server's token kept in `~/.memory/token` or
    `$MEMORY_HOME/token` is no longer sent to that server. Name it with `MEMORY_TOKEN_FILE`.
  - **Tests:** `RemoteTokenScopeTest`, previously `@Disabled`, checks the `Authorization` header
    stand-in servers actually received: the found file sent to a loopback server, and withheld from
    one of the machine's non-loopback addresses over http and over https (a keytool-generated
    certificate); a named token sent over https, refused over http (no request arrives) and sent
    with `--insecure-token`; and a 307 to another origin, which that origin never receives.

### Fixed
- OKF import and validation follow the normative OKF v0.2 text (#367):
  `GoogleCloudPlatform/knowledge-catalog` `okf/SPEC.md` as last changed by `62432a0`, read at
  repository commit `0aa870cd`. They followed okf-agent-memory's reading at `d0139dc`, which froze
  before `62432a0` made every timestamp an ISO 8601 datetime with an explicit offset. That dialect
  is still read. The spec owner's four published bundles (53 concepts) are now test fixtures,
  copied unmodified with their Apache-2.0 license, a provenance notice and SHA-256 sums.
  - **Timestamps.** `StaleAfter` reads an ISO 8601 datetime with an offset as its instant, and a
    `YYYY-MM-DD` date as the start of that date, UTC, as before. A datetime without an offset is
    not read. The author's text is stored and exported as written, so `+00:00` is not rewritten to
    `Z`. `OkfValidator` accepts both forms for `stale_after` and `sources[].last_modified` and
    judges staleness as `now >= stale_after`; `validate(Path, Instant)` is new. The REST
    `staleAfter` field takes both forms. On the spec owner's `acme_retail` bundle, 7 of 7
    `stale_after` values are now carried as lifecycle (0 before), and the validator's 16 timestamp
    warnings are gone.
  - **Verifications older than `generated.at`, rule (c).** The spec says `verified` "is
    independent of `generated.at`" (SPEC.md:392-393), and its own example verifies before it
    regenerates. The import dropped such an entry as "OKF's superseded verification" and the
    validator gated it; the validator no longer does. The import now follows the owner's rule (c):
    - such an entry is carried on a first import and on an unchanged re-import, a re-confirmation
      included;
    - it is not carried onto a re-import that supersedes the concept with changed content.
    A carried verification also notes the fingerprint of the content it vouched for. The import
    reads that note back from every reading of the concept, closed ones included, and carries an
    entry again only onto the content it vouched for. So a changed reading is never `VALIDATED` by
    a check of earlier content, and a check dropped once does not return one import later.
    `MemoryStore.verify`'s rule (a live check may not predate `recordedAt`) is unchanged; its
    documentation no longer calls it OKF's.
  - **Re-import.** A re-imported concept is compared with every stored reading of it by a
    normalised fingerprint: type, content, the keys the import writes, with `stale_after` as its
    instant. `validFrom` and `okf.generated.*` are left out, because `validFrom` defaults to the
    import's instant when a concept has no `generated`.
    - Equal (including a respelled timestamp or a moved `generated.at`): `DUPLICATE`, nothing
      written.
    - Equal with a new `verified` entry: the entry is added to the stored reading, and the outcome
      is the new `REVERIFIED`. This is a re-confirmation without regeneration, which the spec
      allows.
    - A front-matter-only change, which admission does not compare because the text is equal,
      used to leave both readings current. The import now has the store supersede the old reading.
    - Each concept is read, compared, admitted and superseded as one step under the store's write
      lock, so concurrent imports of one concept leave one current reading.
    - An earlier reading that arrives late is reported as `admitted as history, bounded by <id>`.
    - New `MemoryStore` methods: `atomically(Supplier)` (a read-decide-write sequence under the write
      lock); `supersedeReading(...)`, which settles two readings of one claim as admission's
      `decide` does, in its order: an earlier reading arriving late is history with no gate, then
      trust (`ContradictsUntrusted`), then the write policy (`SupersessionDenied`), then the
      incumbent is closed with both supersession pointers; `addVerifications(...)` (carried-in
      verification events, journalled, conferring no trust). The bodies of the last two run in
      private `...Locked` methods, so a check that must come first under the same lock (an
      erasure-epoch check) can be added in front of them.
    - A reading admitted ahead of a supersession carries `MemoryStore.SUPERSESSION_PENDING_KEY`
      until `MemoryStore.settleSupersession` clears it. A later import first finishes, through the
      gated supersede, any supersession a failed write left marked. It touches no reading a gate
      decision left current.
  - **After admission, every other current reading is superseded through the gated
    `supersedeReading`.** Admission compares only one incumbent. So after an import, the only
    readings current beside the new one are those a gate kept, and the item names each one.
  - **A seeded property test** (`OkfImportPropertyTest`) runs 2,000 sequences of two to six imports
    of one concept in CI. It varies content, front matter, `generated.at`, verifications, odd
    unknown keys, CRLF, offset spellings, the write policy, trust, invalidations and injected write
    failures. After every step it checks the rule (c), current-reading, round-trip and
    no-escaping-exception invariants. A failure names its seed. It found the supersede gap above.
  - **Line endings.** CRLF and lone CR are read as LF, so a CRLF checkout of an unchanged bundle is
    the same content.
  - **Export and import of unknown keys are inverse.**
    - The import reads a one-line double-quoted value that is a valid JSON string as its text,
      and keeps an invalid one as written.
    - The export quotes any one-line value a reader would take for a quoted string, and any
      multi-line value whose later lines are not indented block lines. So a value can no longer
      inject front-matter keys, and it comes back unchanged.
    - A key name that is not plain (`$schema`, `owner team`, `a:b`) is written as a quoted YAML key,
      preserved as the spec asks.
    - Only a name with a line break, or one under `memory.`, is left out, and listed under
      `memory.unexportedKeys`.
  - **One malformed concept never aborts its bundle.** An invalid `\u` escape is not a JSON string
    and is kept as written; it no longer throws. A file that cannot be parsed is recorded in
    `OkfBundle.Bundle.unreadable` and reported by the validator. Any concept that fails, including
    on a failed write, is the new `FAILED` outcome with the reason, and the rest of the bundle
    imports.
  - **One timestamp rule, with reasons.** `Iso8601` (memory-api) reads a calendar date with a
    four-digit year and a time with an offset, in the extended format (`Z`, `+hh`, `+hh:mm`) or the
    basic format (`Z`, `+hh`, `+hhmm`), at minute or second precision, with up to nine fractional
    digits, and `24:00:00`. It reads the `YYYY-MM-DD` date only for `stale_after` and
    `last_modified`. It refuses, with the reason (`StaleAfter.problem`): an offset-less datetime, a
    leap second, one format's datetime with the other's offset, week and ordinal dates and expanded
    years. A refusal echoes at most 64 characters of the value. `generated.at` and `verified[].at`
    follow it too, so the port no longer reads an offset-less one, or a bare date, as UTC.
    `OkfImport.Report.timestampWarnings()` counts the timestamps not read.
  - **Lossless verbatim keys.** An unknown key keeps its inline part (a block-scalar indicator, an
    anchor) and the blank lines inside its block, and is exported as written. A known scalar key
    written as a block scalar (`description: |`) is read as its text, not as `|`.
  - **Attested Computation contract.** A `type: Attested Computation` concept's top-level `runtime`,
    `computation`, `parameters`, `executor {resource, receipt}` and `attester {resource}`
    (SPEC.md §10.2) are carried as a new `ComputationContract` (memory-api) under `contract.*`
    metadata, and exported in the spec's shape. In the spec, `executor` and `attester` are run
    instructions and checking code. In `Attestation` they are who ran a value and who attests it.
    So the contract is not mapped onto `Attestation`, and the memory stays `ASSERTED`. On
    `acme_retail`, 2 of 2 are carried (0 before).
  - **Export of one-line blocks.** A verbatim key whose value was a single indented line (for
    example `attester:\n  resource: x`) was written inline as `attester: resource: x`, which reads
    back as a different value. It is now written back as a block.
  - **API.** `StaleAfter.parse` and `staleAt` return an `Instant`. `StaleAfter.of(Map)`,
    `staleAt(LocalDate)` and `declared(LocalDate)` are replaced by `declared(String)` and
    `declared(Map)`, which return the stored text. `/api/v1/config`'s `authoredLifecycle` now says
    `at=instant-or-start-of-date-UTC`.
- Spring AI capture and recall advisors now default to `Ordered.HIGHEST_PRECEDENCE + 100`
  and `+ 150`, respectively, outside the framework's default session and tool advisors. A tool
  loop captures one question and its final answer, recalls once, and marks the question failed
  when a later round fails or is cancelled. Boot beans inherit the defaults; explicit builder
  orders remain supported. Recall extends the first system message's text, preserving its prefix
  and metadata, so Spring's session-backed tool loop carries the recalled context into later
  rounds even when an application supplies a system prompt. Session/tool composition tests run
  in the Spring AI 2.1 RC2 CI cell.
- The persistent vector collection no longer grows without bound (#339, #329, E129). On main every
  write and every recall that returned records committed a full new generation of the collection
  (vectors' default `FLAT` index rewrites everything on a commit), and no generation was ever
  deleted: after 200 operations, 202 or 203 generation directories, 0.58 to 0.79 GB at 10^3 records
  and 4.7 to 6.0 GB at about 10^4.
  - **Recall writes no generation.** `MemoryStore`'s access-time touch now updates the document
    store and the text index only. It used to call `VectorIndex.upsertRecord` with a record whose
    vector, text and filterable attributes were unchanged (a touch changes only `lastAccessedAt`
    and `accessCount`), which on the vectors route was staged work and so a new generation. The
    `VectorIndex.upsertRecord` contract now says access bookkeeping is not an indexed attribute,
    and `GenerationRetentionTest` fails if `MemoryFilters.metadataOf` ever starts writing it.
    Writes that change indexed attributes (invalidate, verify, supersede and the rest) still call
    it.
  - **Old generations are deleted.** `VectorCollectionIndex` opens persistent collections with
    vectors' background pruner (`backgroundCompaction`, every second), keeping the current
    generation and one predecessor, which is vectors' recovery walk-back window. A burst of commits
    between ticks can briefly hold more. An index that published a generation also prunes once
    when it closes, by the same rule, because the daemon's first tick is a second after open and
    `close()` cancels it: before this, 20 CLI commands that each opened, committed and closed left
    21 directories; now 2. Only after a write, never at open, so a read-only CLI recall still
    leaves every file byte-identical. That prune deletes generations itself and so assumes no
    other process has the collection open, which memory-server (sole process on its data
    directory) and the CLI (`StoreLock`) guarantee.
  - **Damaged collections: discarded only on proven corruption, otherwise refused with nothing
    deleted.** When no retained generation can be read, vectors 0.1.32 bootstraps an empty
    `gen-0`. Before the pruner that failed loudly because `gen-0` existed; with it pruned the
    collection opened silently empty and later commits collided with the damaged directories.
    Opening now judges each generation's content with vectors' own checks (manifest self-checksum
    and version, generation number, each payload's presence, length and CRC-32).
    - **Every generation fails content validation:** proven corruption, and the only automatic
      deletion. The collection is discarded with no record text kept (a JSON report of manifest
      numbers, sizes and checksums goes to `vectors-damage/` beside it; the directories are
      deleted, staged so a crash mid-delete is finished at the next open), a WARNING is logged, and
      the server's boot `reindexAll` and the CLI's segment reindex re-embed every record from the
      document store. `/config` shows `vectors.damageRecoveries`, `vectors.generationsDiscarded`
      and `vectors.damageReport`.
    - **A valid generation above `CURRENT`** (a crash between vectors' rename of `gen-N` and its
      `CURRENT` write) is adopted: `CURRENT` is pointed at it with vectors' atomic pointer write,
      deleting nothing (`vectors.unpublishedGenerationsAdopted`). If vectors cannot load it,
      `CURRENT` is put back and the open is refused.
    - **Everything else is refused and deletes nothing:** vectors failing to open the collection
      for any reason (a checksum-valid generation that will not load, an unreadable or missing
      `recipe.json`, a transient I/O or mapping error), a file that cannot be read or stat'ed
      (only a read failing with `NoSuchFileException` counts as missing; `Files.exists` is not
      used, since it answers false on a failed stat),
      generations that fail validation above an intact one, and a manifest with vectors' magic and
      another plausible format version, whatever its layout. The error names the cause and the
      explicit ways to discard and rebuild from the document store: memory-server's existing
      `memory.server.vectors.rebuild=true`, `VectorCollectionIndex.rebuildIn` in code, or, for the
      CLI, which has no such flag, moving the store's `vectors` directory aside. Nothing is
      deleted, though vectors' own recovery may already have pointed `CURRENT` back at an older
      valid generation; once the cause is fixed the next open adopts the newer one again.
  - **Measured** on LongMemEval-S and HotpotQA, write-heavy and recall-heavy: recalls create 0
    generations, 2 directories remain (99% fewer bytes), and all 816 recall rankings are
    byte-identical to main. Writes are unchanged: each still commits one whole generation before it
    returns, so nothing about write durability moved. That remaining cost is vectors' full rewrite
    for `FLAT`, filed as integrallis/vectors#120.
  - `VectorCommitCadence` (memory-bench, `:memory-bench:vectorCommitCadence`) measures generations,
    bytes and rankings per operation.
- Segment erasure removes the erased content from the disk, in two steps (#317; owner decision
  2026-11-09: asynchronous purge, window 24 hours). Before, with a data directory, an erasure
  appended deletion records to `memories.log` and `sessions.log` and tombstoned the vectors, the
  vector collection kept each record's text in every generation directory, nothing compacted any of
  it, and the certificate said `PHYSICAL_DELETE`. Shown by a raw-byte scan before the fix: the
  memory's text in `memories.log` and three `vectors/gen-*/metadata.bin`, the turn in
  `sessions.log`.
  - **Hidden at once.** `Memory.erase` and `POST /api/v1/admin/erasure` delete and hide the segment
    as before, then record a pending purge in a durable erasure ledger and answer with the
    certificate's new fields: `purgeStatus` `PENDING`, `purgeDeadline` (`erasedAt` + the window),
    `purgedAt` null.
  - **Purged in one background pass.** `ErasurePurge` (memory-facade) rewrites each file-backed
    store once, however many erasures are pending: `memories.log`, the vector collection,
    `sessions.log`, the audit journal, and `structured.log` (a step memory-server registers). It then
    records each erasure `PURGED` with `purgedAt`. It runs `purge-margin` before the oldest deadline
    (default 1 hour), or at once when `purge-batch` erasures are pending (default 100). 25 erasures
    cost one compaction of each log and one journal rewrite, counted by the test.
  - **Crash-safe and resumable.** Every rewrite is a forced temporary file, an atomic rename and a
    forced directory. The ledger forces every write, and an erasure is recorded purged only after
    every store was rewritten. On start, a purge past its deadline runs at once and is logged as
    late; the others keep their deadline and the journal hides their lines again.
  - **Erasure epoch.** Each segment has a durable, monotonic epoch that each erasure advances
    (`MemoryStore.erasureEpoch`); every record, review item and session the store writes is stamped
    with it. The epoch, never a timestamp, decides what predates an erasure, so a record replayed
    with a backdated `recordedAt` or written on a clock stepped back is not mistaken for a restored
    one. `MemoryStore.requireEpoch` is the check #340's derivations will make; no derived write calls
    it yet.
  - **Write-ahead.** `MemoryStore.beginErasure` opens the epoch and records the erasure pending in
    the ledger, durably, before anything is deleted; a crash before the deletions leaves the
    obligation, which the restore guard completes on start.
  - **Restore guard.** On start, every ledger entry is checked against every store: records, review
    items and sessions stamped below its epoch; journal lines before its last `EXCISED` line, or
    every line of the segment in a journal restored from before it (then a new `EXCISED` line);
    `structured.log` and the CANTOR receipts through per-store watermarks
    (`structured-erasures.log`, `<receipts>/erasures.log`). What it finds is erased again and the
    entry is pending again, so `PURGED` is never certified over restored bytes. The ledger is the
    API #328 will reuse: `ErasureLedger` (memory-api), `FileErasureLedger` (memory-store-embedded,
    `<data-dir>/erasures.log`, or `memory.server.erasure.ledger` to keep it out of a restore).
  - **Status without an oracle.** `GET /api/v1/admin/erasure/{requestId}` takes `tenantId` and
    `subjectId`, asks the erasure authority before any lookup, scopes the lookup by tenant, and
    answers 404 alike for a refused caller, an unknown request and another segment's request. A
    request id is unique within a tenant: reusing it for another segment is refused (409,
    `MemoryStore.DuplicateErasureRequestException`).
  - **An erasure never waits for a pass.** A pass holds the purge lock only to snapshot the pending
    erasures and works on that snapshot; an erasure arriving mid-pass does its immediate step at once
    and is purged by the next pass, never recorded purged by the running one. The journal keeps a
    segment redacted again mid-pass hidden for the next purge.
  - **Journal on the epoch model.** Every journal line is stamped with its segment's erasure epoch
    (`AdmissionJournal.Entry.epoch`, `AdmissionJournal.stamping`); redaction, the restore guard and
    the re-redaction on install hide and remove the lines below an erasure's epoch
    (`redactBelow`), never inferring from where an `EXCISED` line stands. A journal restored from
    between two erasures, or a crash between a second erasure's write-ahead entry and its deletions,
    no longer leaves the second life's lines while the erasure is certified. Unstamped lines read as
    epoch 0.
  - **`BEGUN`.** The write-ahead ledger entry is `BEGUN`, which no pass snapshots; it becomes
    `PENDING` only after every deletion succeeded, so an erasure that throws is never certified
    while its data is live. A retry of the request or the next start rolls it forward.
  - **Placeholder.** Not counted by `size()`, refused as a memory id, and deleted on open if a pass
    left it.
  - **Epoch sources.** A segment's next epoch is one above the highest of the document store, the
    ledger's completed erasures and the journal's stamped lines, so a journal that outlives its
    store never sees an epoch reused.
  - **One invariant.** The erasure's epoch opens durably at the write-ahead step, before any
    deletion; every store erases what is stamped below it and keeps what is at or above it:
    records and review items (stamp-filtered, no blanket delete), sessions, journal lines, dreaming
    proposals (now stamped), tiers, receipts and structured sessions. A write after a failed erasure
    survives its roll-forward; a rewrite keeps its record's epoch. Journal reads hide lines below
    their segment's epoch, so the erasure call reads the journal zero times; the pass removes and
    counts them. Roll-forward runs per segment under its exclusion, so other erasures never wait.
    New `AdmissionJournal.canRedact`.
  - **`redactBelow` is abstract** on `AdmissionJournal` (no silent default), implemented by the
    in-memory, file, `none()`, `appendOnly()` (new), `quiet`, `stamping` and composite journals.
  - **Roll-forward.** A `BEGUN` erasure is rolled forward by a retry, by the next start, and by the
    next pass in the background (with backoff when it cannot be), and its certificate records what
    the roll-forward removed. The consolidation tiers now run inside the `BEGUN` window. The status
    route reports `overdue`.
  - **Nothing a pass does undoes a mid-pass erasure.** The vector index's extra commit writes a
    placeholder with no record data instead of re-writing a live document (which could resurrect a
    document erased or restore one forgotten mid-pass). `AdmissionJournal.redactAndRecord` writes a
    redaction and its `EXCISED` line in one step, and a journal rewrite keeps a segment's marker
    when its `EXCISED` line lands after the rewrite's snapshot. The pass records purged only
    snapshotted entries still unchanged (compare-and-set), and the restore guard takes the pass
    lock.
  - **Hidden from every read in every store, from the write-ahead step.** Once an erasure's epoch
    opens, a record or review item stamped below it is left out of every read of the long-term store
    (records, recall, review queues, consolidation, trunks, dreaming, re-keying and supersession all
    read through that view), and a session created below it reads as absent. Before, records stayed
    readable between the write-ahead step and the deletions (the `alsoErase` window, or until a
    failed erasure was rolled forward), so a consolidation, re-key, revert, dream run or inferred
    record computed in that window was written at the new epoch and survived `PURGED`
    (`ErasureWindowDerivationTest`, every derivation entry point in both windows).
  - **Derived records carry their sources' epoch.** A new record that names sources
    (`derivedFrom`, `rekeyedFrom`) is stamped with the lowest epoch among them. A source that is
    not a stored record (an external id such as a ticket) counts as the current epoch, so such a
    record stays visible.
  - **A derivation that straddles an erasure is refused** (#340's design). Every derived write
    captures the segment's erasure epoch before it reads its sources and passes it to the write,
    which is refused (`MemoryStore.StaleErasureEpochException`) under the write lock if the epoch
    moved: consolidation summaries (`Compaction`), tier summaries (`Consolidation.Backend.admit(record,
    readEpoch)` and the new `Backend.erasureEpoch()`, both required), trunks (rebuild and
    re-derivation), dream proposals (queued with the run's epoch, re-dreamed from fresh reads up to
    three times, and refused at acceptance), inferred records (`queueInferred` now requires the
    read epoch, and its review item takes the record's epoch), and re-keying (the plan carries
    `erasureEpoch`). New overloads: `MemoryStore.remember(record, embedding, readEpoch)`,
    `MemoryStore.admit(..., readEpoch)`, `SecuredMemoryStore.admit(..., readEpoch)`. Before, a
    consolidation that read before an erasure and wrote after its deletions kept the erased text
    through `PURGED`. A revert reads and writes under one hold of the write lock, so it cannot
    straddle. Records written by callers (remember, supersede, decisions) carry the caller's own
    reads, which the store cannot see; they are stamped from their stored sources as above.
  - **Session extraction, compaction and promotion** capture the segment's epoch before reading
    the session: an extraction whose model call straddles an erasure stages nothing (before, a new
    turn re-created the session and the fact extracted from the erased turn was staged at the new
    epoch), a compaction is not committed, and a promotion's admissions carry the epoch. Staged
    records take the lowest stamp of the turns they were extracted from.
  - **A refused follow-on derivation never fails the caller.** A consolidation tier's derivation
    offered by an admission or a removal, and the trunk re-derivation after a removal, are dropped
    when refused, counted (`Consolidation.derivationsDroppedByErasure`,
    `Memory.followOnDerivationsDroppedByErasure`) and logged at DEBUG; the write or delete
    succeeds. A request that is itself the derivation (`POST /api/v1/memories/trunks`,
    `/memories/consolidate`, `/dreaming/run`) answers 409 Conflict with a retry message
    (`ErasureConflictAdvice`), never 500. An exhausted re-dream is logged at WARN.
  - **An erasure never waits for a summarizer.** `Consolidation.erase` takes no tier lock: a
    derivation in flight is refused at its write by its read epoch, and the tier's state is rebuilt
    from the store before the next derivation. Before, an erasure waited on the tier's lock for as
    long as a summarizer call took (from #309).
  - **Clients can hold their own derivations to the rule:** capture
    `memory.engine().erasureEpoch(scope)` before reading, and write with
    `Memory.remember(principal, record, readEpoch)`.
  - **Opening a store deletes nothing.** `FileDocumentStore` and the file journal no longer delete
    a stale compaction or rewrite copy on open, so a reader opening during a writer's compaction no
    longer fails it (and backs the pass off); the writer removes stale copies
    (`Memory.repairAsWriter`, called on build when erasures resume there, and by memory-server
    and the CLI's writer opens). Opening also no longer cuts a torn final record or line: a reader
    skips it in memory (it may be a writer's line still being written) and the writer cuts it
    (`repairAsWriter`, or its first write, which refuses if the file grew since open). `requireDerivationWithinSegment` compares the raw
    store with the unfiltered index, so a hidden source is never "another segment".
  - **The journal is attached before any pass.** The CLI, memory-server, memory-mcp-server and
    the Spring starter hand the journal to the builder (or `AdmissionJournal.none()` when they
    keep none), so it is attached before `build()` resumes erasures. A journal is optional: a
    memory built without one keeps none (`AdmissionJournal.none()`) and purges normally. A journal
    attached later (`engine().admissionJournal`) has every erasure in the ledger re-applied as it is
    attached, before it serves a read: its lines below each erasure's epoch are hidden and, by a
    writer, removed from the file (a reader only hides them; `Memory.repairAsWriter` removes them
    at the writer's start). Before, a CLI write rolled an overdue erasure to `PURGED` before the
    CLI attached the journal, and the segment's lines stayed in it.
    Lines a writer's attach removes count toward the erasure's `journalEntriesRedacted`. A reader
    that finds lines of an erasure already `PURGED` logs one WARNING and counts them
    (`erasure.journalLinesAwaitingWriter` on `/config` and in the CLI's `config`); it writes
    nothing, and the next writer command or server start removes them.
  - **A tier built before an erasure and registered after it** is read back from the store once
    registered (`Consolidation.resync`), so it never condenses what the erasure removed.
  - **Drops are visible.** `CompactionStats.droppedByErasure` (and `droppedByErasure` in the
    maintenance response) tells a consolidation an erasure refused from one whose summarizer
    returned nothing; `/config` reports `erasure.followOnDerivationsDropped` and
    `erasure.tierDerivationsDropped`. The MCP "Erased meanwhile" message is removed: no tool can
    reach that refusal.
  - **Backstop.** Each purge pass re-runs the stamp-filtered deletion for every pending erasure's
    segment, under that segment's exclusion, before it compacts, and logs anything it finds.
  - **CLI reads never purge.** A CLI command that takes no store lock no longer resumes erasures,
    runs a purge pass or schedules one, so a read leaves every file byte-identical. Before, a read
    with an overdue erasure rewrote `memories.log` under a live writer (losing the writer's later
    appends) and logged failures from the vector collection it had not opened.
  - **Ids and scopes refuse control characters.** A memory id with the key separator (U+001F) or
    any other control character is refused at the write, as are tenant, scope, agent and session
    ids; the hiding view parses a key's segment from the front. Dream proposal epochs are evicted
    with the proposals, so both stay within `DreamCadence.RETAINED`.
  - **Rewrites keep stamps in every store.** A review item keeps its first stamp when it is resolved
    or closed. A session keeps the epoch it was created under, and each turn and staged memory the
    epoch it was first written under (`~<session>~#<turns>;<staged>#` before the session JSON;
    values without the header read every element as the session's stamp). Before, both were
    re-stamped on every rewrite, so a session or review item from before a failed erasure, touched
    while it was `BEGUN`, survived the roll-forward.
  - **Journal lines carry their record's epoch.** `queueInferred` and `applyEvent` journal under the
    write lock (where an erasure raises the epoch), and the store stamps a line with the epoch of
    the record it names (`AdmissionJournal.stamping(delegate, stampOf, epochOf)`). Before, a line
    recorded after the lock could take the erasure's epoch and outlive its erased record.
  - **A dream run that straddles an erasure.** Its review item is stamped with the epoch the run
    read under, and a proposal held after the erasure's `discardBelow` ran is dropped.
  - **No count before there is one.** The erasure no longer reports `journalEntriesRedacted` (it was
    always 0): the certificate has it once the pass has removed and counted the lines, and the
    erase response's new `journal` field says `hidden`, `removed` or `cannot-redact`. The `EXCISED`
    line no longer says "journal redacted (0 entries)". `AdmissionJournal.canRedact` is abstract (it
    defaulted to true, so a journal that never implemented removal certified complete erasures);
    `ErasureCertificate.journalRedactable` records it, and `complete()` is false whenever it is.
    Ledger entries written before this read as redactable.
  - **One lock order.** The purge lock, then the segment's session exclusion, then the store's write
    lock. `Memory.erase` takes them in that order and refuses to run inside the segment's exclusion;
    memory-server's route erases its own stores through the new `Memory.erase(..., alsoErase)`.
  - **Failures do not latch.** Every store is attempted in a pass even when another fails, and a
    failing pass is retried with backoff (1 minute, doubling, at most 30). A failed `structured.log`
    compaction no longer marks the structured storage failed, and its purge no longer holds the
    sessions' monitor.
  - **Vector generations.** `VectorCollectionIndex.compact` no longer deletes generation
    directories itself (that raced a concurrent commit). Persistent collections open with vectors'
    pruner (every second, two generations retained, as #339/#352 does); after compacting, the index
    commits one more generation so every older one leaves the retention window and waits, polling
    the directories, until the pruner has deleted them, at most 30 seconds, else the pass fails and
    the erasure stays pending. Cost: one extra generation per pass. The compaction also deletes
    `<root>-damage/discarding/` (generations a crash left mid-discard, with record text) and fails
    if it cannot. A CLI command that leaves the persisted collection unopened fails the pass rather
    than certifying `PURGED` over it; a collection that refuses to open (#339) stops memory-server
    and the CLI from starting, so no pass runs over it.
  - **Close.** `Memory.close()` waits up to 30 seconds for a running pass before closing the stores.
  - **Attachments.** `attachments.log` is not erased: it holds grants, not memory content, and
    erasing a read-only grant would let a later attach widen it (#222). The docs no longer count it
    among the stores `PURGED` covers.
  - New: `PurgeStatus`; `ErasureCertificate.purgeStatus`, `purgeDeadline`, `purgedAt`,
    `segmentEpoch`, `pending`, `purged`, `purgedLate`; `GET /api/v1/admin/erasure/{requestId}`; `Memory.erasureStatus`,
    `Memory.erasurePurge`, `Memory.purgePending` (a pass now, returning what it purged); `Memory.Builder.erasureLedger`, `purgeWindow` (at most 30 days),
    `purgeSchedule`, `purgeScheduling`, `resumeErasuresOnBuild`, `admissionJournal`; properties
    `memory.server.erasure.purge-window`, `purge-margin`, `purge-batch`, `ledger`.
  - `DocumentStore.compact()` and `VectorIndex.compact()` are new required SPI methods (abstract, so
    a durable store cannot inherit a no-op; owner decision). `FileDocumentStore.compact` always
    forces its rewrite and the directory, deletes a stale `<log>.compact` on open, and counts its
    rewrites (`compactions()`). `VectorCollectionIndex.compact` compacts the collection and deletes
    every generation directory but the current one, so the collection can no longer walk back to an
    earlier generation; the remedy is `memory.server.vectors.rebuild=true`.
  - `AdmissionJournal.FileJournal.redact` now hides the segment's lines from reads and leaves their
    removal to the new `AdmissionJournal.purgeRedactions()`; `EXCISED` lines are kept by the
    rewrite. `GuardedSessions.erase` and `StructuredSessions.erase` no longer compact
    `structured.log` themselves; `purge()` does, in the pass.
  - Writes keep flowing during a pass: the logs and the journal compact copy-on-write (lock held
    to snapshot, and to append the tail written meanwhile and swap), and a write landing mid-pass is
    carried into the new file. The vector collection's compaction holds vectors' writer lock for its
    rebuild. Not measured: how long a pass takes and the writer stall it causes (#337).
    Not reached: backups, copies outside the data directory other than the journal and the CANTOR
    receipts, and file-system or SSD remanence.
  - `AsyncErasurePurgeTest` (facade: hidden and pending with the bytes on disk, then purged; one
    rewrite for 25 erasures; a pass that fails mid-way; restart before and past the deadline; a
    restored backup; writes during the pass; the guard keeping post-erasure records; the 30-day cap),
    `ErasureLeavesNoBytesOnDiskTest` (server, through the scheduler), `StructuredSessionsErasureTest`,
    four `FileDocumentStoreTest` cases (one writes during a compaction), `StructuredPurgeTest`,
    `ErasureCompactionTest`, and the full-restore case in `CantorReceiptsErasureTest`.
    Supersedes #325, #346 and #348.
- A LangChain4j AI Service can keep its conversation in working memory and have a failed question
  marked failed (#349). New `MemoryChatMemory` (a `ChatMemory`) and `MemoryChatMemoryProvider` (a
  `ChatMemoryProvider`): LangChain4j adds each message to its chat memory once, and each add is one
  new turn, so nothing infers which message is new, as a `ChatMemoryStore` handed the whole window
  must. `messages()` is the session's `contextMessages()`, windowed by this library (the system
  message first, then the newest turns within the session's token budget and an optional
  `maxMessages`), so a failed question is never handed back to the model; nothing is evicted from
  working memory by reading. `clear()` and `set` (1.17.0+) act on that view (below); the
  asynchronous methods (1.20.0+) run on the provider's executor.
  - Failed questions are marked by identity, with no words compared, and ownership is never
    guessed: a turn added on a thread with no invocation on it (an application's own add, an
    asynchronous service's add, a streaming tool round on a callback thread, a service without the
    listener) belongs to no invocation, is never marked by another invocation's failure, and is
    counted (`unattributedQuestions()` for questions). Built with the new
    `ConversationCaptureListener.Builder.chatMemory(provider)`, the listener pushes each invocation
    on a per-thread stack at its started event, and the memory's next user-message add on that
    thread is that invocation's question; a failure marks that exact turn, synchronously, before
    LangChain4j hands it to the application. LangChain4j names no invocation to a chat memory on
    any line; it adds the question on the calling thread after augmentation and guardrails, and
    fires listeners synchronously (source citations in `docs/framework-compatibility.md`). The stack
    makes it safe for an AI service run inside an invocation (an LLM-as-judge guardrail). From
    1.17.0 the request-issued event takes an invocation off the thread before its model call when
    its service keeps its history elsewhere. Upstream, langchain4j/langchain4j#7047 proposes passing the
    invocation's identity to chat-memory operations.
  - `messages()` is a view, and each call hands out new message objects. Nothing LangChain4j does
    through the memory removes a turn from working memory: a turn it takes out is hidden (marked in
    the session's data, left out of later views, shown again if one of its objects is added back).
    - A hidden turn takes the failed turns' path (owner decision 2026-11-10): the new
      `WorkingMemory.HIDDEN_PREFIX` session-data mark and `WorkingMemory.isHidden`, and
      `contextMessages()` and `unpersistedMessages()` leave hidden turns out, so they are neither
      handed back to a model nor extracted; compaction may fold them and leaves them out of its
      summary. memory-server's session response marks each turn `hidden`.
      `TranscriptReadersTest` reviews hidden turns with failed ones.
    - An answer an output guardrail rejected is hidden the moment it is rejected, found by the
      identity of the message LangChain4j added (the `OutputGuardrailExecutedEvent` carries it),
      and the mark is persisted then: it is out of every other reader's view and of a restarted
      process's view at once. It is never extracted: until its invocation's outcome, or its
      guardrails' acceptance, none of the invocation's turns is offered to extraction (an extraction
      gate, `WorkingMemorySessions.addExtractionGate`), so no pass can stage the answer between
      LangChain4j's add and the guardrail's verdict; and should anything have been staged from a
      turn later hidden this way (a turn with no invocation to own it), it is discarded
      (`Discard.HIDDEN_TURN`, `Discards.stagedHiddenTurn`, memory-server's
      `sessionStagedHiddenTurn`), as a failed turn's is. Only the rejecting invocation's own reads
      show it until its outcome, as LangChain4j's reprompt and its removal by position expect.
      LangChain4j keeps a rejected answer in the chat memory when the reprompt that follows
      succeeds; it is now never extracted. An extraction pass that was offered a turn which is
      failed or hidden by the time the pass commits stages nothing, and its other turns stay
      unconsumed. A wrapper that copies the answer on its way into the memory defeats this, and is
      counted and reported once.
    - Every turn has an id (`MemoryMessage.id()`, `turnId()`), assigned when a session holds it:
      unique in the session and stable. A turn appended without one gets its time, or its time and
      `#2`, `#3`... when another turn of the session has that id, so sessions stored before ids
      read back with the ids their time-keyed data already used; an id is never given again in a
      session: a turn whose time is not after the latest time the session retired (compaction
      folded, a saved window dropped; `WorkingMemory.RETIRED_KEY`) gets its time, `~` and the
      session's next sequence number. The codec writes ids (format `v3`) when they are not
      derivable from times, which is always once the session has retired a turn. Every mark is keyed on the id: hidden marks,
      the adapter's tool calls and content parts, and `EXTRACTED_FROM` (which still matches the
      earlier role-time-words digest). Two turns sharing a time never share a mark.
      `MemoryMessage.equals` does not compare ids; `isSameTurnAs` compares them when both turns have
      one. Compaction removes a folded turn's marks with it (`WorkingMemorySessions.registerTurnData`
      names the prefixes; the hidden mark is registered already).
    - New core API: `WorkingMemorySessions.hideTurns(session, turns, withdraw, now)` and
      `showTurn`. A chat memory's clear hides without withdrawing (what was staged from the turns
      stays); a rejected answer is withdrawn.
    - A streaming invocation's output guardrail runs on the model's callback thread and removes a
      rejected answer there, synchronously within the guardrail's event dispatch
      (`AiServiceStreamingResponseHandler` 1.17.2 `:289-292`/`:427`, 1.23.0 `:498`; the event is
      fired by `AbstractGuardrailExecutor` 1.17.2 `:123`, 1.23.0 `:127`): the invocation is put on
      that thread at its guardrail event until its outcome, so the removal's clear is its own and
      no turn outside its view is hidden. The asynchronous chat-memory methods carry the calling
      thread's invocation to the executor.
    - A streaming invocation leaves its caller's thread once its model request is built (or at
      the request-issued event, 1.17.0+), so a later call on that thread, such as the application's
      own `clear()`, is never taken for it when its outcome never comes (a stream started with
      `ignoreErrors()` below 1.23.0). An invocation with no event carrying its id for 30 minutes
      (its start, request issued, guardrail executed) is settled as stale and counted
      (`MemoryChatMemoryProvider.staleInvocations()`): it is unpinned and taken off any thread it
      was put on for a guardrail event. A synchronous invocation stays on its own thread (that
      thread is inside it until it returns), so its own reads stay its own if it is alive after
      all. Only an event carrying its id is its activity: what its thread adds or reads is not, so a
      lost invocation goes stale however busy the application is on that thread. Its identity is
      kept as a tombstone for two hours after it was decided, so a late guardrail event or outcome
      still hides, withdraws and marks failed as its own.
    - An invocation's turns are decided without an outcome at the earlier of 30 silent minutes and
      its session's expiry less a margin (a tenth of the session's TTL, at most five minutes), by
      one rule in every capture mode (owner decision of #296: an unanswered question is kept,
      marked failed). A time-based decision is a guess, so it does the least and is reversible:
      the question is marked failed, nothing is hidden or withdrawn (those stay reserved for a
      guardrail rejection or a reported failure), and the invocation's own view is unchanged: its
      reads still show its question, so an invocation alive after all (a tool that ran longer than
      the bound) sends the same request it would have sent. Any event carrying its id (request
      issued, 1.17.0+; guardrail executed; its outcome) revives it: the mark comes off
      (`revivedInvocations()`; new core `WorkingMemorySessions.unmarkTurnFailed`). Its turns stay
      held from extraction through the decision, and turns added on its thread after it went stale
      or was decided are attributed by thread alone, so they are held as doubtful: if an event
      carrying its id revives it they are its own, held until its outcome (a failure then marks
      them); if it is finally forgotten (two hours after the decision) they are released as
      ordinary turns. So nothing an invocation's outcome may still condemn is extracted or promoted
      in between. On 1.6.0, which has no request-issued event, a decided invocation that is alive
      is revived only by its guardrail event or its outcome; until then its question shows as
      failed in the session transcript (it is held from extraction either way, and nothing is
      released). Counted (`MemoryChatMemoryProvider.decidedWithoutOutcome()`); a success after a
      decision counts as a revival too, so `revivedInvocations()` means the same on every line.
      Each decision and each revival is one step under the conversation's session lock: the
      decision is re-checked there against a revival since the sweep prepared it (a generation
      number), and counts only once its failed mark is stored, so a store failure leaves the
      question undecided, held, and retried by the next sweep; a success also takes the mark off
      unconditionally. A tombstone is decided before it is forgotten, two hours after its
      decision, whatever the gap since the last check. Forgetting is final by every path (the
      tombstone's age, or the bound of 4,096 tracked invocations): an undecided question is marked
      failed and a clear the invocation was taken for is applied. An application's `clear()` on a
      thread whose invocation is stale or decided is the application's (hidden for every thread);
      one made while the invocation still looked alive is taken for its own, its cleared turns
      held from extraction meanwhile, and takes effect when it is finally forgotten. The check
      runs at every extraction pass (once, before the session is read) and every chat-memory
      operation (at most once a second per provider), so it needs no other invocation to start. A cancelled stream is decided this way on 1.17.2, which reports no
      cancellation; 1.23.0 reports it as an outcome (`AiServiceStreamingResponseHandler` 1.23.0
      `:259-286`), with the same result.
    - Providers built over one `WorkingMemorySessions` share one extraction gate and one
      session-gone callback, kept inside the sessions instance (new core
      `WorkingMemorySessions.extension(Class, Supplier)`, one instance per type, created outside
      any lock so a `create` may itself ask for an extension; a `create` must be free of side
      effects, and one that throws leaves nothing behind), so a discarded sessions instance and its
      providers are collected together. New core `WorkingMemorySessions.ExtractionGate`
      (`beforePass` once per pass, then `eligible` per turn) replaces the per-turn predicate. An idle provider is held weakly, so building providers per request or per
      tenant adds none and a dropped one is collected. A provider with an invocation that claimed
      its question and is neither settled nor forgotten is held strongly until it is, so its
      question is decided and its turns released even when the application dropped it mid-stream;
      the gate consults only those holding turns of the session being extracted. A listener whose
      service has no chat memory never claims, so it never holds a provider. The adapter starts no
      thread: every extraction pass and chat-memory operation of any provider over the sessions
      sweeps the busy ones, and an application that wants decisions while its conversations are
      idle calls `MemoryChatMemoryProvider.sweep()` or schedules it on its own executor
      (`sweepEvery(scheduler, period)`). Every sweep catches, logs and skips a failure of one
      provider, `Error`s included, and never throws; an unreadable session is decided by staleness
      alone without stopping the provider's other decisions. The task `sweepEvery` schedules refers
      to its provider weakly and cancels itself once the provider is collected. A question is
      claimed (and any other turn attributed) in the locked step that stores it; indexing and
      re-indexing a provider never interleave, and each extraction pass first indexes any busy
      provider missing from the index for that session. A forgotten invocation's question and
      cleared turns stay held from extraction until its finishing is stored, and its clear withdraws
      anything staged from them. One gate's `beforePass` failing no longer aborts an extraction
      pass.
    - `setSystemMessage` retires the system turn it replaces, so its id is never given again.
    - A message's large parts are written as attachments in the append's own step, after it has
      expired a lapsed session, so an image sent after the session's TTL is never left pointing at
      an attachment the expiry deleted.
    - `clear()` inside an invocation (an output guardrail reading, clearing and adding back what
      it keeps) records that the invocation cleared the view it last read and stores nothing;
      objects of that view added back are kept by identity; at the invocation's outcome, reported
      by its id, the view's turns not added back are hidden. Until then only that invocation's own
      reads leave them out, so a concurrent invocation on the same conversation is never sent a
      request without the history, as it could be when a clear took effect before its re-adds.
    - `clear()` with no invocation on the thread hides every turn but the system message, at once,
      whichever thread read the conversation last. `MemoryChatMemory.forget()` erases.
    - `set` (a compensated tool) acts on the view that issued the objects it is given: the view's
      objects it is not given are hidden, and a replacement goes right after the message it
      replaces; given objects of no known view, it hides the conversation as a direct `clear()`
      does and adds them.
    - A view a running invocation read is kept with the invocation and pinned in the provider's
      bound, so reading many other conversations meanwhile cannot make its re-adds store turns
      twice. An object already stored is never stored again.
  - The view always holds the current exchange (question and tool rounds), keeps tool requests
    with their results, counts an oversized exchange (`oversizedWindows()`), and, when compaction
    has folded earlier turns, carries the session's summary as a system note after the system
    message (the note is never stored). A failed invocation's every turn is marked.
  - A wrapper that copies the messages it is handed (equal objects, not the same ones) is
    recognised only inside an invocation's own clear and re-add: a copy equal to an object of the
    cleared view is taken as that object. A copy of the summary note is recognised by its "Summary
    of the earlier conversation:" start, never replaces the system message and is never stored.
    Copies are attributed to no invocation and never marked failed, are counted
    (`copiedMessages()`), and are reported once in a WARNING ("the memory is wrapped by something
    that copies messages; failure marking needs the original instances"). Outside that sequence a
    message equal to an earlier one is a new turn.
  - What a turn's text cannot hold is kept in the session's data for as long as the turn is in the
    session, failed or hidden, so messages are rebuilt as they were, after a restart too: tool ids,
    names and arguments, and a user message's name and parts (text, images with their detail level,
    audio, video and PDF files, by URL or base64 data with their mime type). A part of any other type
    is refused when the message is added, not dropped. Base64 data over 64 KiB is kept as a session
    attachment (new `WorkingMemorySessions.putAttachment` / `attachment`: content-addressed, deleted
    with the session when it is cleared, expires, is erased or ends with a task), so appending a
    turn no longer rewrites it. Parts
    count toward the view's budget at their stored size (four characters a token, as text), which
    overstates what a vision model charges, so a large image leaves the view early.
  - One lock: every chat-memory operation runs inside `WorkingMemorySessions.serialized` for the
    conversation's session and waits for no other lock while holding it, so an application that
    calls the memory inside `serialized` for the same session cannot deadlock against it (it could,
    with a second lock on the adapter's views).
  - Views are dropped when their session leaves working memory (deleted, expired, erased; the new
    `WorkingMemorySessions.onSessionGone` hook on the #294 discard path), and at most 1,024
    conversations' views are kept (least recently used dropped, a conversation with a running
    invocation never), so no message text outlives its session in the adapter.
  - `WorkingMemorySessions.appendTurn` gives each turn a time no other turn in its session has, so
    the stored turn names exactly one turn; `WorkingMemorySessions.setSystemMessage` keeps one
    system message, first.
  - An invocation that did not add its question through the memory (a service without chat memory,
    or with another) is written by the listener as an unbound listener writes one, in the words an
    input guardrail left (nothing when a guardrail refused it), counted in
    `unclaimedInvocations()`, and reported once in a WARNING.
  - Not covered: asynchronous and reactive AI services (1.23.0) add the question off the
    invocation's thread, so its failure is not marked (`unmarkedFailures()` counts it). LangChain4j's
    output-guardrail removal takes out the last assistant message of the view, by position
    (`OutputGuardrailExecutor` 1.17.2 `:121-132`, 1.23.0 `:229-240`); when another invocation's
    answer on the same conversation landed after the rejected one, that answer is the one removed,
    as with `MessageWindowChatMemory` (here it is hidden, not removed). On a synchronous invocation
    with the listener the rejected answer is marked failed, so it stays out of every view all the
    same. A clear without the listener registered is always a direct clear. On 1.6.0 an
    invocation whose service keeps its history elsewhere stays on the thread until it ends; below
    1.23.0 a stream started with `ignoreErrors()` reports no failure.
  - `MemoryChatMemoryStore` stays as a plain store without failure semantics, for an application
    that keeps LangChain4j's own chat memory; `docs/framework-compatibility.md` has the migration.
    The adapter gains a `compileOnly` dependency on the `langchain4j` module, where
    `ChatMemoryProvider` lives.
- A failed model call no longer leaves the user's turn in working memory as a question nobody
  answered (#296; owner decision 2026-11-09: keep the turn, marked failed). Spring AI's
  `ConversationCaptureAdvisor` recorded the turn in `before`, and `BaseAdvisor.adviseCall` has no
  exception handler, so a throwing model skipped `after`. Its streaming aggregation hands over a
  response only on completion. The LangChain4j listener wrote the turn on the started event and
  ignored the error event. Extraction was then offered the turn, and the next turn recalled it as
  context. What each framework does on a failure was read from the bytecode of all six matrix
  versions; `docs/framework-compatibility.md` has the table.
  - A failed turn stays in the transcript marked failed (`MemoryMessage.isFailed()`) and is left out
    of extraction, compaction's summary, dreaming, the MCP `working_memory_get` tool, the workbench
    demo's working-memory tool and `MemoryChatMemoryStore`'s history window, which all read the new
    `WorkingMemory.contextMessages()`. memory-server's session turns report `failed`. Every write
    goes through `WorkingMemorySessions.serialized`, and the application gets the model's exception
    unchanged. There is one route; no setting chooses another.
  - Spring AI: `ConversationCaptureAdvisor` overrides `adviseCall` and `adviseStream` and calls
    `WorkingMemorySessions.markTurnFailed` when the model call throws, or the stream errors or is
    cancelled before it completes. `before` and `after` are unchanged.
  - Nothing extracted from an unanswered turn survives. A staged memory now carries
    `wm.extractedFrom`, the turns its extraction pass was offered (removed before promotion). When
    `markTurnFailed` marks a turn that a pass consumed while the call was running, every memory that
    pass staged is dropped through the #294 discard step with the new reason
    `Discard.FAILED_TURN` (journalled, counted as `Discards.stagedFailedTurn`, reported on
    `/api/v1/config` as `sessionStagedFailedTurn`, announced), and the pass's other turns are offered
    to extraction again. A memory promoted before the failure is not touched.
  - LangChain4j: `ConversationCaptureListener` records a completed invocation through the new
    `WorkingMemorySessions.recordExchange`, the user turn and the answer in one step. In summary mode
    (1.23.0+) a failed or cancelled invocation writes the turn marked failed. In per-event mode the
    turn is written marked failed as the invocation starts and unmarked in place on completion,
    because below 1.23.0 a stream started with `ignoreErrors()` fires no error event (its handler
    fires one only when an error handler is set, and `ignoreErrors()` sets none). An unreported
    failure therefore leaves the turn marked failed, not lost; a running invocation's turn reads as
    failed until it completes.
  - A stream that fails after some tokens stores none of the partial text.
  - `MemoryRecallAdvisor.adviseStream` no longer wraps a streaming error. The inherited method
    replaced it with `IllegalStateException("Stream processing failed")`, so with the recall
    advisor in the chain the application never saw the model's own exception.
  - `MemoryMessage` gains a `failed` component, `markFailed()`, `isFailed()` and `isSameTurnAs`; the
    four-argument constructor remains. `WorkingMemory.unpersistedMessages()` leaves failed turns
    out; `WorkingMemory.withoutStaged(Set)` is new. Compaction folds a failed turn without
    summarizing it. `replaceMessages` keeps the failed turns a framework's window does not carry.
  - `WorkingMemoryCodec` writes format `v2`, which adds the flag per message, only for a session
    that holds a failed turn. Every other session is encoded as `v1`, byte for byte as before.
  - `TranscriptReadersTest` (memory-core) guards the risk of keeping failed turns: it scans every
    `src/main/java` tree for `messages()` calls and fails unless each is on a reviewed list with its
    reason (shows failed turns marked, stores the mark, session lifecycle, not a transcript), and
    checks that the conversation readers read `contextMessages()`. It found the workbench demo's
    reader, now moved. memory-core's test task declares those sources as inputs, so a new reader
    elsewhere reruns it.
  - `FailedModelCallTest` (both adapters: call, stream failing before and after tokens, cancel,
    extraction during the call, an unreported stream failure, overlapping invocations, the next
    turn's recall through a real `ChatClient` or `AiServices`) and `FailedTurnTest` (memory-core).
    The first versions of `FailedModelCallTest` failed on every matrix cell before the fix. The two
    tests that pinned the old behaviour (`theUsersTurnIsKeptEvenWhenTheModelNeverAnswers`) were
    removed; the Spring AI one is now `theUsersTurnIsRecordedBeforeTheModelIsCalled`.
- Model receipts left in the pre-#331 flat layout are deleted on the first start after the
  upgrade (#331 follow-up, owner decision 2026-11-09). They are attributed to no segment, so no
  erasure could reach them. `RecordedCantorModel`'s construction renames each top-level call
  directory of the receipts directory (everything except `segments/` and `.erased-` tombstones)
  to a tombstone, forces the directory to the device, deletes the tombstones, forces it again,
  logs the count once at INFO and writes `.receipts-layout-segments`, so it runs once. This layout
  writes the marker before its first receipt, so receipts it writes are never taken for old ones.
  An upgrade note is in `docs/rest-api.md`.
  - `RecordedCantorModelTest.legacyFlatReceiptsAreDeletedOnceOnTheFirstConstructionAfterUpgrade`.
- A recall overlapping a segment erasure could write the erased records back after the certificate
  (#338, approved by the owner 2026-11-09). `MemoryStore.recall`'s access-time touch rewrote the
  records it had ranked without the write lock and without checking they were still stored, so a
  touch landing after `erase` put them back: readable, recallable, in the lexical index and in the
  log. A direct `MemoryStore.remember` also wrote unlocked, so its document, vector, lexical entry
  and journal line could fall on different sides of an erasure.
  - Recall still ranks without a lock. Its write-back now runs under the write lock, and touches
    the version still stored, skipping a record that is gone, so it also no longer overwrites a
    claim, forget or verification that landed between the read and the touch.
  - Every record write goes through `write` or `writeWithExistingEmbedding`, and both now throw
    when the write lock is not held; `writeWithExistingEmbedding` also throws on a record that is
    not stored, so a rewrite never creates one.
  - `remember` takes the write lock for its write and its journal line, and `admit` writes its
    journal line before releasing the lock. A write concurrent with an erasure now lands wholly
    before it (and is erased) or wholly after it (and stands as a later write).
  - `EraseVersusWriteBackTest` (memory-core). Measured on main before the fix, three runs each:
    recall-touch against erase, 125, 101 and 78 of 3,000 trials resurrected records; the same race
    over a file-backed log, 100 of 100 trials replayed erased records after a reopen (0 of 100 with
    touch off); remember and admit against erase, 36, 58 and 60 of 300 trials split a write across
    the erasure. After the fix, 0 in every run.
  - Not covered: derived records computed outside the store's lock from records an erasure then
    removes (`Compaction.consolidateOlderThan`, trunk rebuilds and re-derivations, decision logs)
    can still be written after the erasure, because `requireDerivationWithinSegment` allows
    sources that resolve nowhere (#340). Consolidation tiers are excluded by #309.
- Trunks are forget-safe (#267, E128 arm d, approved by the owner 2026-11-09). Before this, under
  the default `memory.server.derived.on-source-retired=off`, a trunk kept a claim removed by
  `DELETE /{type}/{id}` or by a scoped forget, and the next `POST /trunks` narrated it again as
  history (E127: all 1,172 removed MemoryAgentBench claims were still cited by a current trunk).
  - **On a removal.** `Memory.invalidate` (every overload, which `DELETE` and the MCP
    `memory_delete` tool call) and `Memory.forgetApply` now call `ClaimTrunk.rederiveCiting` after
    the consolidation tiers. Of the ids just closed, only those closed by `RETRACTED`, `FORGOTTEN`
    or `ERASED` count. Every current trunk whose `derivedFrom` names one is retired
    (`SOURCE_RETIRED`, writer `derivation`) and written again under the same anchor from its
    remaining claims, in the same order, admitted as the caller as a rebuild's trunks are.
    Superseded and contradicted claims stay in it as history. A trunk left with no claim is not
    written again. This happens under every derived-source policy; a trunk the policy already
    retired stays retired. Segment erasure deletes the segment's trunks with everything else, as
    before.
  - **On a rebuild.** `POST /trunks` compacts under the same filter, `ClaimTrunk.notRemoved`, so a
    rebuild never brings a removed claim back. The rebuild moved from `TrunkService` into the
    facade, `Memory.rebuildTrunks`, which `TrunkService.rebuild` calls. Like curation, it is refused
    to an agent while agent memories are private; `POST /trunks` runs as the user, so the route is
    unchanged. `ClaimTrunk.toRecord` is the one place a trunk record and its metadata are built,
    for both paths. The shorter
    `ClaimTrunk.compact` overloads now leave removed claims out; the overload taking a predicate
    filters by that predicate only.
  - **No end time from a removed replacement.** A claim closed by a replacement that was later
    deleted or forgotten stays closed (it is not made current again), and a trunk now narrates it
    `[not current]` instead of `[until t]`, so the trunk no longer shows that a replacement existed
    or when it took over. It is not counted in the trunk's `churn` or `hasHistory` either. While the
    replacement stands, the end time is shown as before. `ClaimTrunk.shownEnd` decides it: the
    earliest closing claim whose cause was not removed, the cause found through the claim's
    `causeContentHash` (new `MemoryStore.withContentHash` lookup) or else its `supersededBy`. The
    walk's narration (`ClaimTrunk.narrateClaims`, which now takes the store) uses the same rule; it
    narrates only claims valid now, so it never printed an end time. On a removal,
    `rederiveCiting` also retires and re-writes a current trunk that cites a claim the removed one
    closed without citing the removed one, which happens when a trunk's claim limit took the
    earlier value and not its replacement; otherwise that trunk would keep the `[until t]` until the
    next rebuild. The claims are found in the removed claim's history (new
    `MemoryStore.withClaimKeyOf` lookup) and through its `supersedes` pointer.
  - **Other surfaces that show such a claim's end** were checked and left unchanged. Record reads
    (`GET /records`, `/records/{id}/versions`, `/memories/{type}/{id}`, the audit routes, the CLI's
    `history`), the projection and the OKF export show `validTo`, the invalidation claims and
    `supersededBy` as stored. They also show the removed replacement itself, because a deletion and
    a forget retire a record and keep it. The admission journal records the replacement's own
    lines. Hiding the end date on those surfaces would hide nothing, and the projection's write-back
    and fingerprint read those fields. Consolidation summaries condense the text of current records
    only and print no validity. After an erasure none of these surfaces holds anything of the
    segment: the records, the trunks, the journal lines and the tier are all gone. No route or
    command named "explain" exists.
  - **A second `POST /trunks` over unchanged claims left no trunk current.** The previous trunks
    were retired at the facade clock's reading, later than the instant the new trunks started, so
    each new trunk was the exact duplicate of one still valid at its start, nothing was admitted,
    and the route answered with the retired ids. Run against main at `76e8a92e`: 0 current trunks
    after the second rebuild, where 2 were expected. `Memory.rebuildTrunks` retires them at the
    rebuild's own instant.
  - **Measured on the production path** (E128 amendment of 2026-11-09, `results-production.md`):
    after a delete or a forget, and after a later rebuild, no current trunk cites or narrates a
    removed claim. Every still-current claim stays covered, and no trunk dates a claim by its
    removed replacement. This holds on MemoryAgentBench and LongMemEval-S. Cost on
    MemoryAgentBench: 4.72 trunks written per `DELETE` and 986.0 per forget, against 5,326.59 and
    2,519.25 for a full rebuild per event.
  - **Library changes.** `ClaimTrunk.narrateClaims(store, anchor, claims, asOf)` replaces
    `narrateClaims(anchor, claims, asOf)`. New: `ClaimTrunk.notRemoved`, `shownEnd`,
    `rederiveCiting` (with `ClaimTrunk.Rederived`), `toRecord`; `MemoryStore.withContentHash`,
    `withClaimKeyOf`; `Memory.rebuildTrunks`.
  - Tests: `ClaimTrunkTest` (core), `TrunkForgetSafetyTest` (facade) and
    `TrunkForgetSafetyHttpTest` (server) check trunk ids, `derivedFrom` and text after a delete, a
    forget, a rebuild and an erasure. They also check the end-time rule both ways. The pinned
    limitation `RemovalReachesTierHttpTest.aDeletedClaimStaysInItsTrunkAndARebuildNarratesItAgain`
    is removed.
- Deletions and forgets reach the consolidation tier (#267). With consolidation on, only a store,
  an extracted fact and a `PUT` reached the tier (#276), so under the default
  `memory.server.derived.on-source-retired=off` a section, arc or global summary kept a memory
  removed by `DELETE /{type}/{id}` or by a scoped forget. Measured before and after
  (`benchmark-results/2026-11-08-removal-reaches-tier`, E127).
  - `Memory.consolidation` now registers the tier it builds with the facade (held weakly), and
    `Memory.invalidate` (every overload, which `DELETE` and the MCP `memory_delete` tool call) and
    `Memory.forgetApply` hand the ids they retired to every tier of the segment through
    `Consolidation.onSourcesRetired`, after the retirement and holding no store or session lock,
    under every policy value. The tier drops a pending one and re-derives the sections, arcs and
    global that condensed one; the replaced versions close (SUPERSEDED, or SOURCE_RETIRED when
    nothing is left) and are not deleted. memory-server's tiers are built this way, so no server
    route changed.
  - Trunks are not covered, as measured (E127 part B): under `off` a trunk keeps a deleted or
    forgotten claim, and `POST /trunks` narrates it again, because compaction reads closed claims
    as history. No option met the frozen rule. Retiring the trunks that cite a removed claim reached
    leak 0 but failed the rule's string check and is undone by the next rebuild unless compaction
    skips removed claims. `RemovalReachesTierHttpTest.aDeletedClaimStaysInItsTrunkAndARebuildNarratesItAgain`
    pinned the limitation until trunks were made forget-safe (the entry above, E128).
    `ClaimTrunk.retireCiting`, `ClaimTrunk.removed` and a public `MemoryStore.currentDerivedOf`
    were added for the measurement; production now calls them through `ClaimTrunk.rederiveCiting`.
  - Cost: one summariser call per summary re-derived, eagerly on the removal: 62 per LongMemEval-S
    cell and 109 / 118 per LoCoMo-10 cell in E127, where there were 0 before.
  - `RemovalReachesTierTest` (facade: delete and forget under each of the three policies, a deleted
    pending source, erasure) and `RemovalReachesTierHttpTest` (server: `DELETE`, forget, a trunk,
    erasure through the route).
- Segment erasure reaches the CANTOR model receipts (#331). A receipt keeps the exact request sent
  to the model and its reply: for an admission the document's text and `docId`, for an answer the
  question and the stored values offered as evidence. The receipts directory
  (`memory.server.cantor.receipts`) is outside the data directory, so an erasure left them on disk.
  - `RecordedCantorModel` records the admission and answering paths' calls under
    `<receipts>/segments/<sha256 of the segment key>/<call identity>`; they used to sit directly
    under `<receipts>/`, shared by every segment that sent the same request. Receipts already
    written in the old layout are deleted on the first start after the upgrade (see the follow-up
    entry above).
  - The erasure route deletes the segment's receipts in the same exclusive section, after the
    guarded session is erased (`CantorModel.erase`): the segment's directory is renamed atomically
    to a tombstone, the parent is forced to the device, the tombstone is deleted and the parent is
    forced again. A tombstone left by a crash is deleted by the next erasure or the next start. A
    request still in flight over the erased session is refused before it records anything. The
    response gains `cantorReceiptsErased`.
  - `GuardedMemorySession` gains `scope()` and `isErased()`; `CantorModel` gains default
    `complete(GuardedMemorySession, String, Map)` and `erase(MemoryScope)`.
  - `CantorReceiptsErasureTest` (two subjects write and answer through the recorded model, one is
    erased, the receipts directory is scanned byte by byte),
    `RecordedCantorModelTest.erasureDeletesOneSegmentsReceiptsAndAnErasedSessionRecordsNothing`.
- Segment erasure reaches the consolidation tiers and the guarded and structured sessions (#309).
  - `Memory.erase` runs inside every consolidation tier of the segment (`Consolidation.erase`): no
    summary is derived while it runs, and afterwards the tier is empty (pending sources and
    sections, arc ids, global id, counters), so a later summary names only records written after
    the erasure. The summaries themselves, every version, were already deleted with the segment.
  - The erasure route erases the guarded and structured sessions first, inside the same exclusive
    section of the segment: the open session is fenced (`GuardedMemorySession.erase`,
    `StructuredMemorySession.erase`; a call on a fenced instance is refused), the subject's scope
    header or policy snapshot and its operations are deleted (`GuardedJournal.erase`), and
    `structured.log` is rewritten without them (`GuardedSessions.erase`, `StructuredSessions.erase`),
    so their bytes leave the file. The response gains `structuredEntriesErased`.
  - `FileDocumentStore.compact` forces the new log to the device before it replaces the old one
    when the store syncs every write.
  - Both rows of the coverage table in `docs/rest-api.md` move to covered. Still open: the
    long-term store's own file log keeps erased values' bytes until it is compacted (#317, read at
    source).
  - `RemovalReachesTierTest.anErasedSegmentLeavesNoSummaryOfAnyVersionAndTheTierNamesNoErasedId`,
    `RemovalReachesTierHttpTest`, `StructuredSessionsErasureTest`.
- Journal reads list the lines that name no stored memory (#307). `Memory.journal`, `GET
  /api/v1/journal` and `memory log` listed only lines about memories the caller could read, so a
  discarded staged memory's `RETIRED` line, a `TASK_SETTLED` line and the proposal and forget lines
  were in the journal file and in no supported read.
  - The rule ([agent-isolation.md](docs/agent-isolation.md#the-journal)): a line about a stored
    memory is visible when the caller may read that memory, as before; a line naming no stored
    memory is visible to every principal that may act for the segment, except that under agent
    privacy an agent sees only the lines it produced. An excluded agent sees nothing of such a line.
  - `AdmissionJournal.Entry` gains an `agent` component, written as an `agent` key on the line when
    present: the agent component of the scope the memory, staged memory or task was written under.
    The line format stays v1 (an added key). Lines written before carry none.
  - The projection's `log.md` keeps the same lines a journal read returns.
  - `JournalVisibilityTest` (facade, the conformance table), `JournalVisibilityHttpTest` and
    `TaskCommandTest.logListsAFailedTasksLinesToTheUserAndItsAgentOnly`.
- Segment erasure reaches working memory (#300). `Memory.erase` removed only long-term records,
  their indexes, the review queue and the journal, so a live session's turns and staged memories,
  and an open task's notes, survived the erasure and could still be promoted.
  - `Memory.erase` checks the caller, then removes every session of the segment, live or expired, and the
    records of settled tasks (`WorkingMemorySessions.erase`), and the dreaming proposals kept for it, then erases the
    long-term tier as before. An open task's handle settles `NOT_LIVE` afterwards and writes
    nothing.
  - Erased staged memories get no journal line: an erasure leaves only its content-free `EXCISED`
    line, and a `RETIRED` line carries the claim's subject and predicate. They are counted
    (`Discards.stagedErased`, `sessionStagedErased` on `/api/v1/config`) and announced to the
    session listener with the new `WorkingMemoryListener.Discard.ERASED`.
  - `docs/rest-api.md` lists every per-segment store and whether erasure reaches it. Not reached:
    construction records, dreaming cadence counters and attachments (no memory content), and, not
    done yet (#309), memory-server's consolidation tiers and the guarded and structured sessions.
  - The erasure runs inside #305's `exclusive(segment)`, so no session call of the segment
    interleaves with it, and a settled task's status record goes too.
  - `MemoryErasureCoverageTest` (facade) and `ErasureEndpointTest.anErasureRemovesTheSegmentsOpenTasksAndCountsTheirStagedNotes`.
- Concurrent writers on one working-memory session no longer erase each other's writes (#305).
  Every read-modify-write in `WorkingMemorySessions` (append, stage, promote, `replaceMessages`,
  save, delete, `moveStaged`, compaction, extraction, expiry) read the session and wrote it back
  with no lock, so a turn, a staged memory, a budget or a consumed mark another writer added in
  between was lost with no journal line, event or count.
  - Every read-modify-write now runs through one helper, `WorkingMemorySessions.serialized`, which
    holds a lock striped by session key (64 stripes) for the read and the write. The private write
    and remove paths refuse to run without it, so a new method cannot skip it. Striped in-process
    locks were chosen over compare-and-set on a session version because the `DocumentStore`
    interface has no conditional put; adding one would change every store implementation.
  - Listener calls are held back until the thread holds no session lock, so dreaming's turn
    trigger, which reads other sessions, never runs inside one. `get` never waits for a lock: an
    expired session another thread holds is reported absent and left for that writer, the next read
    or the sweep to remove.
  - Promotion holds the session's lock across admission, so the staging area it clears is exactly
    the one it admitted; a candidate staged meanwhile waits. Compaction and extraction call their
    model outside the lock and commit only what is still current: compaction folds nothing if the
    summarized turns or the summary changed meanwhile, and extraction marks consumed exactly the
    messages it was offered.
  - New `WorkingMemorySessions.update(scope, now, change)` changes one session in one step. The
    server's per-session budget save uses it instead of read-then-`save`; so does a task's child
    list. `Memory.promote` runs its isolation checks and the promotion as one step, so a memory
    staged after the checks cannot be promoted without them.
  - A task scope's settle commits under its session's lock, and its parent's when it merges, so a
    note staged concurrently is either settled with the task or refused because the task is gone.
    This is the session half of #292's optional item 5; the compare-and-set over the recalled
    long-term context is still not built.
  - Every session call also holds its segment's read lock, and `Memory.erase` runs under the
    segment's write lock (`WorkingMemorySessions.exclusive`), so a promotion either finishes before
    an erasure (which then removes what it wrote) or starts after it. `EraseVersusPromoteTest`: 27
    of 100 erasures interleaved with a promotion before (leaving, e.g., 22 of 30 promoted memories
    standing after the erasure), 0 of 100 after.
  - Not covered: two processes writing one file store, or two `WorkingMemorySessions` over one store
    in one process. The embedded CLI's store lock (#199) keeps a second CLI process out of a file
    store.
  - `SessionWriteRaceTest` runs every read-modify-write concurrently against fresh sessions: 200 of
    200 iterations lost a write before, 0 of 200 after. `TaskSettleCommitTest`: 100 of 100 settles
    miscounted their notes without the commit lock, 0 of 100 with it.
- Turns that arrive through LangChain4j's `ChatMemoryStore` count toward dreaming's every-N-turns
  trigger (#306). `replaceMessages` did not notify `WorkingMemoryListener.messageAppended`, so with
  LangChain4j the turn-triggered dream never fired. It now announces each message that matches none
  of the stored ones, in order, once; a message still in the window when the window is saved again
  is not announced again. `TurnCadenceParityTest` (memory-server) drives turns through REST, MCP,
  the facade, both adapters (the Spring AI advisor, the LangChain4j listener and store), task notes
  over three surfaces and the CLI, and asserts the trigger fires once per new turn; the LangChain4j
  store case fired 0 times for 3 turns before.
- A staged memory no longer leaves working memory unobserved (#294). An expired session's staged
  candidates vanished with no journal line, no listener event and no count, because the document
  store's TTL hid the session before anything read it; a clear and a whole-session save dropped
  them the same way.
  - `WorkingMemorySessions` owns expiry: sessions are written without a store TTL, and an expired
    session is removed when a read finds it or when `expireIdle` sweeps a segment (or the whole
    store). Every path that drops a staged memory unpromoted (expiry, `delete`, a `save` whose
    staging area no longer holds it) writes one `RETIRED` journal line per candidate naming the
    session and why, calls `WorkingMemoryListener.stagedDiscarded` with `EXPIRED`, `CLEARED` or
    `OVERWRITTEN`, and moves a counter (`discards()`). Promotion is unchanged: admission journals
    each candidate.
  - `WorkingMemorySessions.delete` takes the clock (`delete(scope, now)`).
  - `Memory.expireSessions` (per segment, as the caller, or store-wide) and `Memory.sessionDiscards`;
    the facade forwards `stagedDiscarded` to the configured session listener.
  - `/api/v1/config` reports `sessionsExpired`, `sessionStagedExpired`, `sessionStagedCleared` and
    `sessionStagedOverwritten`; `POST /api/v1/memories/maintenance` also removes the segment's
    expired sessions and reports `sessions.expired` and `sessions.stagedDiscarded`.
  - An expired session now stays stored until it is read or swept, where the store's TTL used to
    hide it at once (and `FileDocumentStore` compaction dropped it).
  - Sessions an earlier build wrote with a store TTL are migrated (#294 follow-up, owner decision
    2026-11-08). The first time a `WorkingMemorySessions` opens a session store, it re-saves every
    live session's stored value unchanged without a TTL, so the store no longer hides it and its
    expiry is reported like any other. A marker entry (`wm-migration` + U+001F + `no-store-ttl`,
    outside the session key space) makes the pass run once per store; `storeTtlSessionsResaved()`
    counts what it re-saved, and a non-zero count is logged at INFO. The `DocumentStore` interface
    cannot report whether an entry carries a TTL, so every live session is re-saved, which is
    correct with or without one. A session whose store TTL had already lapsed before the upgrade is
    hidden by the store's `get` and `keysWithPrefix` and cannot be recovered or reported this way.
- Staged memories survive a LangChain4j history-window slide (#294 follow-up, owner decision
  2026-11-08). `MemoryChatMemoryStore.updateMessages`, which LangChain4j calls with the whole
  window after every message, replaced the whole session, so each slide dropped every staged
  candidate (journalled `OVERWRITTEN` since #294, but still lost) along with the summary and the
  session data.
  - New `WorkingMemorySessions.replaceMessages(scope, messages, now)` replaces the transcript only
    and keeps the staging area, summary, data, budget and lifetime; the LangChain4j store uses it.
    Staged memories now leave working memory only through promotion, a clear or expiry.
  - A message equal in role and content to a stored one keeps its stored timestamp and its
    consumed-by-extraction mark (matched one for one, in order), so a turn still in the window is
    not extracted and staged a second time.
  - New `WorkingMemory.withMessages(List)`.
  - `save` stays the explicit whole-session replace (bulk import, replication) and still reports
    `OVERWRITTEN`. The Spring AI adapter has no whole-session save (it only appends), and the
    server's budget save writes back the session it has just read, so neither dropped staged
    memories; a test now pins the Spring AI case.
- Corrections reach the consolidation tier (#276, ledger C10 of #284). A stored record was offered
  to the tier only when its admission decision was `Admitted`, so a correction (`Contradicts`), a
  near duplicate and an update (`PUT`) never reached it, and a summary that had condensed the
  superseded reading kept serving it after the store had moved on. Measured before and after on
  LongMemEval-S knowledge-update and MemoryAgentBench conflict resolution
  (`benchmark-results/2026-11-08-c10-stale-tier`, E126).
  - `Consolidation.onAdmission` is now the one place that decides what reaches the tier; the
    server's single-store, fact and update paths all call it. A `Contradicts` decision first
    retires the reading it superseded from the tier, then offers the correction. `NearDuplicate`
    candidates are offered, since they are written under their own id. A claim admission writes as
    history (true from before the reading it contradicts) is not offered, and neither are
    `ContradictsUntrusted` and `SupersessionDenied`, which leave the incumbent current.
  - `Consolidation.onSourcesRetired` drops a retired source that is still pending, re-derives each
    section that condensed one from its sources that are still current, re-derives each arc over a
    re-derived section, and refreshes the global. The replaced summaries close under a SUPERSEDED
    claim naming their replacement, or under SOURCE_RETIRED when no source is left; nothing is
    deleted. A correction of a condensed claim costs one summariser call for the section, one per
    arc over it and one for the global.
  - It composes with the derived-source policy (#267, `memory.server.derived.on-source-retired`),
    which reacts first, inside the admission. Under `off` (the default) the tier's re-derivation is
    the only reaction. Under `retire-exclusive` a summary the store already closed is dropped, not
    closed again. Under `flag` the summary the store marked `staleSource` is the one the tier
    replaces; the mark and its review item stay on the closed version.
  - A tier rebuilt after a restart (#228) counts only current records, so neither a superseded
    source nor a replaced summary comes back.
  - `DELETE` and scoped forget were not covered here; they reach the tier as of the entry above
    (#267).
- A segment's consolidation tier no longer condenses its first record twice. The server builds the
  tier on the first record offered to it; the rebuild from the store (#228) already found that
  record pending, and the offer added it again, so the first section summarised one record twice.
  An offer of an id that is already pending is now ignored. Found in #276's e2e run.
- `memory --server` names the embedded store's policy variables (`MEMORY_ADMISSION_*`,
  `MEMORY_ISOLATION_*`) on stderr when they are set, instead of ignoring them silently: against a
  server they configure nothing, since the server applies its own policy (#242). They are not
  refused, because memory-server reads the same names and a shell that runs both is normal.
- Dreaming's schedule survives a restart (#230, owner decision). The next due instant was set to
  now plus the period at every start, so a store restarted more often than its period never dreamed
  on schedule (`PT24H` with a daily deploy never fired).
  - The instant is now kept in the store, under its own key (`dreaming:schedule:next-due`), written
    when it changes and read when the cadence starts. A kept instant later than one period from
    now (left by a longer period) is brought forward to now plus the current period.
  - The every-N turn and admission counts stay per process: a restart starts them again, which
    delays the next run by at most N-1 events. `docs/dreaming.md` says so.
  - `/api/v1/config` adds `dreaming.countersSince` (which dreaming keys count since start) and
    `dreaming.nextDue`.
  - Tests: `MemoryDreamingRestartTest` (memory-facade) and `DreamingTriggersHttpTest`.
- A consolidation tier rebuilt after a restart picks up where the last one stopped (#228, owner
  decision option 2). The tier's progress (its pending sources and sections, its arcs and the
  current global) was held only in memory. A rebuilt tier therefore derived a second current
  global summary beside the old one, never summarised the sources pending at shutdown, and never
  put the pending sections into an arc. The tier now rebuilds this progress from the store when
  it is built, using the derivation trail:
  - the current `summary.global`;
  - every `summary.arc`;
  - each section no arc names;
  - each other record no section names.
  `Consolidation.Backend` gains an abstract `records()`, implemented by `Consolidation.over` and
  `Memory.consolidation` (which leaves out `forge.*` records, as the server never offers them).
  On a store that held memories before consolidation was switched on, those memories are now
  pending sources too. Only reached with `memory.server.consolidation.enabled=true`.
  `ConsolidationTest` (memory-core).
- A read-only attachment made on memory-server survives a restart on the same data directory
  (#222, the issue's option 1). Attachments lived only in memory, so a restart silently widened a
  read-only attachment and the principal could write again, against the documented rule that one
  cannot be widened. With `memory.server.data-dir` set, the server keeps them in
  `attachments.log` there, written before `POST /api/v1/attachments` answers and replayed at start;
  without a data directory they last as long as the process. `/api/v1/config` reports
  `attachmentsPersisted`, and `recovery.attachments.tornBytesDropped` for the log. In the library,
  `Attachments(DocumentStore)`, `SecuredMemoryStore`'s five-argument constructor and
  `Memory.Builder.attachmentStore` carry the store; `persistentIn` does not set one, so
  memory-mcp-server keeps re-applying `--read-only` at every start, as before.
  `AttachmentRestartHttpTest`, `AttachmentsPersistenceTest`, and the e2e scenario
  `16-restart-keeps-read-only-attachment.yaml`.
- A consolidation tier rebuilt after a restart no longer reuses summary ids and overwrites the
  summaries stored under them (#227). Each tier numbered its sections and arcs from 1, and tiers
  are built lazily per segment, so after a restart the first section was `sum-s1` again and its
  admission replaced the stored `sum-s1`, text and `derivedFrom` trail included. The counters now
  skip every id the store already holds; existing ids are unchanged. Only reached with
  `memory.server.consolidation.enabled=true`. `ConsolidationTest` (memory-core).
- memory-mcp-server serves what it persisted under `--data-dir` after a restart (#217).
  `McpMemoryServerMain.open` now calls `Memory.reindexAll()` when a data directory is given, as
  memory-server, the CLI and Spring AI already did. Before, the logs replayed the records but no
  index was rebuilt: `memory_search` answered "No memories found." and storing a restored memory
  again admitted a duplicate, because exact-duplicate and contradiction detection had nothing to
  look up. The `Memory.Builder.persistentIn` javadoc, which said the indexes were rebuilt at
  startup, now says the caller rebuilds them. `PersistedRestartTest` (memory-mcp-server).
- An admission journal left with a torn final line by a crash mid-write no longer reads as empty
  and restarts every sequence at 0 (#234). `AdmissionJournal.toFile` cuts an unterminated final
  line when it opens, forcing the cut to the device before appending, so the next line is not
  glued onto it; `read()` ignores a line another writer has not finished and still throws on a
  committed line that does not parse. Before, `read()` threw on the torn line, `quiet()` (which
  the server and the CLI use) turned that into "no journal", no scope's sequence was restored,
  and `/api/v1/audit/journal`, `/api/v1/journal` and history read empty for the whole file. Each
  repair is logged at WARNING; `AdmissionJournal.tornBytesDropped()` and
  `MemoryStore.journalTornBytesDropped()` report it, and `/api/v1/config` reports
  `recovery.journal.tornBytesDropped` when a journal is configured. `JournalCompletenessTest` cuts
  the last line at every byte offset.
- A document log (`memories.log`, `sessions.log`) left with a torn final record by a crash
  mid-append is cut back to its last complete record when it is opened, and the cut is forced to
  the device before anything is appended (#229). Before, replay skipped the torn bytes and the
  writer appended after them, so the next record was glued onto the tear: with one record after
  it that write was lost silently, and with two the next open refused the log (`document log
  corrupt at record N`), so memory-server, the CLI and the MCP server could not open their data
  directory. Only a newline commits a record, so an unterminated tail is torn even when its fields
  parse. Each repair is logged at WARNING with the bytes dropped, `FileDocumentStore.tornBytesDropped()`
  and `Memory.tornBytesDropped()` report it, and `/api/v1/config` reports
  `recovery.memories.tornBytesDropped` and `recovery.sessions.tornBytesDropped` (0 when the log
  was intact). `FileDocumentStoreTest` cuts the last record at every byte offset, including inside
  multi-byte characters.
- The CLI's embedded store no longer re-embeds the caller's segment on every `remember`, `recall`
  and `update` (#199). Its vector index is persisted under `<store>/vectors`: a vectors collection
  opened through `VectorCollectionIndex.persistentIn`, the index memory-server uses with a data
  directory, bound to the embedder's recipe (#34). Reopening embeds nothing; an embedder with
  another recipe is refused before its model loads, with the way to rebuild (remove `vectors/`).
  A store written before this has no `vectors/`; the first command that searches or remembers
  embeds the caller's segment once and says so on stderr.
  - The embedder is opened on first use, and `EmbedderSource` declares the identity its embedder
    will report, so `get`, `list`, `history`, `log`, `blame` and `retract` never load the model;
    the dimension comes from the collection's recorded recipe
    (`VectorCollectionIndex.recordedRecipe`, read without opening it).
  - `remember`, `recall`, `update` and `retract` hold an operating-system lock on
    `<store>/writer.lock`; a second writer is refused, having done nothing, with a new exit code,
    7 (`BUSY`, "the store is locked by another writer"), so a script can tell "busy, retry" from a
    failure (owner decision on #272). The enum, the help footer, `docs/cli/schema.json` and the
    reference's exit-code table are checked against each other by `SchemaDriftTest`. Reads take no
    lock. This is not a multi-writer design.
  - The lexical (BM25) index is still rebuilt in memory on open. Measured here (i7-9750H, load
    average about 100, so planning numbers only): 46–57 ms for 1,000 records of 25 words and about
    250 ms for 10,000, against roughly 0.6 s of model load; cheap enough to keep rebuilding.
  - Planning numbers, not a benchmark (i7-9750H, installed launcher, real embedder, load average
    30–58 from other work on the machine): at 1,000 memories `recall` took 7.2–8.0 s (380 s on
    main, one run) and `remember` 9.7–10.7 s; `get` 2.2–2.4 s (3.5–5.2 s on main). The one-time
    migration of a 1,000-memory store took 303 s.
  - `config` reports `vectors`: the index directory and its recorded model, dimension and recipe.
- `MemoryStore.reindex` fills an empty text index for records the vector index already holds
  (#199). It used to index text only for records missing from the vector index, so after a restart
  with a persistent vector index (memory-server with `memory.server.index=vectors` and a data
  directory) the BM25 index stayed empty and hybrid recall was semantic-only.
- Derived records no longer have to stay current after their sources are retired (#267). A summary,
  section, arc, global, compaction summary or trunk whose `derivedFrom` names a source that is
  forgotten, retracted, superseded, contradicted, corrected or erased now follows the store's
  derived-source policy: `MemoryStore.derivedSourcePolicy`, `memory.server.derived.on-source-retired`
  (`MEMORY_DERIVED_ON_SOURCE_RETIRED`), reported as `derivedOnSourceRetired` and `derivedCascade` on
  `/api/v1/config`.
  - `off` (the default, and today's behaviour): nothing happens.
  - `flag`: the derived record stays current and is marked `staleSource` with the retired source
    (`Derivation.STALE_SOURCE_KEY`). It writes a `STALE_SOURCE` journal line (a new
    `AdmissionJournal.Outcome`), and one `STALE_SOURCE` review item is raised per record (a new
    `ReviewItem.Kind`). Accepting or keeping the item clears the mark; dismissing it retires the
    record. Records derived from a flagged record are flagged in turn.
  - `retire-exclusive`: a derived record whose sources are all retired is retired with
    `InvalidationReason.SOURCE_RETIRED`, a new reason. The retirement passes the same check
    supersession, forget and compaction use, under `CONSOLIDATION`; a refusal is journalled and the
    record is flagged instead. Its open review item is closed. A record with live sources left is
    flagged. Retirement climbs: an arc built only from retired sections is retired too.
  - Expiry and authored staleness do not trigger it, because a consolidation exists to outlive the
    episodes it condensed. A re-key does not either, and neither do the sources compaction folds
    into the summary it writes.
  - Dependants are found through a source-to-derived index, which is rebuilt with the other lookups
    on `reindex`, not by a scan.
  - **Erasure:** `MemoryStore.forget(scope, id)` (deletion outright) now deletes every record
    derived from the deleted one, transitively and in every state, under every policy. Each
    deletion writes an `EXCISED` line naming the record it was derived from. Segment erasure
    already covered derived records, since they live in their sources' segment.
  - A forget's dry run lists the derived records the apply would flag or retire
    (`ForgetPreview.derived`), and the certificate names those it did (`ForgetCertificate.derived`).
    The previous constructors remain.
  - The default stays `off`. #267's rule moves the default only if the exclusive leak rate falls
    to 0 **and** knowledge-update accuracy is not down; the accuracy arm needs a reader run and was
    not run. Measured, no spend: `benchmark-results/2026-11-07-derived-leak` (protocol committed
    before the run; verbatim summariser, hashing embedder). Under every policy a current derived
    record still carried each forgotten answer (LongMemEval-S 16 of 16, LoCoMo-10 48 of 48). No
    leaking derived record was exclusive, so `retire-exclusive` retired nothing, and the exclusive
    criterion has no data. `flag` marked 69-109 records per cell.
- Compaction no longer retires records past the write policy, the trust gate or a pin (#268).
  `Compaction.deduplicate` and `consolidateOlderThan` retired through `MemoryStore.invalidate`,
  which checks neither, so `may-supersede` without `CONSOLIDATION` stopped a supersession and a
  scoped forget but not a compaction pass.
  - Both passes act under `CONSOLIDATION` and first pass `MemoryStore.compactionRefusal`, which
    makes the retirement check supersession and `requireMayForget` make (now one method,
    `retirementRefusal`, used by all three); consolidation, which also writes a summary, needs
    `may-admit` too. A refused pass retires nothing, calls no summarizer and journals one REFUSED
    `(compaction)` line.
  - Each retirement goes through `MemoryStore.retireByCompaction`: a record whose trust is above
    the survivor's (dedup) or the summary's ceiling (consolidation; the weakest source, as
    `Consolidation` computes it) is kept by admission's trust gate (`trustAllowsRetiring`, also
    used by admission), and a pinned record is kept (`LifecycleMaintenance.isPinned`). Each kept
    record is a REFUSED journal line naming the replacement.
  - A consolidated summary now derives only from the records it retires, and carries their trust
    ceiling and `authority=CONSOLIDATION`.
  - `CompactionStats` gains `refusedByPolicy`, `keptPinned` and `keptByTrust`; the four-argument
    constructor remains. `POST /api/v1/memories/maintenance` reports the three, and
    `/api/v1/config` reports the gates as `compaction`.
  - Not built: the issue's optional protected-incumbent authorities (item 4), which its rule
    builds only if the poisoning sweep still shows a share above 0 after items 1-3. That sweep was
    not run here. No benchmark exercises authorship or trust, so none was run for this fix.
- A policy property set beside a deployment profile is no longer discarded silently (#245, owner
  decision option B). The profile still wins; each of the twelve admission, isolation,
  validation, events and review properties whose value differs from the profile's is named in a
  WARN at start and in `profile.overridden` on `/api/v1/config` (empty when none).
- A request field the server does not apply is refused or named, never silently dropped (#244,
  owner decision option C). `POST /api/v1/admin/erasure`, `/api/v1/audit/verify` and
  `/api/v1/events` refuse an unknown field with a 400 naming it (the forget routes do since #231).
  `POST /api/v1/memories` (and `PUT`) and `/api/v1/memories/search` keep accepting unknown fields
  for the reference harnesses, and name each one, plus each bound-but-ignored search field
  (`mode`, `textWeight`, `vectorWeight`, `includeHierarchicalContext`, `includeRaptorLeaves`,
  `includeRaptorSummaries`, `raptorWeight`, `globalContextMode`, `globalContextMaxLeaves`,
  `enableReranking`), in a `Memory-Ignored-Fields` response header and in the message. Before,
  these were dropped or reported only in a log line printed once per process.
- The workbench's `application.yml` no longer ships keys nothing reads (#243):
  `memory.working-memory.ttl`, `memory.index.*`, `memory.security.*` (whose comment told users to
  set `MEMORY_SECURITY_ENABLED=true` for the hierarchy scenarios, which changed nothing),
  `spring.ai.mcp.server.*` (no MCP server starter on the classpath) and `management.*` (no
  actuator). `WorkbenchYamlKeysTest` fails on any shipped key without a consumer.
- `/api/v1/config` reports `consolidationSummarizerRoute`, where the summarizer consolidation calls
  runs (#241). With consolidation on and the summarizer stage off, consolidation builds its own
  summarizer from `memory.server.summarizer.model`, possibly a hosted one, while `/config` said
  only `summarizerRoute=... (off)`.
- `/api/v1/config` reports `embedderWorkers` as the pool size the server opens (#240). With the
  default `memory.server.embedder-workers=0` ("auto": a third of the cores, at least one) it
  reported `0`, a size no pool ever had, and results recorded that beside their numbers.
- `memory.server.sessions.auto-compact=true` without a summarizer stops the server at start,
  naming both settings (#239). It started, promoted turns on an over-budget append and never
  folded them, while `/api/v1/config` reported `sessionAutoCompact=true`, the value the
  long-session arms gate on.
- `memory.facts.fail-on-error` applies to the local fact extractor, the default route, as it did
  to the hosted one (#238). The local extractor swallowed every failed call and returned no facts,
  so with the setting on a store whose extraction failed still answered 201 and stored the whole
  text.
- The memory tools (MCP, `POST /api/v1/memories/tools/{name}`) refuse what they cannot apply
  (#237): an argument a tool does not declare (e.g. `namespace`, whose tenant is fixed when the
  catalog is built), a `memoryType` the type registry does not know (stored before), a `role`
  other than user, assistant, system or tool (recorded as the user before), and a `limit` that is
  not an integer (replaced by 5 before). Each answers "Cannot do that: ..." naming the argument.
- The `memory_search` tool narrows by `memoryType` during retrieval and applies the type's
  `retrieveNum`, as `POST /api/v1/memories/search` does (#236). It recalled `limit` records of
  every type and then dropped the other types, so a typed search usually answered "No memories
  found." when the type was outranked, and a type's `retrieveNum` bound REST searches only.
- `PUT /api/v1/memories/{type}/{id}` refuses, with a 400 naming them, the fields an update does
  not apply (#235): `singleValued`, `subject`, `predicate`, `object`, `validFrom`, `occurredAt`,
  `source` and `sessionId`. Create refused `singleValued` (#193) but update accepted all eight and
  answered 200 while the new version kept the old claim key, valid time, trust and session.
- Agent privacy holds on the claim graph's derived routes (#233). Under
  `memory.server.isolation.agent-private`, `POST /api/v1/memories/trunks` compacted every agent's
  claims into trunks written under the user's scope, which every agent reads, so one agent's
  private claim reached the others through a trunk; trunks are now compacted from claims no agent
  owns. `POST /api/v1/memories/walk` ignored the body's `agentId`; a walk naming an agent now
  follows only claims that agent may read. `ClaimTrunk.compact` and `ClaimGraph.assemble` gain an
  overload taking the records to include.
- `memory.server.isolation.require-session` can be satisfied (#232). `POST /api/v1/memories` and
  the `memory_store` tool wrote `sessionId` into metadata only, while the policy reads the scope,
  so with the setting on every store was refused. A store naming `sessionId` is now written under
  that session's scope; searches naming no session still find it.
- `POST /api/v1/memories/forget/preview` and `/apply` refuse a field they do not read with a 400
  naming it and the fields they take (#231). A misnamed narrowing field (`memoryType`, where this
  route names the type `type`) was dropped and the preview matched every type, and a misnamed
  `ids` on apply retired the whole preview.
- A claim stated on `POST /api/v1/memories` (`subject`, `predicate`, #128) is keyed as fact
  extraction keys its own output (#193): the subject by `ClaimSubject.key` (trimmed, lowercased,
  whitespace to hyphens; the rule `LlmFactExtractor` applied, moved to memory-api so every writer
  shares one function) and the predicate by the server's `PredicateResolver` bean. The keys were
  stored as written, so "Jordan"/"Employer" from a client and "jordan"/"employer" from extraction
  were two claims and neither superseded the other. The command line's embedded backend keys a
  `remember --subject/--predicate` the same way, through the store's own resolver
  (`MemoryStore.predicateSchema()`, new). A `singleValued` field, which was accepted and ignored,
  is now a 400: cardinality is declared once in the predicate vocabulary and admission reads
  nothing else.
- `POST /api/v1/events` keys its `subject` with `ClaimSubject.key` and a literal `predicate` with
  the same `PredicateResolver` (#193), so an event naming "Payments Service"/"Owner" closes the
  claim stored as `payments-service`/`owner`; it compared them as written and matched nothing. A
  pattern (containing `*`) is matched as written against the keyed predicates, so it must be
  written in keyed form (`deployed-*`).
- The server's default `vectors` index recalls what the exact scan recalls (#200). The binding
  passed the vectors engine's score through, and for its COSINE metric that score is
  `(1 + cos) / 2` (vectors-core `SimilarityFunction.COSINE`), while every threshold above the index
  SPI is on the cosine scale. Ranking was unchanged, which is why the recall@10 comparison behind
  E86 could not see it, but at the default similarity floor of 0 every orthogonal or opposed memory
  (0.5 and 0 on that scale) became a semantic candidate on this route and was dropped by `brute`,
  and the 0.90 near-duplicate bound meant cosine 0.80. `VectorCollectionIndex.search` now scores
  each hit as the cosine of the query and the hit's stored vector, computed as
  `BruteForceVectorIndex` computes it, and breaks ties on identifier as `brute` does, widening the
  fetch when a tie straddles k. It never returned more than k; the extra results were within k.
  Measured here before the fix: the CLI parity suite recalled 4 memories remote and 2 embedded for
  one query; `IndexRouteParityTest` found differing sets with the one-hot stub, memory-cli's
  bag-of-words stub and all-MiniLM-L6-v2; e2e scenario 15 recalled an unrelated memory over HTTP.
  Server results measured on `vectors` since E86 used the wider candidate set and the looser
  near-duplicate bound. `VectorIndexContract` now pins the score scale and the tie-break for every
  index, `IndexRouteParityTest` runs one fixture through every value `memory.server.index` accepts
  (`MemoryServerConfig.INDEXES`), `CliParityTest` runs on the server's default index instead of
  pinning `brute`, and the e2e runner gains an `atMost` expectation.
- `PUT /api/v1/memories/{type}/{id}` answers with a record that exists (#128). A write the scope's
  policy refused was a 200 carrying the replacement that was never written; it is now a 403 with
  the reason, as a refused store is. An update whose text was unchanged, or already stored, answered
  with a fresh replacement id that resolved to nothing; it now answers with the existing record.
- `./gradlew javadoc` failed on main in memory-api (`VerticalTypes`: unresolved link to
  `PredicateVocabulary#fromTsv`), memory-core (`MemoryStore.verify`: `@param` named a parameter
  that does not exist) and the workbench (javadoc cannot see Lombok's generated builders). CI's
  build job, named for javadoc, ran only `./gradlew build`, which does not include it. CI now runs
  `build javadoc`. The two library modules are fixed. The workbench, a demo application, skips
  javadoc, with the reason in its build file.
- `GET`, `PUT` and `DELETE /api/v1/memories/{type}/{id}` act as the user the request names and
  read only that user's segment (#175). They looked the id up in every segment the server had seen
  and acted as the record's owner, so a caller that knew an id could read, supersede or retire a
  PRIVATE memory of another user or another tenant; access was evaluated only when `agentId` was
  given, and then as an agent of the owner. `GET` and `DELETE` now require a `userId` query
  parameter (missing is a 400) and take an optional `namespace` beside `agentId`; `PUT` uses the
  body's `userId`, `namespace` and `agentId`. Another user's or tenant's id is a 404, and a record
  in the user's segment the principal may not read is a 403. Clients that called these without a
  user must now pass one; `memory-bench/harness/false_functional_probe.py` passes the segment the
  journal recorded. The server's `SubjectDirectory`, which existed only for the cross-segment
  lookup, is removed. Recorded as a deviation from the reference in `PORTING.md`.
- Concurrent ends of one session could end it without its session-end dreaming run.
  `DreamCadence.endSession` let a call that lost the claim discard the session at once, before
  the claimant had read whether the session was live, so the claimant saw it gone and did not fire.
  Such calls now wait for the claimant. A deterministic test reproduces the old failure, which
  `concurrentEndsOfOneSessionFireOnce` had shown only intermittently.
- An invalidation event (#26) can no longer close a claim its caller could not have invalidated by
  hand. `SecuredMemoryStore.applyEvent` checked the segment and a read-only attachment but not the
  claims themselves, so an agent acting for a segment could close another owner's private claim, or
  one above its clearance, by naming its subject in an event, where `invalidate` refuses both. It
  now checks `Permission.WRITE` on every matching claim, and a refusal closes nothing (403 over
  `POST /api/v1/events`; it was a 500): an event retires every claim it bears on or none, under one
  write lock, through the new `MemoryStore.applyEvent(scope, event, appliedBy, guard)`. Each journal
  line now names who applied the event. The webhook takes an optional `agentId`, so an agent's
  read-only attachment and clearance hold on this path as on the memory endpoints.
- Workbench writes carry a write authority (`HUMAN`). The secured store refuses a write without one
  (#22), and the workbench's `MemoryRig.store` set none.
- Resolving a review item (#84) is judged by the segment's write policy (#22) like any other
  admission. `MemoryStore.resolve` took the resolver's authority and journalled it but never
  checked it, so an authority the scope does not let supersede could accept the very challenge the
  policy had queued. An authority that may not admit is now refused for every action, and one that
  may not supersede is refused ACCEPT_CANDIDATE on a conflict; the refusal is a REFUSED journal
  line, `ResolutionRefusedException` (an `IllegalStateException`) is thrown, the item stays open,
  and REST answers 403. `Memory.resolve` refuses a caller that does not act for the segment
  and a read-only attachment, as the working-memory write paths do (#157); the denial names the
  segment.
- Agent isolation (#83) holds on every path that takes a principal, not only the recalls, `get`,
  `history` and `since`. Under `agentPrivate` an agent principal could still verify, retire or
  supersede another agent's memory, write a memory naming another agent, close another agent's
  claims with an event, erase the segment, run dreaming over it, read or change another agent's
  working memory (including through the MCP `working_memory_*` tools, which read the session with
  no principal), promote another agent's staged memories, list and forget them through a scoped
  forget, list and resolve review items over them, and read their journal history. Each is now
  refused (or, for listings, filtered) with an `ACCESS_DENIED` journal line; grants stay read-only
  and never open working memory. `requireAgent`/`requireSession` now also hold on working-memory
  appends and on each memory a promotion admits. New: `Memory.session(Principal, MemoryScope)`; an
  optional `agentId` on every MCP memory tool and on `MemoryResources.list`/`read`; `agentId` on
  the REST `PUT` body and as a query parameter on `GET`/`DELETE /api/v1/memories/{type}/{id}`.
  `AgentIsolationConformanceTest` (memory-facade) enumerates the public principal-taking methods of
  `Memory` and `SecuredMemoryStore` by reflection and fails on one without a cell;
  `AgentIsolationToolConformanceTest` (memory-mcp) does the same for the tools. Paths listed in
  `docs/agent-isolation.md`.
- The `working_memory_add` and `working_memory_clear` tools now honour a read-only attachment and
  the caller's tenant and subject (#157). They called `Memory.append` and `Memory.clearSession`,
  which take no principal, so a read-only caller could append turns or discard a session. New
  `Memory.append(Principal, …)` and `Memory.clearSession(Principal, …)` make the same check
  `promote` makes, and the tools use them.
- `OkfValidator.validate(Path, LocalDate)` judges `stale_after` against a given date, and
  `OkfExportTest` pins it. The edge fixture's concept carries `stale_after: 2026-12-31`, and the
  validator read the wall clock, so the export-conformance test would have started failing on
  that date with no code change. `validate(Path)` still uses today's date (UTC).
- The Spring AI `ConversationCaptureAdvisor` writes turns through `WorkingMemorySessions.append`
  (#45). It assembled and saved the session itself, which skipped the `WorkingMemoryListener` a
  `Memory.Builder.sessionListener` installs, so a curation pipeline listening at the
  working-memory boundary never saw a captured turn. Both adapters' tests now assert the same
  boundary lines for the same exchange.
- `memory-langchain4j` works from LangChain4j's asynchronous and reactive AI Services (#42).
  LangChain4j 1.20.0 added `getMessagesAsync`/`updateMessagesAsync`/`deleteMessagesAsync` on
  `ChatMemoryStore` and `retrieveAsync` on `ContentRetriever`, with defaults that fail; an async AI
  Service using `MemoryChatMemoryStore` or `MemoryContentRetriever` failed with
  `UnsupportedFeatureException`. Both now implement them by running the blocking call on an
  explicit executor (a virtual thread per call by default; a constructor argument and
  `MemoryContentRetriever.Builder.executor` take another). The methods carry no `@Override`, so the
  adapter still compiles on 1.17.2. Source paths and lines in `PORTING.md`.
- `replicates.sh` records a replicate whose arm exited 0 but whose results carry failed questions
  as `damaged (N questions failed)`, not `ok` (the summary already kept it out of the mean; the
  manifest and the runner log said `ok`). Seen when the OpenAI account ran out of credits mid-arm.
- A store response carries the id that was written (#64). A near duplicate is written under its
  own id (the store keeps both; `AdmissionTest` documents why), but `POST /api/v1/memories`
  answered with the neighbour's record and "Memory created successfully", so a caller could not
  address, pin or erase the record it had just created, and an erasure keyed on the returned id
  would have erased the neighbour. The response now returns the written record with a message
  naming the neighbour and the similarity; an exact duplicate answers with the record that
  already holds the bytes and a message saying nothing was written (the status stays 201 on
  every path: clients treat the store as idempotent). One LongMemEval-S question
  stored 273 turns and got 253 distinct ids before this; the harness's `mapped_by_text` counter
  stays as the check that it is 273 now.
- A text longer than the embedder's token window is stored, not refused (#65). The in-process
  models refuse a sequence over their window (2,048 tokens for embeddinggemma) and the server
  relayed that as HTTP 400, so 188 of 122,407 LongMemEval user turns in one W1.2 replicate were
  never stored. `WindowedEmbedder` (memory-core) now wraps every embedder the facade is given:
  a refused text is split at whitespace until every piece embeds and the record's vector is the
  pieces' length-weighted mean at their norm; the full text is stored and indexed lexically. A
  refusal that is not about length still propagates. `/api/v1/config` reports `longTextPolicy`
  (`split-and-pool`), `longTextsSplit` and `longTextMaxPieces`, so an arm records how often the
  window was hit; the facade exposes the same through `Memory.longTexts()`.

### Changed
- Local models are the default; hosted models are an explicit opt-in (#201). Every model setting
  names its provider, under one rule (`ModelRef`, memory-inference) shared by every stage:
  `modeljars:<marker coordinate>` runs in-process, `openai:<id>` calls the hosted endpoint, and
  anything else, including a bare id such as `gpt-4o-mini-2024-07-18`, stops the server at startup
  with a message naming the setting and the prefix, whether or not the stage is on. **To opt into
  a hosted model, prefix it:** `MEMORY_FACTS_MODEL=openai:gpt-4o-mini-2024-07-18` (likewise
  `MEMORY_SUMMARIZER_MODEL`, `MEMORY_RERANK_MODEL`), with `OPENAI_API_KEY` set as before; the
  hosted model must still be a dated snapshot. Defaults:
  - facts: Qwen3.5 4B Q4_K_M
    (`modeljars:org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2`),
    measured in #134 S1 (`benchmark-results/2026-11-03-local-extraction-s1`).
  - rerank: MS MARCO MiniLM-L6
    (`modeljars:org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2`),
    measured in #134 S3 (`benchmark-results/2026-11-04-local-rerank-s3`).
  - summarizer: the same Qwen3.5 4B, unmeasured as a summarizer.

  Which stages run is unchanged: facts, rerank and the summarizer stay off. Their marker jars are
  `runtimeOnly` dependencies of memory-server; weights download on first use. `/api/v1/config`
  now reports `factsModel`, `rerankModel` and `summarizerModel` whether or not the stage is on (they
  were empty when off): a local model's coordinate, or a hosted model's vendor id without the
  prefix, as before. The `*Route` keys report `modeljars (off)` or `hosted (off)` for a stage that
  is off (they were empty). New keys: `factsEvidence`, `rerankEvidence`, `summarizerEvidence`
  (`measured <benchmark-results dir>`, `unmeasured`, or `operator-chosen`), `localMaxContextLength`
  and `localMaxContextLengthSource`, and `hostedClientsConstructed`, counted by the hosted clients'
  own constructors. Consolidation without a summarizer bean builds its summarizer from
  `memory.server.summarizer.model` under the same rule; `memory.server.consolidation.model`, which
  built a hosted summarizer by alias, is removed and refused if set. The server sets
  `-Dmodels.purejava.maxContextLength=8192` at startup when it is unset, before any model opens, and
  keeps an operator's value (models#357; remove when the runtime takes a per-model bound). The
  benchmark arms that measure the hosted extractor or summarizer name it with the prefix and
  require `factsRoute=hosted` / `summarizerRoute=hosted`; what they measure is unchanged, and
  `preflight.py` applies the dated-snapshot checks to hosted stages only. The workbench talks
  through its in-process model unless `WORKBENCH_CHAT_MODEL=openai:<id>` (with `OPENAI_API_KEY`);
  a key alone no longer selects the hosted tier, and the retired `OPENAI_CHAT_MODEL` is refused.
  memory-e2e gains `12-local-models-by-default` and the slow, real-weights
  `13-local-fact-extraction`; scenarios tagged `slow:` run only with `-Pe2e.slow=true`, and
  `-Pe2e.bootJar=<jar>` runs the suite against another build.
- modeljars 0.1.76, which brings models 0.5.12 (#134). The local-dev native-resources shim
  (`../models/backend-native/build/generated/native-platform-resources`) is removed from
  memory-server, the console demo and the workbench: backend-native 0.5.12 ships its kernels for
  all six platforms, and the shim duplicated them and broke local generation.
- `LlmFactExtractor`'s instruction and parser are static (`instruction`, `parse`) so the local
  extractor shares them; the instruction text and its digest are unchanged. The parser drops a list
  ordinal a model copies into a subject (`0. Steve Jobs`), seen on Qwen3 1.7B; a subject that is
  a number (`2004 NBA Draft`) is kept.
- The built-in `episodic` and `workflow` types no longer decay by default (W3.8, #85). Every
  built-in is now timeless: no TTL and no forgetting, so `/api/v1/config` reports
  `type.episodic.ttl=none` and `type.episodic.forgetting=off`, and the same for workflow. The reason
  is E119 (`benchmark-results/EVIDENCE.md`). The reference decay these types used to carry retired
  gold evidence before the question was asked, under every profile, on LongMemEval-S and LoCoMo-10.
  Under the rule #85 froze before that run, the decay ships off. The mechanism is unchanged and still
  tested. To restore the old constants, build the memory with
  `.types(TypeRegistry.withBuiltIns().withReferenceDecay())`, or `TypeRegistry.discover()
  .withReferenceDecay()` on a registry with verticals. To set your own, use `TypeRegistry.override`
  with `MemoryTypeSpec.withTtl` / `withForgetting` (`withTtl` is new). The reference constants are
  also exposed as `TypeRegistry.referenceEpisodicTtl()`, `referenceEpisodicForgetting()`,
  `referenceWorkflowTtl()` and `referenceWorkflowForgetting()`. The gold-survival harness
  reproduces E119 on this build with `-Dmemory.bench.goldSurvival.referenceDecay=true`.
- A scoped forget (W3.8, #85) now retires memories instead of deleting them, and its apply is a
  compare-and-set against the dry run. `Memory.forgetPreview` reads the selector's matches (now only
  current memories) and the segment's `Generation.stateHash()` under one hold of the write lock.
  `ForgetPreview` carries that hash as `state`, and the preview id is bound to it.
  `Memory.forgetApply(who, scope, previewId, ids, authority, reason)` (the `reason` parameter is new;
  null `ids` means every id the preview listed) compares the hash under the lock, as proposal
  acceptance does. A segment that moved since the dry run throws `StaleForgetException`, retires
  nothing, journals a `CONFLICT` line and spends the preview. Each memory retired is closed by an
  `InvalidationReason.FORGOTTEN` claim (new) that names the caller as writer and the preview id as
  provenance. It is journalled `RETIRED` with the apply's authority and a detail naming the caller
  and the reason. One `FORGET_APPLIED` line ties them together. The dry run is journalled as a
  read-side `FORGET_PREVIEWED` line, so it does not move the hash it is bound to. Both outcomes are
  new in `AdmissionJournal.Outcome`. `MemoryStore.forgetSelected` (delete, journalled `EXCISED`) is
  replaced by `retireSelected`. Erasure remains the only path that removes bytes. The apply now
  also checks the segment's write policy (#22): the authority must be one that may supersede, and
  with no authority only a permissive policy passes. A refusal journals `REFUSED` and throws
  `ForgetRefusedException`. `ForgetCertificate` adds `reason` and `state`. REST: `/forget/apply`
  takes an optional `reason`, and `ids` may be omitted. A moved segment is 409 with the current
  state hash as the ETag. A read-only attachment or a policy refusal is 403; before this change a
  read-only attachment surfaced as a 500.
- The valid-time parameter of `POST /api/v1/memories/search` is `validAt`, not `asOf` (#193), the
  name `MemoryFilter.validAt` gives the axis and the name every read route now uses beside
  `knownAt`; the library's `MemoryFilter.asOf` sets both axes, so the REST name `asOf` for valid
  time alone meant something different on two paths. Unreleased, so no alias; a search still
  sending `asOf` is a 400 naming `validAt` and `knownAt`, not a field silently ignored. The command line's
  remote backend sends `validAt`; its `--as-of` flag keeps its name and is documented as valid time.
- `docs/` carries no hand-typed measurement (#63). The proposals cite the EVIDENCE.md row instead
  of restating its number; the predicate-equivalence sweep, whose output was never committed, now
  says so instead of quoting it; numbers read in a cited source, thresholds and config values are
  marked `<!-- not a measurement -->`. Every count in `docs-hand-typed-baseline.json` is 0, so
  `regenerate_table.py --check` fails on any new such line. The guard also catches a score that
  ends a sentence, a four-decimal score and a speed-up written with `x`, which it previously missed.
- Dreamed proposals are review-queue items (#84, building on #29). A dream that proposes changes
  opens a `ReviewItem` of the new kind `PROPOSAL`, whose `candidateId` is the proposal id and whose
  `derivedFrom` lists the records its changes act on, so `GET /api/v1/review` (and
  `Memory.reviewItems`) lists conflicts, inferred records and proposals together. An identity
  proposal has nothing to decide and opens none. Opening and closing an item write no record and no
  journal line, so neither moves the state hash a proposal is accepted against.
  - Resolving the item decides the proposal through `ProposalReview`: ACCEPT_CANDIDATE accepts it
    with the same compare-and-set, preflight refusals and journal lines as
    `POST /api/v1/dreaming/proposals/{id}/accept`; KEEP_INCUMBENT and DISMISS reject it, leaving
    records and journal byte-for-byte unchanged; KEEP_BOTH is refused (400). A stale proposal is
    409 with the current state hash as the ETag, a refused one 409, and the item stays open.
  - The resolver's authority is checked against the segment's write policy as for any resolution
    (#164): it must be allowed to write, and to supersede when the proposal closes a record. This
    refusal is not journalled, unlike a conflict's, because a REFUSED line would move the state
    hash and make the proposal stale. `requireWritable`/acts-for, read-only refusal and agent
    isolation (#83) apply as on the proposal paths; an isolated agent is not shown proposal items,
    and the withholding is journalled.
  - Accepting or rejecting on the `/api/v1/dreaming` paths closes the item (authority
    `CONSOLIDATION`), and a partial acceptance closes it with the partial detail. A proposal
    dropped to stay within `DreamCadence.RETAINED`, or not held because the process restarted
    (proposals are kept in memory), has its item closed as DISMISS naming why.
  - `MemoryStore.resolve` refuses a PROPOSAL item, which only `ProposalReview` settles. New engine
    methods: `queueProposal`, `closeProposalReview`, `closeProposalReviewsNotHeld`, `reviewItem`.
  - Dreamed records do not go through `MemoryStore.queueInferred`: holding each one would write
    it and a journal line at dream time, making the proposal stale and leaving a retired record
    after a rejection. `queueInferred` stays the hook for inferences made outside a proposal.
- LangChain4j baseline 1.17.2 → 1.23.0 (`gradle.properties`, `memory-langchain4j`), the newest
  `langchain4j-core` on Maven Central on 2026-11-03 (#42). The adapter builds and passes on both;
  `PORTING.md` records the API differences read between the two and the decision for #45.
- History rewritten on 2026-11-02: commit text and files made vendor-neutral, and main made
  linear (each merge replaced by its branch commits; seven merge resolutions kept as their own
  commits). `docs/history/2026-11-02-rewrite-map.tsv` maps every earlier commit cited by a record
  to the commit that now carries it. Final trees are unchanged.
- `run_longmemeval.py --index-unit turn|session` (#67): one memory per session (the user turns
  joined, as the calibrated leader indexes; both roles with `--index-roles both`), a session hit read
  whole; the arm name carries `-session`; arms `lme-s-session-k5` and `-k10` at W1.4's two budgets.
- BEAM arm (#82): `beam_protocol.py build/check` reads BEAM's protocol from the mem0 benchmark
  suite at a pinned commit by parsing (question types, answer and judge prompts, scoring rules,
  dataset ids and revisions, CC BY-SA licence) into `beam_protocol.json`; `beam_scoring.py` ports
  the suite's aggregate scoring by reading and `check_beam_scoring.py` reproduces the suite's
  committed 1M and 10M metric tables to the digit from their per-question evaluations; `run_beam.py`
  ingests a split's conversations (one record per user+assistant exchange, anchors as event time),
  answers with BEAM's prompt from the top-k memories at several cutoffs, judges per rubric nugget
  (event ordering by Kendall τ-b) and scores as the suite does; arms `beam-100k-floor`,
  `beam-100k-judged`, `beam-1m-judged`. The data is downloaded at run time and never committed.
- `run_longmemeval.py --split s|oracle` (#78): the oracle split (`longmemeval_oracle.json`, pinned to
  revision `98d7416c24`, sha256 recorded in `lme_protocol.json` as `dataset_oracle`) runs under the
  same protocol as a labelled control, `split` in every result and `-oracle` in the arm name;
  `summarize_replicates.py` refuses to average replicates from different splits. The oracle haystack
  is each question's evidence sessions only (1.9 sessions, 11 user turns per question against 244.8
  in S), which is what one vendor's 96.2 was measured on; the control says what that is worth.
  Measured 2026-11-02 (E115): 77.20 on the oracle split under E112's exact protocol, +9.13 over the real
  split's 68.07 ± 0.42; with every evidence session in front of it the reader still answers 77 %, so
  retrieval costs about nine points on the real split and the reader about twenty-three.
- `vendor_judge.py` (#75): builds `vendor_judge_prompts.json` from mem0's benchmark suite at a
  pinned commit by parsing (commit and sha256 recorded), checks it against the clone, and re-judges
  a committed `judged_*.jsonl` under the vendor's unified "lean toward yes" prompt with the vendor's
  verdict rule, model named and dated, no new answers; reports the delta per type against the
  benchmark's own judge.
- `vendor_judge.py` (#75) also takes `--resume` (a run stopped by a time limit continues from its
  output files, one verdict per answer). Measured 2026-11-02 (E116): on E112's 1,500 answers the
  vendor's "lean toward yes" judge prompt adds +3.40 points under gpt-4o-2024-08-06 and +0.47 under
  gpt-5-2025-08-07; the judge is not where the vendor's 93–94 comes from.
- Cost and latency columns beside every accuracy row (W1.8, #79). The three harnesses record, per
  question, the reader's prompt and completion tokens as the vendor billed them (`reader_tokens_in`,
  `reader_tokens_out`) and the wall time of the memory search (`search_ms`); per run, a `cost` block
  (`instruments.cost_block`, one shape for all three): hosted calls by resolved model id and by role
  (reader, judge, sufficiency), tokens by role, the reader's mean prompt tokens (the budget), search
  p50/p95, ingest wall time, store rejections, and the server's own hosted-call counters read back
  from `/config` after the run. `summarize_replicates.py` prints the columns per replicate and
  their means ("n/a" where a result predates them, never an estimate) and `--budget-matched
  <other summary.json>` warns when two arms named as budget-matched differ by more than 5 % in
  mean reader tokens; `check_summarize.py` is the self-check.
- `/api/v1/config` reports `factsCalls`, `rerankCalls` and `summarizerCalls`: how many hosted calls
  each stage has made since the server started (empty while the stage is off), so an arm's
  server-side spend is counted, not inferred from its logs.
- Harness instruments (#76): `run_longmemeval.py` and `run_locomo.py` take `--cutoffs K,K,...`
  (one retrieval at the largest k, a reader+judge pass at every k, `judged_by_cutoff` in the result:
  the budget curve mem0's suite draws from one retrieval, without a second ingestion; rows keep
  `hit_keys` so a result can be re-read later) and `--judge-mode answer|sufficiency|both`
  (`instruments.SufficiencyJudge`: does the retrieved context alone contain what the gold answer
  needs? reported per type and as a four-way agreement with the answer judge, which separates
  reader failures from retrieval failures; abstention and adversarial questions excluded). The
  shared pieces live in `memory-bench/harness/instruments.py` so a setting means the same thing on
  both runners. `arena.py` is a blind pairwise arena for two variants' outputs over the same
  inputs (seeded order, every pair carries its seed, a tally that reveals the order; human or model
  chooser), after Letta's reflection arena. Self-checks: `check_cutoffs.py`, `check_arena.py`.
- `run_memory_bench.py --chunker window|benchmark` (#80): the benchmark's own sentence-packed chunker
  (`chunk_text_into_sentences`, ported verbatim from MemoryAgentBench @ `5380260`, MIT, notice
  retained; `check_chunker.py` diffs the body against the clone) so the conflict-resolution cell can
  be measured on the paper's 4,096-token ingestion axis beside E110; arm `cr-chunked-4096.json`.
- `memory-bench/harness/run_memory_bench.py` loads `ai-hyz/MemoryAgentBench` at a pinned commit
  (`--dataset-revision`, default `7ea066982b14…`, the `main` of 2026-11-02 whose last data commit
  is `00d1946` of 2025-10-07); a branch name is refused and the revision is recorded in every
  result (`dataset.revision`) and printed by `preflight.py`. Both the benchmark's harness and ours
  had loaded `main` (#77). `--hit-order rank|oldest-first` chooses how retrieved memories are
  labelled `Memory 1..k` for the reader: retrieval rank (every cell before #77) or oldest event time
  first, so the benchmark prompt's "a newer fact has a larger serial number" holds in the context
  it reads (the benchmark repository's third-party arm does this); one helper behind all four
  context sites, `check_hit_order.py` as the self-check, arms `cr-bench-prompt-{rank,oldest-first}`.
- Search and get responses carry `occurredAt`, the event time a memory was stored with, beside
  `createdAt` (when it was recorded), so a reader can order memories by when things happened.
- Dependencies: `modeljars` 0.1.34 → 0.1.73, which carries `models` 0.5.9 and `vectors` 0.1.32;
  `gradle.properties` records all three and the build's version guard checks that what resolves is
  what is declared. No source change was needed. Verified with `./gradlew build
  -PreleasedArtifactsOnly=true` (Maven Central only, no `mavenLocal`) on a clean Ubuntu 24.04 box with
  JDK 25.0.4.1: 874 tests, 0 failures, 1 skipped (`EmbedSpeedProbeTest`, gated on
  `memory.bench.embedProbe` by design). Three upstream changes ride in and are worth knowing:
  - **On-disk format.** vectors 0.1.24 made the collection manifest version an exact match (4 → 5), so
    a collection persisted under vectors 0.1.20 will not open. vectors-db's `ManifestMigration`
    upgrades it in place without re-embedding (`inspect`, `migrate`, `migrationAvailable`; the batch
    `main` reports by default and needs `--apply`), and `VectorCollectionBuilder.migrateOlderFormats(true)`
    is the per-collection opt-in. `VectorCollectionIndex.persistentIn` leaves the opt-in off, as vectors
    does: rewriting a file inside somebody's store because they opened it is not a default. Callers who
    want it pass a collection built with the flag to `VectorCollectionIndex.over`.
  - **Numerics.** vectors 0.1.31/0.1.32 pinned the F32 reduction order and replaced the vector `EXP`
    activation, and models 0.3.48 pinned reductions at 8 lanes; upstream records that output values on
    x86-64 change. Embeddings cached by `memory-bench` under the old pins are therefore not guaranteed
    bit-identical to fresh ones, and every number under `benchmark-results/` before 2026-10-31
    predates this bump. The conflict-resolution headline cell was re-measured on this build the same
    day (E110, `benchmark-results/2026-10-31-w0-rebaseline/`): 62.79 ± 2.25 at n=3 against the
    September 63.79 ± 0.69, with same-code controls showing no library effect the harness can resolve.
  - **Routing.** models 0.5.0 scores a candidate with unmeasured quality at a neutral 0.5 prior instead
    of 0, which can change the router's selection; `RuntimeCompositionSweep` uses
    `RoutingPolicy.BALANCED` and may route differently than it did in the 2026-09 runs.
- Hosted model ids are dated snapshots, never aliases. `memory.server.facts.model`,
  `memory.server.rerank.model` and `memory.server.summarizer.model` refuse to construct their stage
  on an alias such as `gpt-4o-mini` (`ModelSnapshots`; the message names the setting and the rule),
  and their defaults move from the alias to `gpt-4o-mini-2024-07-18`, the one snapshot of that
  family the vendor lists. The benchmark harness applies the same rule at the command line
  (`memory-bench/harness/model_ids.py`; `run_memory_bench.py --model`, `run_hipporag.py --model`
  and `--hippo-llm`, `run_longcontext.py --model`, `preflight.py --model`, and the one-off
  diagnostics), with the same dated defaults (`gpt-4.1-mini-2025-04-14` for the long-context arm).
  Why: the 2026-09 campaign's frozen build, re-run seven weeks later with nothing in it changed,
  scored three points lower (E110); every arm had addressed the vendor by alias, so whatever the
  pointer did in between was measured as if it were ours. Cells before 2026-10-31 cannot be
  retro-pinned and `benchmark-results/EVIDENCE.md` says so at the top.
- `memory-server`: the hosted reranker is its own bean (`Reranker`, on `memory.server.rerank.enabled`)
  rather than being built inside the store, so `/api/v1/config` can ask it what the vendor served.
  A deployment that supplies its own `Reranker` bean with the stage enabled now has two candidates
  and must mark one primary.
- `memory-spring-ai`: the library no longer implements Spring AI's `ChatMemory`. `MemoryChatMemory`
  made this library the system of record for conversation history, which is the role Spring AI is
  moving from `ChatMemory` to Spring AI Session (its post of 2026-04-15 targets the `ChatMemory`
  deprecation for 2.1 and describes Session and long-term memory as two layers, "neither replaces
  the other"). History is the short-term layer and belongs to the application's own mechanism;
  this library is the long-term layer. It is replaced by `ConversationCaptureAdvisor`, which
  observes each exchange — the user's turn before the model call, the assistant's after it, one
  aggregated turn for a streamed answer — and records it in the scoped working-memory session so
  admission can later extract, deduplicate, check and promote. Sessions are resolved from the
  request context under the same `chat_memory_conversation_id` key Spring AI's chat-memory
  advisors use, so a conversation is named once for both layers. The auto-configuration registers
  the capture advisor instead of a `ChatMemory` bean, and no longer suppresses Spring AI's own.
- `memory-spring-ai`: `MemoryRecallAdvisor` places recalled memories after the application's
  system prompt rather than in front of it, so the prefix a provider caches across turns is left
  unchanged; the block itself renders the same way for the same memories.

### Added
- A read-only task status on every surface (#292 follow-up): `Memory.taskStatus(Principal,
  MemoryScope, String)` and `TaskScope.status()` return a `TaskStatus` (`state` `OPEN` or `SETTLED`,
  `staged`, `children` with their state and outcome, and once settled `outcome`, `settlement` and
  `reason`); `GET /api/v1/tasks/{taskId}`; the MCP tool `task_status`; `memory task status TASK`.
  A settled task is reported for `TaskScope.SETTLED_RETENTION` (24 hours) from a settlement record
  the settle writes in the same step as it removes the session (`WorkingMemorySessions.recordSettled`
  and `settled`, kept with a document-store TTL; the `TASK_SETTLED` journal line stays the lasting
  record). Under agent privacy another agent's task status is refused (403, exit 3, "Not
  permitted"), open or settled; the facade and MCP agent-isolation conformance tables and
  `CliParityTest` have cells for it. `docs/cli/schema.json` is regenerated.
- Task scopes for coding agents (#292), built on the session staging path rather than a new
  transaction layer ([task-scopes.md](docs/task-scopes.md)). Nothing here is measured; the scope
  ships as hygiene and the outcome gate is off.
  - **Library:** `Memory.openTask(Principal, MemoryScope, TaskOptions)` returns an `AutoCloseable`
    `TaskScope` over a working-memory session whose id is the task id. `context()` is recalled once
    at open, as a pure read. `note(...)` stages; nothing reaches long-term memory before the task
    settles. `succeed(TaskEvidence)` / `fail(reason)` report the outcome, and `close()` settles it:
    a success promotes through `Memory.promote`'s path (admission, the write policy, the review
    queue), with the success's authority on every note that declares none; a failure discards. A
    close with no outcome (a body that threw or forgot) applies `TaskOptions.onUnsettled`, `DISCARD`
    by default. `child(...)` opens a nested task whose success moves its notes into the parent's;
    the parent settles open children first, newest first. `Memory.task(...)` rebuilds a handle by
    id for the surfaces. `TaskResult` reports the outcome, the settlement and the counts
    (`staged`, `promoted`, `duplicates`, `refused`, `leftStanding`, `queuedForReview`, `merged`,
    `discarded`).
  - **Discards and the journal:** a discard goes through #294's chokepoint with the new
    `WorkingMemoryListener.Discard` reasons `FAILED`, `ABANDONED` and `UNVERIFIED`: one `RETIRED`
    line per note, a listener event, and the new `Discards` counts `stagedFailed`,
    `stagedAbandoned`, `stagedUnverified`. Every settlement writes one new `TASK_SETTLED` journal
    line, `recordId` `(task)` and `otherId` the task id (`MemoryStore.journalTaskSettled`).
  - **The outcome gate:** `Memory.Builder.taskOutcomeGate(boolean)`, off by default; with it on, a
    root task promotes only a success reported by `VERIFIER` or `HOOK`. memory-server reads
    `memory.server.tasks.outcome-gate` (`MEMORY_TASKS_OUTCOME_GATE`), and the embedded CLI the same
    variable. `/api/v1/config` reports `taskOutcomeGate`, `sessionStagedFailed`,
    `sessionStagedAbandoned` and `sessionStagedUnverified`; `memory config` reports
    `taskOutcomeGate`.
  - **Surfaces, one to one:** REST `POST /api/v1/tasks`, `POST /api/v1/tasks/{taskId}/notes`,
    `POST /api/v1/tasks/{taskId}/end` (strict bodies; a success needs an `authority`); MCP
    `task_begin`, `task_note`, `task_end` (a success is `AGENT_TOOL`, so it never passes the gate;
    `memory_store` is unchanged); CLI `memory task begin|note|end` in both modes, in the parity
    suite. Each new entry point has an agent-isolation conformance cell.
  - **Session tier:** `WorkingMemorySessions.stage`, `moveStaged`, `delete(scope, reason, why,
    now)` and a `promote` overload taking the authority to stamp. `PromotionResult` gains `refused`,
    `leftStanding` and `queuedForReview` and a `written()` total; the five-argument constructor
    stays.
  - Not built: re-running the declared test command, exit code and report hash through the
    attested-computation validator (they are recorded as declared), and the optional
    compare-and-set commit. The principal-filtered journal reads (`memory log`, `GET
    /api/v1/journal`) do not list a task's `RETIRED` or `TASK_SETTLED` lines, because they list only
    lines about memories the caller can read.
- REST for claims, as-of reads and the projection (#193). `POST /api/v1/memories` takes an
  optional `object` beside `subject` and `predicate`, kept as an extracted fact keeps it (the claim
  graph and the key-value validator read it); a stated claim runs the ordinary admission path, so
  supersession, the review queue, trust, the write policy, PII handling and isolation apply as to
  any write, and a request without claim fields is unchanged. `GET /api/v1/records` takes `validAt`
  and `knownAt`: the segment's versions as of an instant with no query, by
  `MemoryFilter.matches`. `GET /api/v1/projection` lists the files of the caller's projection
  (path, description, content type, writable) and `GET /api/v1/projection/{path}` answers one under
  its own content type, both through memory-mcp's `MemoryResources` as the principal the request
  names; a path that climbs out, is absolute, or carries a backslash or a drive letter is a 400.
  `MemoryResources.mimeTypeOf` names a file's media type for the MCP listing and the REST read
  alike. The e2e scenarios 03 (contradiction to review to resolve), 04 (an event closes a claim)
  and 09 (the projection reflects a write) are unblocked, and 14 reads as of before a correction;
  the runner gains `records`, `projection.list` and `projection.read` steps.
- An end-to-end suite against the running server (#186): the `memory-e2e` module and its
  `e2eTest` task, which builds `:memory-server:bootJar`, starts it as its own process with the
  container's JVM flags (`--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED`,
  no optimized launch) on a free port and a temporary `MEMORY_DATA_DIR`, waits for
  `/api/v1/config` to answer 200, asserts the configuration each scenario declares, and drives
  it over HTTP. Scenarios are YAML under `memory-e2e/src/e2eTest/resources/scenarios`, each with
  a `source` and a `story`: remember and recall; correction supersedes, with the old reading
  kept by id, in `/audit/since` and in the journal; an event that names nothing closes nothing;
  dreaming proposal accept, stale refusal and reject; user, tenant (#175) and agent isolation;
  restart keeps everything; and a pinned ten-question LongMemEval-S retrieval sample (MiniLM).
  Contradiction to review, an event closing a claim, and the projection are present as
  `blocked` scenarios, reported as skipped with the reason: the first two need claim keys that
  only hosted fact extraction writes over REST (#134), and no endpoint exposes the projection.
  Not part of `build`; CI runs it on pull requests in its own job, with model weights cached by
  marker coordinates.
- Local models for fact extraction, summarization and reranking (#134), opt-in. A stage whose
  model is `modeljars:<marker coordinate>` (`memory.server.facts.model`, `summarizer.model`,
  `rerank.model`) runs in-process: `LocalChatModel` (memory-inference) opens the qualified model
  with `ModelJars.openRuntime`, renders the chat template its qualification proved, decodes
  greedily and strips a leading `<think>` block; `LocalFactExtractor` and `LocalSummarizer`
  (memory-server) send the hosted stages' own instruction and parse with the hosted extractor's
  parser; `LocalReranker` orders by cross-encoder score. No default changes: with no configuration
  the server reports every `/api/v1/config` key main reported, with main's value
  (`DefaultConfigUnchangedTest`, against a fixture captured from main at 10d2dd2). A local stage
  reports the coordinate that answered (`factsModelResolved`, `rerankModelResolved`,
  `summarizerModelResolved`), and new keys `factsRoute`, `rerankRoute` and `summarizerRoute` report
  `hosted`, or the ModelJars backend and chat template read from the qualification the runtime was
  selected by; `factsCalls` and `factsCallFailures` now count local extraction too. A local
  extractor names its coordinate and the hosted instruction's digest in the construction record
  (#55). Qwen3.5 needs `-Dmodels.purejava.maxContextLength` (models#357): ModelJars 0.1.76 has no
  per-runtime context bound, so the property is documented beside `facts.model` in
  `application.yml`, and an open or session that runs out of heap fails with a message naming it.
- #134's measurement tooling and evidence. memory-bench: `FactExtractionProbe` (S1, extraction
  fidelity on FactConsolidation chunks without a reader), `RerankWindowProbe` and
  `CountingReranker` (S3, the reranker's input window and truncation count), a rerank arm in
  `DatasetSweep`, and `EmbeddingCache.merge`. Results and protocols with their summarize scripts:
  `benchmark-results/2026-11-03-local-extraction-s1/` and
  `benchmark-results/2026-11-04-local-rerank-s3/`. Neither changes a default: S2 is held, and the
  reranker stays off.
- `memory-cli` phase C1 of #128: the store in the terminal. `remember TEXT [-t TYPE] [--authority
  A] [--valid-from T] [--subject S --predicate P]`, `recall QUERY [-k N] [--as-of T] [--known-at T]
  [-t TYPE] [--touch]`, `get ID [--as-of T] [--known-at T]`, `list [--current|--all] [-t TYPE]
  [--since T]`, `update ID --text TEXT [--if-match HASH] [--authority A]`, `retract ID [--if-match
  HASH]`, `history ID`, `log [--since T] [--outcome O]` and `blame ID`, in both modes. Every write
  goes through admission and the write policy as the CLI's principal (`HUMAN` by default); an update
  supersedes and a retraction closes valid time, nothing is deleted. Recall writes nothing unless
  `--touch` is given. `--as-of` asks valid time and `--known-at` transaction time, decided in both
  modes by the library's `TemporalValidity` (the remote backend rebuilds it from the server's
  answer); `get --as-of` finds the version that held from any version's id. Exit codes: refused 3,
  stale `--if-match` 4, no such memory 6. The embedded backend opens the facade over the store
  directory (`memories.log`, `sessions.log`, `journal.ndjson`) with the default all-MiniLM-L6-v2
  embedder in process, re-embeds the caller's segment on each `remember`, `recall` and `update` (the indexes
  are in memory), never creates a store on a read, and takes its write policy and isolation from
  the same `MEMORY_ADMISSION_*` and `MEMORY_ISOLATION_*` variables memory-server reads. The remote
  backend names `userId`, `namespace` and `agentId` on every request and sends `Authorization:
  Bearer` from `MEMORY_TOKEN` or `$MEMORY_HOME/token` when present (#187). The launcher now starts
  the JVM with `--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED`; the
  incubator warning goes to stderr, and `ChildProcessTest` checks stdout stays parseable under
  those flags. `CliParityTest` gains a case list per verb (refusals, conflicts and missing memories
  included, with the server and the embedded store under the same policy) and three by-value
  cases; `PointInTimeGateTest` checks recall and get against `TemporalValidity` over a fixture of
  backdated, superseded and retracted facts. Whether embedded recall quality matches the server's
  default embedder is not measured.
- Recall without access-time write-back (#128): `MemoryStore.recall`, `SecuredMemoryStore.recall`
  and `Memory.recall` take a `touch` flag; with it false no access is recorded and nothing is
  committed. The existing overloads touch, as before.
- `Memory.versions(who, scope, id)`, every version of the memory an id belongs to, followed along
  `supersededBy` both ways and read as the caller; and `Memory.journal(who, scope)`, the segment's
  journal limited to lines about memories the caller may read. Both have cells in
  `AgentIsolationConformanceTest`.
- memory-server: `GET /api/v1/records/{id}` (any version, no type needed), `GET
  /api/v1/records/{id}/versions`, `GET /api/v1/records[?since=]` and `GET /api/v1/journal` (409
  without a journal), each read as the `userId`/`namespace`/`agentId` the request names.
  `POST /api/v1/memories/search` takes `validAt` (named `asOf` until #193), `knownAt` and `touch` (absent means true, the old
  behaviour). `POST /api/v1/memories` takes `validFrom` (valid time only; `recordedAt` stays the
  arrival; exclusive with `occurredAt`) and `subject`/`predicate`; a request declaring either is
  stored whole rather than split into extracted facts. Responses add `agentId`, `contentHash`,
  `validTo`, `expiredAt` and `invalidations`, and a store or update names its admission decision in
  a `Memory-Decision` header.
- Gold-survival harness (W3.8, #85): `./gradlew :memory-bench:goldSurvival` (`GoldSurvival`,
  tested by `GoldSurvivalTest` on a fixture whose answer is known by arithmetic). It writes every
  turn of LongMemEval-S and LoCoMo-10 as each registered memory type and runs
  `LifecycleMaintenance` at question time and at five later horizons. It reports how much gold
  evidence stays eligible, per profile, type and dataset. Protocol and result:
  `benchmark-results/2026-11-04-w3.8-gold-survival/` (E119).
- A container image for `memory-server` (#86, not yet published). `memory-server/docker/Dockerfile`
  is a two-stage build on `eclipse-temurin:25.0.5_8-jre-noble`, pinned by digest: Boot's
  `jarmode=tools` extracts the jar into layers, and the runtime runs as a non-root user with
  `--add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED` and no optimized launch.
  By default it uses the in-process gemma embedder with facts, rerank and summarizer off, and needs
  no API key. Model weights are not in the image: they download on first use into
  `MODELJARS_CACHE=/var/cache/modeljars`, a declared volume. `memory-server/docker/build-image.sh`
  builds the jar against released artifacts only and labels the image with the jar's commit.
  `memory-server/docker/smoke-test.sh` waits for `/api/v1/config` to answer 200, then checks the
  local-only profile, the commit, a store/search round trip, the JVM flags on process 1 and the
  non-root user. The new CI job `container-image` runs both on every pull request, with no
  registry login and no push. Documented in `docs/container-image.md`.
- Four shipped deployment profiles (#41): `swe`, `harness`, `enterprise` and `assistant`, as YAML
  under `memory-server/src/main/resources/profiles/`. `memory.server.profile=<name>` now selects a
  shipped profile by name (`ProfileLoader.resolve`, `ProfileLoader.BUNDLED`). A path still loads a
  file, and a value that is neither stops the server and lists the shipped names. A comment above
  each setting gives its reason, tagged measured, design, judgement or default. Every profile sets
  all four `isolation.*` fields. `swe` is marked unmeasured, `assistant` is the library defaults,
  and the only measured choice is `admission.supersede` (E91, E107, E110). `docs/profiles.md` lists
  what each profile changes and the evidence. `ShippedProfilesTest` reads every setting back from
  the built `Memory`, resets each changed setting to the default on its own and requires an
  observable change, and enforces the rationale tags. `BundledProfileHttpTest` boots
  `memory.server.profile=enterprise` and checks `/api/v1/config`. The library defaults are
  unchanged, and profiles are opt-in. The test-only profile moved to
  `src/test/resources/test-profiles/harness-test.yml` so it no longer shadows the shipped
  `harness`.
- Review and acceptance of dreaming proposals (#29). `ProposalReview` (memory-facade; `Memory`
  delegates) lists a segment's kept proposals, renders one as a `ProposalDiff` (each change's
  target as the segment holds it now, what the change writes, and its deliberation), accepts it,
  or rejects it. REST: `GET /api/v1/dreaming/proposals`, `GET /proposals/{id}/diff`,
  `POST /proposals/{id}/accept` and `POST /proposals/{id}/reject`.
  - Acceptance is a compare-and-set. Under the store's write lock (`MemoryStore.atomically`), the
    segment's `Generation.stateHash()` must equal the state the proposal recorded. Otherwise
    `StaleProposalException` (REST 409, ETag = current state) names what changed (state, record
    count, journal lines written since, cited records that moved), and nothing is applied. Of two
    acceptances on one basis, one wins.
  - Each change is written as the accepting principal through the path a direct write takes:
    `SecuredMemoryStore.admit`, `supersede`, `invalidate` and `verify`. Records are stamped
    `authority=CONSOLIDATION` and `proposal=<id>`. A new `PROPOSAL_ACCEPTED` journal line, with
    record id `(proposal)`, ties the changes together.
  - Acceptance is refused before any write (`ProposalRefusedException`) when the write policy does
    not let `CONSOLIDATION` write or supersede, a target is unreachable or already closed, or a
    proposed id is already in use, since admitting under it would overwrite a record.
  - Rejection discards the proposal and writes nothing, the journal included.
  - Listing and diffs need what reading a proposal needs. Accepting and rejecting also refuse a
    read-only attachment.
  - Tests: `ProposalReviewTest`, including a seeded never-delete property over 25 segments, a
    byte-for-byte rejection check, a write racing acceptance's preparation, and concurrent
    acceptances. Also `GenerationStateHashTest` and `ProposalReviewHttpTest`.
- `Generation.stateHash()` and `Generation.Basis.state`. The state hash is the content hash
  without access state and without read-side `(read)` journal lines, the two writes that do not
  take the store's lock, so a recall no longer makes a proposal stale. The serialised basis gains
  an optional `state` member, still format version 1. The fixture was regenerated, and the
  pre-#29 lines are kept as `proposal-v1-without-state.ndjson`, which still read.
- `DreamCadence.proposals(segment)` and `DreamCadence.discard(id)`. The server picks up a `Dream`
  bean when one is defined.
- Workbench page "Proposals" (`/proposals`). It dreams over a user's memories with a demo stage
  (`RestatementStage`, which folds restatements that differ only in case or punctuation; it has
  not been measured), shows the diff, and accepts or rejects through `ProposalReview`. A refused
  acceptance shows the message naming what changed.
- `memory-cli`, the `memory` command line, phase C0 of #128 (skeleton and machine contract). One
  command set over two backends behind one `Backend` interface: embedded (`--store DIR`) and
  remote (`--server URL`, the server's REST API). Global options (`--store`, `--server`,
  `--profile`, `-o human|json|ndjson|yaml`, `--tenant`, `--user`, `--agent`) are accepted before or
  after any command, with `MEMORY_*` environment variables and `MEMORY_HOME` (default `~/.memory`).
  Commands: `config [--show-source] [--local]` (effective settings, where each came from, and the
  backend's own report: an embedded store's directory, or the server's `/api/v1/config` for the
  tenant and user; reading never creates the store), `profile create|use|list|show` (files under
  `$MEMORY_HOME/profiles`, directory `0700`, files `0600`, written atomically; an existing profile
  is a conflict unless `--force`), `schema` (commands, options, output formats, exit codes and
  environment generated from the parser) and `completion bash|zsh` (generated by picocli; other
  shells are a usage error). Every JSON document carries `"v": 1` and a `kind`; NDJSON is one line
  per item for list-shaped commands; errors go to stderr, as a JSON document in the
  machine-readable formats. Exit codes are fixed and tested: 0 ok, 1 error, 2 usage, 3 refused by
  policy, 4 conflict, 5 gate failed (reserved), 6 not found; the library's policy refusals and
  `StaleWriteException` map by type, a server's 403/404/409/412 by status. `docs/cli/README.md`
  and `docs/cli/schema.json` are checked against the parser by `SchemaDriftTest`, and
  `CliParityTest` in memory-server runs every command against an embedded store and a booted
  server. No command reads or writes memories yet; startup time is not measured yet. picocli
  4.7.7 and Jackson 3.1.4 (both Apache-2.0); not in the published module set.
- Workbench scenario "The Fix Lands" (`/scenarios/fix-lands`, #26): four claims are stored with a
  subject and predicate, a deploy event (`deploy`, `checkout-service`, `issue.*`, `CORRECTED`,
  reference to the PR and deploy) closes the two incident claims through the secured store, a
  search before and after shows them leave recall while the owner claim and another service's
  incident stay current, and a replayed event that matches nothing shows its `EVENT_NO_MATCH`
  journal line. New `EVENT` step type; the rig installs an in-memory admission journal so the
  step can show the lines the engine wrote.
- Review queue follow-ups (#84). Inferred records: `MemoryStore.queueInferred(record, embedding,
  now)` stores a record carrying `derivedFrom` as held for review (not recalled) with an INFERRED
  `ReviewItem`, whatever the conflict-queue switch says, and journals it ADMITTED with the item
  named; the scope's policy refuses it as admission would. `ReviewItem` gains `derivedFrom`. An
  inferred item accepted or kept is released (ADMITTED), dismissed is retired, and KEEP_INCUMBENT
  is refused. Nothing calls `queueInferred` yet; #29 is meant to. Listing by age:
  `MemoryStore.reviewItems(scope, status, createdAtOrBefore)`, `Memory.reviewItems(who, scope,
  status, minAge)` and `GET /api/v1/review?olderThan=PT1H` (ISO-8601; malformed is 400). The
  review endpoints take an optional `agentId`, an agent acting for the user, as the memory
  endpoints do. `/api/v1/config` reports `reviewQueueOpen`, the open items across every segment
  (`MemoryStore.openReviewCount`). Tests: `ReviewQueueFacadeTest` (read-only attachment lists but
  cannot resolve, outsiders neither, the journal names the resolver, an open item survives a
  restart under `persistentIn`), new `ReviewQueueTest` and `ReviewQueueHttpTest` cases, and an
  `AblationTest` case showing the queue switch changes what is recalled.
- The LangChain4j compatibility floor is now 1.6.0, raised from 1.0.x (#45): the invocation
  listener uses the AI Service event API, which first ships in `langchain4j-core` 1.6.0. The CI
  matrix cell moved from 1.0.1 to 1.6.0, and `docs/framework-compatibility.md` records how the
  floor was found.
- Dreaming triggers (W4.4, #30). `DreamTriggers` (`memory-core` `dreaming`) holds four settings:
  every N turns, every M admitted memories, on session end, and a schedule. All four are off by
  default, because no cadence has been measured yet (#31). `DreamCadence` runs the job when a
  trigger's condition is met. A run reads the segment's `Generation` and the transcripts of its
  live sessions, calls `Dream.propose`, and keeps the proposal in memory by id (the newest 1,024).
  It applies nothing. The job is the identity stage unless one is configured
  (`Memory.Builder.dream`). The facade counts turns on the sessions tier's append path and
  admissions at its governor. A write counts when it stored its candidate; an exact duplicate, a
  refusal and a `CONSOLIDATION` write do not. A session end is `clearSession` on a live session,
  dreamed over before it is discarded. The schedule is a `DreamCadence.Ticker`
  (`Memory.Builder.dreamTicker`, a daemon thread by default) calling `tick()`, which reads the
  facade's clock. Counts are atomic per segment, so concurrent admissions fire each multiple once.
  A failing job is counted and never propagates into the write that triggered it. The manual
  trigger is `Memory.dream(principal, scope)`, or `POST /api/v1/dreaming/run`;
  `GET /api/v1/dreaming/proposals/{id}` returns a kept proposal for its own segment. The server
  settings are `memory.server.dreaming.trigger.*`. `/api/v1/config` reports each trigger, the
  active ones, how often each fired, runs, failures, and the last run's proposal id and cause.
  Session expiry by TTL is not observed as a session end. `MemoryStore` now writes an admission's
  journal line before it notifies the governor; it used to notify first. Before the change, a run
  triggered by an admission snapshotted a generation without that admission's journal line, so
  the proposal's basis was stale from the moment it was made.
- Provenance of construction per scope (W8.6 B2, #55). `Construction` (memory-api) records how a
  scope was built: extractor model id, prompt hashes, vocabulary hash, predicate keying, chunking
  (the server cuts nothing; the embedder's long-text policy), embedding recipe and embedder
  identity, index class, build version and git commit, and the persisted format versions. The
  server assembles it from the installed beans (`ServerConstruction`) and installs it on the store
  at boot. At a scope's first admission after that, the store writes a numbered `Revision` beside
  the records when the stored one differs. A restart under different settings shows up per scope
  this way. With a journal installed, each revision is also a `CONSTRUCTED` line. `FactExtractor`
  gains `modelId()` and `promptHashes()`. `LlmFactExtractor` reports its dated snapshot and the
  SHA-256 of its instruction template. `/api/v1/config` reports `construction`, `construction.*`,
  `constructionScopes` and `buildCommit`. With `?namespace=&userId=` it adds that scope's
  `scopeConstruction.*`. `run_memory_bench.py`, `run_longmemeval.py` and `run_locomo.py` write a
  `construction` block into every result file and refuse a server that reports none
  (`check_construction.py`). See `docs/construction.md`.
- `memory-mcp-server` (#46): the eight `MemoryTools` and the projection resources (#17) bound to
  the official MCP Java SDK 2.1.0 (MIT) and served over stdio, with a runnable main
  (`McpMemoryServerMain`, `--tenant --user [--data-dir] [--embedder] [--read-only]`, and the
  `application` plugin's `installDist`). Tool schemas are derived from `MemoryToolSpec.Parameter`;
  host-bound specs such as `GuardedMemoryTools.specs()` register through the same binding. One
  server acts for one `Principal.user(user, tenant)`: a call naming another `userId` is refused.
  Refusals, malformed calls and exceptions thrown by a spec answer as `CallToolResult` with
  `isError` and the reason as text, never as a JSON-RPC error. The resource list is reconciled with
  the projection after every tool call, and the SDK notifies the client that it changed.
  `--read-only` attaches the user read-only (#23): writes answer "Not permitted" and every resource
  says it is read-only. Stdio only: the SDK's streamable-HTTP server transport is an `HttpServlet`
  (`HttpServletStreamableServerTransportProvider`, servlet API in provided scope), and this module
  adds no servlet container. Not in `publishedModuleNames`. `McpMemoryServerTest` drives it with a
  stock `McpSyncClient` in a child JVM.
- `ConversationCaptureListener` (memory-langchain4j, #45): the write path from a LangChain4j AI
  Service into working memory, observing invocations instead of owning history, like the Spring AI
  adapter's `ConversationCaptureAdvisor`. Register `listeners()` with
  `AiServices.registerListeners`. It records the user's message as the method produced it (before
  retrieval augmentation) and the last answer that requested no tools, only when the invocation
  completes; the session comes from the memory id (`tenant/subject/session`, or a configured tenant
  and subject, `"default"` without one). On LangChain4j 1.23.0+ it is one
  `AiServiceInvocationSummaryListener`; below that, four per-event listeners; `mode()` reports
  which. Writes run off the model's thread (a virtual thread per write by default), chained per
  session so turns keep their order; a failure is counted in `failures()` and never reaches the
  call; `idle()` waits for pending writes. `MemoryChatMemoryStore` stays as an optional history
  store. Read at source on 1.17.2 and 1.23.0 and the differences from the Spring AI adapter are
  in `PORTING.md`; tested on both lines through a real `AiServices` proxy over a scripted model.
- The dreaming job contract (W4.1, #27), in `memory-core` `dreaming`.
  `Dream.propose(scope, generation, transcripts)` returns a `ProposedGeneration`, which is a value
  and is never applied. A `Generation` holds a segment's records and journal entries, read together
  under the store's write lock (`MemoryStore.snapshot`) and identified by a SHA-256 over their
  persisted bytes. Each `Change` (ADD, SUPERSEDE, INVALIDATE or VERIFY; there is no delete) carries
  a `Deliberation`: stage, cited inputs (records at a content hash, or transcript spans), rationale,
  and the authority, which is always `CONSOLIDATION`. `StagedDream` refuses a stage whose changes
  are misattributed or cite inputs it was not given. A proposal lists the stages that ran, so the
  identity proposal (`DreamStage.identity()`) is distinguishable from a stage that never ran. The
  proposal's JSON line format v1 is documented in `docs/dreaming.md` and pinned by
  `proposal-v1-fixture.ndjson`. `/api/v1/config` reports `dreamContract`. This change adds no
  consolidation stages (#28), no review or acceptance (#29) and no triggers (#30).
- Embedding-space isolation (W5.3, #34). `Embedder.identity()` names the model as an
  `EmbedderIdentity`: model, version and prefixes. `ModelJarsEmbedder` and `PooledEmbedder` derive
  it from the marker coordinate. `VectorCollectionIndex.persistentIn(root, recipe)` binds the
  collection to the vectors `EmbeddingRecipe` built by `EmbeddingRecipes.of`, and the server does
  this whenever the embedder declares an identity. A collection built under one recipe refuses
  another at open with `EmbeddingSpaceMismatchException`, which names both recipes. It also refuses
  an opener without an identity, and it refuses to adopt a recipe over vectors that record none.
  Collections written before this change record no recipe, so a server with a data directory
  refuses them until they are rebuilt once. Changing models is a full rebuild:
  `VectorCollectionIndex.rebuildIn`, or `memory.server.vectors.rebuild=true` on the server, deletes
  the whole vector collection, and the boot-time `reindexAll` then re-embeds every record. The
  document store is not touched. `/api/v1/config` reports the serving collection's recipe
  (`embeddingRecipe`, `embeddingRecipe.hash` and related keys), read off the index. vectors 0.1.32
  leaves a recipe collection that is closed before its first commit unable to reopen
  (`recipe.json` missing). The index works around this by writing the sidecar before building.
  `RecipeAnchorTrapTest` pins the upstream behaviour. See `docs/embedding-recipe.md`. The rebuild
  has not been timed on a benchmark scope.
- The authored lifecycle (W8.9, #58). `status` (draft, stable, deprecated) and `stale_after`
  (`YYYY-MM-DD`) are first-class record metadata under OKF's own keys, read through
  `AuthoredStatus.of` and `StaleAfter.of`, and both are part of the content hash. Lifecycle
  maintenance closes every open memory whose date has come with a new `InvalidationReason.STALE`
  claim at the start of the date, UTC, recorded when maintenance ran, on every type and pinned or
  not; nothing is deleted, and `MaintenanceStats.stale()` (and `stale` in the maintenance
  response) counts them. A stale memory re-asserted with a later date or none is a new content hash
  and reappears. Status is surfaced, not filtered. OKF import maps both keys to the first-class
  fields (an unreadable value stays `okf.*` and is reported) and export writes them back; the
  projection renders an authored status in `status` for an open record. REST takes `status` and
  `staleAfter` on store and update (anything else is a 400) and returns them on every record;
  `/api/v1/config` reports `authoredLifecycle`.
- Predicate consolidation over history as a dry run (#54). `MemoryStore.proposePredicateConsolidation`
  asks a `PredicateEquivalence` about every predicate a scope holds (not only the top 80 fed back
  to the extractor) and returns a `PredicateConsolidationPlan` without writing: the proposed merges
  with evidence counts (claims and subjects per spelling, the signal's direct pairs, subjects whose
  keys collide, keys before and after), every claim that would move key, and the supersessions that
  would newly fire or stop firing, from a valid-time replay of each touched key merged against the
  same replay of the separate keys. `render()` gives a text report. With the default equivalence
  (`none()`) the plan is empty. Name-embedding similarity is not a signal (rejected,
  `docs/proposals/predicate-vocabulary.md` §3a); a declared vocabulary is the only signal today and
  #53's object-domain gate plugs in behind the same interface. Applying is a separate call,
  `applyPredicateConsolidation`, a compare-and-set on the plan's fingerprint of the scope: each
  touched claim gets a new version under the target predicate, the original is retired (never
  deleted) at its own valid-from and pointed at its replacement, newly firing supersessions land as
  claims carrying the plan id, and every write is a journal line. `revertPredicateConsolidation`
  restores the originals as new versions, also journalled. A stale plan writes no record and
  journals CONFLICT; an authority the scope does not let admit and supersede is refused and
  journalled. Not yet routed through a review item: #29's accept path does not exist.
- Agent memory types (W6.5, #40): `task`, `skill`, `decision` and `identity`, declared in
  `memory-server/src/main/resources/examples/agent-types.tsv` (no TTL, never forgotten,
  `extractClaims=false`; a declared policy, not a measured one) and read by typed views in
  memory-core `com.integrallis.memory.core.types`. `TaskGraph.ready()` returns the dependency
  frontier: open tasks whose every `blockedBy`/`blocks` blocker is done; an unknown, unreadable or
  duplicated blocker counts as unfinished, and cycles are reported rather than walked. `SkillIndex`
  gives one `- <name>: <trigger>` line per skill and loads a procedure by name. `DecisionLog` keeps
  decisions in order with their rationale and `derivedFrom` evidence, split into still believed,
  no longer believed and missing. `IdentityProfile` uses a statement only when its latest
  verification vouches for it at `CORROBORATED` or above and did not refute it. Type fields are
  ordinary metadata, so they render under `memory.metadata` with no new projection key; each view
  knows an entity by a key that survives the write path's new reading id. `AgentTypesContractTest`
  holds each type to the same contract (declared, registers, renders, read back, edit in the
  projection keeps the entity). The generic recall path does not consult these views.
- Attested computation (W8.10, #59). `Attestation` is OKF's `AttestedComputation` (runtime,
  computation, executor, attester, parameters) plus this library's `inputs` and `output`, stored as
  `attestation.*` record metadata and part of the content hash; `ProvenanceKind.of` says whether a
  memory is attested or asserted. `AttestedComputationValidator` (`validation.validator:
  attested-computation`, off by default) re-runs only `sum`, `product` and `sha256` on the runtime
  `memory-builtin/1`: confirmed when the re-run gives the attested output and the content states
  it, refuted when it does not (a tampered output or input is withheld on recall), unresolvable for
  anything else, which is never executed. OKF import reads the `attestation` block (an unreadable
  one stays `okf.attestation` and is reported) and export writes it back, so the round trip keeps
  it. The projection renders an OKF `attestation` key for an attested record (the `projection/v1`
  fixture and spec gained one attested record, `invoice-total`); REST takes `attestation` on store
  and update and returns `provenance` and `attestation` on every record; `/api/v1/config` reports
  `attestedComputation`; MCP search and get, the Spring AI recall advisor and the LangChain4j
  retriever mark attested values. A changed value drops the attestation it no longer matches (REST
  update, projection write-back), and an attested REST write is never split into facts. See
  `docs/attested-computation.md`.
- A complete, readable journal (W8.1, #50) and verification listing (W8.2, #51). The three
  record-changing operations that wrote no line now do: a direct `remember` (ADMITTED, "direct
  write"), an outright `forget` (EXCISED), and the closed version in `supersede` (RETIRED, `otherId`
  the replacement, before the replacement's line). `AdmissionJournal.read()` returns the entries of
  the in-memory and file journals; installing a journal seeds each scope's sequence from it, so `seq`
  is monotonic across restarts. `Entry.parse` reads v1 lines and refuses any other version; the v1
  format is documented (`docs/journal-format.md`) and pinned by a committed fixture that must
  round-trip byte for byte. `AdmissionJournal.history` rebuilds a record's decision history from the
  journal alone, following supersession forward: facade `journalHistory`, REST
  `GET /api/v1/audit/journal` (409 without a readable journal). Facade `verifications` and REST
  `GET /api/v1/audit/verifications` list a record's verification events.
- Per-type TTL and forgetting in `/api/v1/config` (W6.2, #37): `type.<id>.ttl` and
  `type.<id>.forgetting` beside the existing `type.<id>` policy line, for every registered type
  (`TtlPolicy.describe`, `ForgettingPolicy.describe`).
- No silent switches (W6.3, #38): `ProfileApplier` is the one path a profile is applied through
  (the server boots through it), and `ProfileAblationTest` flips every `MemoryProfile` field alone
  from the permissive baseline and asserts a named observable changes — a decision, a validity, a
  recall result, a review item, an HTTP status. A profile field missing from the table fails the
  build.
- Deployment profiles (W6.1, #36; W6.2 in part, #37): `MemoryProfile` gathers every policy setting
  the server has (supersession, write policy #22, isolation #83, validator #25, events #26, review
  queue #84) into one object, loaded strictly from YAML by `ProfileLoader` (`memory.server.profile`:
  an unknown key, a missing section or an out-of-range value stops the server with file and line;
  load-dump-load is the identity) or built from the individual properties as profile `adhoc`. The
  server applies every policy from this one bean, so a setting means the same on every path.
  `/api/v1/config` reports `profile`, `profileHash` (first 12 hex of the canonical YAML's SHA-256)
  and one `profile.<section>.<field>` line per field; changing any field changes its line and the
  hash, and `preflight.py --require profileHash=...` pins a run to a profile.
- Review queue (W3.7, #84): a conflict admission leaves standing (`ContradictsUntrusted`,
  `SupersessionDenied`) becomes an open `ReviewItem` (candidate, incumbent, evidence) persisted in
  the document store beside the records (`review:` keys; segment erasure removes them), and its
  candidate is not recalled while the item is open. `resolve` settles it as a journalled admission
  with the resolver's authority: ACCEPT_CANDIDATE supersedes the incumbent (SUPERSEDED),
  KEEP_INCUMBENT and DISMISS retire the candidate without deleting it (RETIRED, reason kept),
  KEEP_BOTH releases it (ADMITTED). Facade `reviewItems` / `resolve`; REST `GET /api/v1/review`,
  `POST /api/v1/review/{id}/resolve` (404 when not open). Off by default
  (`memory.server.review.enabled`), behaviour then unchanged; `/api/v1/config` reports
  `reviewQueue`. `MemoryRecord.withoutMetadata` added.
- Scoped, previewable forget (W3.8, #85, first half): `ForgetSelector` (type, predicate, recorded
  window; at least one condition, because a whole segment is erasure), `Memory.forgetPreview` (the
  matches, at most 100 ids listed, nothing deleted) and `Memory.forgetApply` (deletes exactly the
  given ids, which must all be in that caller's dry run for that segment; refused whole otherwise;
  a preview is used once; read-only attachments refuse it) yielding a `ForgetCertificate` that names
  the preview, selector, authority, issuer and the ids forgotten. Each deletion is an EXCISED journal
  line with the forget's detail and authority (`MemoryStore.forgetSelected`). REST
  `POST /api/v1/memories/forget/preview` and `/apply` (409 without a dry run, 400 for ids outside
  it). Per-type decay and the gold-survival measurement are not in this change.
- Validation on read (W3.4, #25): a `Validator` SPI beside `Reranker` (`validate(record, now)` ->
  `Validation` CONFIRMED / REFUTED / UNRESOLVABLE with evidence) and two reference validators,
  `FileCitationValidator` (a memory's `citation.path`/`citation.lines`/`citation.text` still present
  under a root; a missing file or a path outside the root is unresolvable, not refuted) and
  `KeyValueValidator` (a claim's `subject.predicate` against an application lookup). Installed on
  `SecuredMemoryStore`, recall checks every memory it is about to hand out: each outcome is recorded
  as a `Verification` under the validator's id (journalled as VERIFIED with the outcome, which the
  VERIFIED line now carries as its note), a refuted memory is withheld, the rest carry their outcome
  under `validation`. A confirmation raises trust to CORROBORATED at most. Off by default
  (`memory.server.validation.validator`: none | file-citation with `file-root`), because a check on
  read writes on read; `/api/v1/config` reports `validator`.
- Invalidation events (W3.5, #26): `InvalidationEvent` (source, subject, predicate pattern with `*`
  wildcards, reason, occurredAt, recordedAt, authority, reference) and `MemoryStore.applyEvent`,
  which closes every open claim of the subject whose predicate matches, with the event's reason at
  `occurredAt` known from `recordedAt`, written by `event:<source>`; nothing else is touched and
  nothing deleted, and a later claim reopens the fact. Each closure is a RETIRED journal line
  carrying the event's authority and reference; an event that closes nothing is a new
  `EVENT_NO_MATCH` line. `TemporalValidity.isValidAt(eventTime, knownAt)` counts only the
  invalidations recorded by `knownAt`, so a closure is not visible as of before it was recorded.
  Facade `Memory.applyEvent`, secured (segment, attachment). REST webhook `POST /api/v1/events`,
  off unless `memory.server.events.enabled` (409 and no change when off); `/api/v1/config` reports
  `eventsEnabled`.
- Agents as principals (W3.6, #83): `IsolationPolicy` (`requireAgent`, `requireSession`,
  `agentPrivate`, `AgentGrant`s `reader>owner:cap`) enforced in `SecuredMemoryStore`. A write whose
  scope lacks a required component is refused at the store (`MissingScopeComponentException`, 400).
  Under `agentPrivate`, an agent principal's reads (both recalls, `get`, `history`, `since`) keep
  another agent's memories only through a grant and at most its cap per read; each use is a
  `GRANT_USED` journal line and each withheld read an `ACCESS_DENIED` line, both carrying the
  reader's authority (`MemoryStore.journalRead`). Memories no agent owns, and the user the agents act
  for, are unaffected. REST store and search requests take an optional `agentId` (the agent becomes
  the principal; a write is scoped to it). Configured by `memory.server.isolation.*`, all off by
  default; `/api/v1/config` reports `isolationPolicy`. Conformance table in
  `docs/agent-isolation.md`.
- Per-principal scope attachments (W3.2, #23): `AccessMode` (READ_ONLY, READ_WRITE) and an
  `Attachments` registry in `SecuredMemoryStore`. A principal attached read-only to a scope has
  every write refused at the store (`ReadOnlyAttachmentException` on admit, supersede and both
  invalidates; facade promotion checks it too, because promotion writes through the engine). An
  attachment can be narrowed but never widened (`AttachmentWideningException`). Facade
  `Memory.attach(...)`; REST `POST/GET /api/v1/attachments` (403 on a read-only write, 409 on
  widening); MCP reports the refusal as text; `/api/v1/config` reports `attachments`. A principal
  with no attachment is governed by the access policy exactly as before. Conformance runs on the
  embedded and the vectors index (`AttachmentConformanceTest`).
- Content-hash write preconditions (W3.3, #24): optimistic concurrency for many writers on one
  store. `MemoryStore.supersede(scope, id, expectedHash, replacement, ...)` closes the old version
  and admits the replacement in one step under the write lock, only if the old one is still at the
  expected hash; the old version names its replacement under `supersededBy`. A stale hash throws
  `StaleWriteException` with the current head's hash and id (followed along `supersededBy`, so a
  losing writer learns the winner's hash), writes nothing, and journals a new `CONFLICT` line.
  A conditional `invalidate` does the same for retirement. Facade: `Memory.supersede(...)` and
  `invalidate(..., expectedHash)`; `SecuredMemoryStore` checks write permission on the replaced
  memory and the replacement's write authority. REST: a memory's content hash is its `ETag`; `PUT`
  and `DELETE` honour `If-Match`, a stale one is 412 carrying the current hash as the `ETag`. The
  REST update was an invalidate followed by a separate write, so two concurrent updates could both
  succeed; it is now the atomic supersede, with or without `If-Match`.
- Write authority and per-scope write policy (W3.1, #22). Every write carries a `WriteAuthority`
  (HUMAN, HOOK, VERIFIER, AGENT, AGENT_TOOL, FILE_EDIT, PIPELINE, IMPORT, CONSOLIDATION) on its
  metadata; `AdmissionDecision.authority()` and every journal line report it (`"authority"`,
  `UNSPECIFIED` only for internal writes below the secured surface). `SecuredMemoryStore` refuses a
  write without one (`MissingWriteAuthorityException`), so each surface stamps its own: REST takes
  the new required `MemoryRequest.authority` (missing or unknown: 400, refused before fact
  extraction runs), MCP stamps AGENT_TOOL, trunks and facade consolidation stamp CONSOLIDATION,
  session promotion stamps AGENT unless the extractor declared another. A `WritePolicy` per scope
  (`memory.server.admission.policy.may-admit`, `.may-supersede`, `.scopes` as
  `tenant/scope=ADMIT/SUPERSEDE;...`; ALL/ALL by default, which every measurement used) decides who
  may admit and who may supersede: a refused write is the new `AdmissionDecision.Refused`, a 403 and
  a `REFUSED` journal line, and nothing is stored; a write that may admit but not supersede is the
  new `SupersessionDenied`, stored beside the incumbent, which keeps its validity. `/api/v1/config`
  reports `admissionPolicy`. The content hash ignores the authority key: the same text from two
  writers is one memory. A REST authority is declared by the caller, so it is as trustworthy as the
  caller's authentication. Harness clients send `IMPORT` (trunks `CONSOLIDATION`).
- mem0 OSS calibration harness (W1.10, #81): `memory-bench/external/mem0/` builds mem0's own OSS
  benchmark stack at the commits behind its published OSS LongMemEval rows (mem0 `a6130c5`,
  memory-benchmarks `edcd6f1`, Python dependencies resolved as of the run date, Qwen3-Embedding-0.6B
  in TEI, Qdrant 1.17.1) and records every OpenAI response's usage. `external_memory.py` carries an
  external system's extracted memories as retrieval unit `memory`: `run_longmemeval.py
  --retrieval-unit memory` reads the top k oldest-first in date blocks, `run_locomo.py
  --retrieval-from ... --retrieval-unit memory` reads them in rank order as E113 does.
  `mem0_calibration.py convert` turns mem0's runner output into a retrieval log; `compare` checks a
  run against the committed artefact (identical ids, verdict agreement, per type) and exits 1
  outside the frozen tolerance (1.96·√2·SE). Arms `lme-mem0oss-cutoffs`, `locomo-mem0oss-cutoffs`.
  Protocol and decision rules in `benchmark-results/2026-11-02-w1.10-mem0-oss/`.
- Working-memory sessions over REST (W1.5, #10): `POST /api/v1/sessions/{id}/messages` appends a
  turn, `GET /api/v1/sessions/{id}` reads the session (summary, raw turns with their consumed flag,
  budget), `POST .../promote` extracts the unconsumed turns and promotes them into long-term memory
  through admission, `POST .../compact` folds the consumed turns beyond the recent window into the
  summary (409 without a summarizer), `DELETE` clears the session. Settings
  `memory.server.sessions.max-tokens` (8000), `keep-recent` (4) and `auto-compact` (false; on, an
  append that outgrows the budget promotes and compacts as the capture advisor does in-process).
  `/api/v1/config` reports the three settings and five counters (`sessionMessagesAppended`,
  `sessionPromotions`, `sessionRecordsPromoted`, `sessionCompactions`, `sessionMessagesFolded`), so
  a long-session arm reads "compaction fired" from the server. `TurnExtractor` (memory-core) is the
  model-free extractor behind promotion: each user or assistant turn becomes one episodic memory.
- `memory-bench/harness/run_longmemeval.py --retrieval-from <jsonl> --retrieval-unit session|turn`:
  reads another system's retrieval log in LongMemEval's own format and runs it under this arm's
  reader, reading prompt, judge and floor (the benchmark's flat-session / flat-turn branches), so a
  leader is compared under one protocol. `mempalace_raw_retrieval.py` is our implementation of
  MemPalace's raw session retrieval (read at source) with a question-by-question comparator against
  its committed result file; arms `lme-mempalace-k5.json` and `lme-mempalace-k10.json`.
  Measured 2026-11-02 (E114, `benchmark-results/2026-11-02-w1.4-leader-calibration/`): the
  retrieval reproduces MemPalace's published 96.6 % R@5 exactly (500 of 500 questions identical);
  under E112's reader, prompt, judge and floor it scores 71.60 ± 0.80 at five sessions (≈ 13.6k
  tokens) and 70.53 ± 1.15 at ten (≈ 26.0k tokens, the budget E112 read), against our 68.07 ± 0.42
  — a published null for our turn-level retrieval unit on this benchmark.
- `memory-bench/harness/run_locomo.py`: LoCoMo-10 under the benchmark's own reading prompt, scored
  two ways — LoCoMo's Porter-stemmed token F1 with its per-category rules (`locomo_scoring.py`,
  re-implemented and cross-checked against the clone) and the Mem0 paper's LLM judge
  (`locomo_upstream/mem0/llm_judge.py`, Apache-2.0, verbatim; categories 1–4; alias pinned to
  `gpt-4o-mini-2024-07-18`). `locomo_protocol.py build` generates `locomo_protocol.json` from the
  parsed sources; LoCoMo's own code and data are CC BY-NC 4.0 and stay outside the repository
  (`locomo_upstream/PROVENANCE.md`). Every category reported separately; `--floor` is the no-memory
  arm. Arms `locomo-judged.json`, `locomo-judged-k10.json`, `locomo-floor.json`; `replicates.sh
  prepare` installs `nltk` and `regex` for the scorer. Measured 2026-11-01 (E113,
  `benchmark-results/2026-11-01-w1.3-locomo-judged/`): Mem0-judge accuracy 74.87 ± 0.34 at n=3
  against a floor of 25.78; LoCoMo F1 46.15 ± 0.25 against 19.21; open-domain is the weak category.
  `MemoryServerClient.healthy()` now retries for a minute: a replicate died on a single probe sent
  during server warm-up.
- `memory-bench/harness/run_longmemeval.py`: LongMemEval-S judged accuracy under the benchmark's own
  protocol, read at source and not retyped. `longmemeval_upstream/` holds the benchmark's
  `evaluate_qa.py`, `print_qa_metrics.py` and `run_generation.py` verbatim (commit 9e0b455f, MIT,
  digests in `PROVENANCE.md`); `lme_protocol.py build` generates `lme_protocol.json` from the parsed
  source — the six judge templates, the reading prompts, the session-block format, the completion
  parameters, the metric definitions — and `lme_protocol.py check` fails when they disagree. The arm
  ingests each question's history through the server (user turns only, as the benchmark's turn index
  does, with the session date as `occurredAt`), retrieves top-k, expands hits to rounds, reads with
  the step-by-step prompt by the pinned reader, judges with `gpt-4o-2024-08-06` under the per-type
  prompt, and reports per-type, task-averaged, overall and abstention accuracy as **judged accuracy**,
  never beside the E5 recall numbers. `--floor` is the no-memory arm under the benchmark's own
  no-retrieval prompt. Hypotheses are also written in the benchmark's jsonl so its own `evaluate_qa.py`
  can judge them independently. Model ids are dated snapshots; each response's model is counted.
  Measured 2026-11-01 (E112, `benchmark-results/2026-11-01-w1.2-longmemeval-judged/`): judged
  accuracy 68.07 ± 0.42 at n=3 against a no-memory floor of 5.80, with the benchmark's own judge
  agreeing on 100 of 100 sampled labels.
- `memory-bench/vps`: arms `lme-s-judged.json` and `lme-s-floor.json`; `replicates.sh` learns
  `harness_script`, `competency_flag`, `preflight: false`, `server: false` and `--extra "<args>"`
  (smokes without a second arm file); `summarize_replicates.py` is metric-aware (SubEM/F1 for
  MemoryAgentBench arms, judged accuracy / task-averaged with a per-type table for judged arms) under
  generic `score_*` keys, and the W0 summaries are regenerated under them unchanged in value.
- `memory-bench/vps/replicates.sh` and `summarize_replicates.py`: run one arm n times on a prepared
  box — a fresh server process per replicate, the arm's `require` keys asserted against `/config`
  before each, `preflight.py` with the pinned reader, the harness through `runarm.sh`, every
  replicate's evidence copied off the box — and summarise: per-run SubEM/F1, mean, sample sd, 95%
  Student t-interval, per-sample table, with jar sha256, commit, prompt, reader (as asked and as
  served) and box type beside each run. The manifest records what was requested, so a replicate that
  dies is MISSING in the table and the exit code, never dropped from the mean; one with failed
  questions is DAMAGED and kept out of it. Arms are data (`memory-bench/vps/arms/*.json`); the
  headline conflict-resolution arm is `cr-headline-deployable.json`. `--from <dir>` summarises runs
  already on disk, and `benchmark-results/2026-10-31-w0-rebaseline/replicates.json` reproduces W0's
  table from its committed result files. See `memory-bench/vps/REPLICATES.md`.
- `memory-bench`: each row of `individual_results` carries the sample's `source` beside its
  shard-local `sample_idx`, so per-sample tables can be labelled and joined across shards.
- `memory-server`: `/api/v1/config` reports what the vendor actually served beside what was pinned:
  `factsModelResolved`, `rerankModelResolved` and `summarizerModelResolved` carry the `model` field
  of the latest response (empty until a call has been made), `factsResponseMismatches`,
  `rerankResponseMismatches` and `summarizerResponseMismatches` count responses that named a
  different id than the pin, and `factsCallFailures` counts extraction calls that failed — under
  the default failure policy those documents are stored whole and nothing else says so.
  `summarizerModel` is reported when that stage is on. `LlmFactExtractor`, `OpenAiSummarizer` and
  `OpenAiReranker` expose the same through `model()`, `resolvedModel()` and
  `responseModelMismatches()`.
- `memory-bench`: result JSON from `run_memory_bench.py` carries `reader_model` (as asked for) and
  `reader_models_resolved` (the `response.model` of every completion, counted), refreshed at every
  checkpoint, plus `server_config_after`, the server's `/config` read again when the run ends; the
  run prints a banner when the reader or the extractor drifted from its pin or when any extraction
  call failed. `run_hipporag.py` and `run_longcontext.py` carry the two reader fields. `preflight.py`
  gains stage 1b — one one-token completion proving the vendor serves the pinned reader under that
  name — and, after it has stored a sample, reads the server's `factsModelResolved`,
  `factsResponseMismatches` and `factsCallFailures` back, so a misspelled snapshot or a revoked key
  is a refusal in minutes and not a chunks arm reporting `facts=true` for hours; `--require` keys
  ending in `Resolved` are asserted at that point.
- `memory-api`: `RetrievalSettings` gathers the tunable parts of retrieval — similarity floor,
  relevance-versus-recency weight, over-fetch — so they can be set and measured rather than compiled
  in.
- `memory-bench`: a retrieval sweep that measures recall@k, MRR, and false answers across settings
  on a labelled corpus, so knobs can be chosen from evidence. Results in `benchmark-results/`.
- Tests exercise the whole pipeline on vectors from a real in-process model: a query sharing no
  words with a memory retrieves it, exact identifiers still resolve through the keyword index, and
  embedding is deterministic. They skip when the model is unavailable, so an offline build stays
  green.
- `memory-api`: `Embedder` — the seam between memory text and the vectors an index stores, so a
  local model, a hosted API, or a test double are interchangeable without the engine knowing which
  it has.
- `memory-inference`: `ModelJarsEmbedder`, backed by a model resolved from the classpath and run in
  this process. Batches through the backend so re-embedding a whole store is one model call rather
  than one per memory, reports its dimension without a probe embedding, and names the model whose
  vectors an index holds.
- `memory-core`: `MaximalMarginalRelevance` — re-orders ranked candidates to trade a little
  relevance for variety, so a result set is not several phrasings of the same memory. Relevance is
  taken from a candidate's rank rather than its score, so selection is unaffected by the scale
  fusion happens to produce, and a candidate with no indexed vector is treated as maximally
  different rather than dropped.
- `memory-api`: `VectorIndex.vectorOf` returns an indexed embedding, unit-length and copied, so a
  diversity re-rank can compare candidates to each other rather than to the query.
- `memory-core`: recall re-ranks by recency as well as relevance, so of two equally relevant
  memories the fresher and more recently used one comes first, while relevance still dominates.
- `memory-core`: semantically unrelated memories are excluded from hybrid ranking rather than
  padded into it, so an uninformative retriever cannot cancel a real signal from the other.
- Tests pin the verbatim-recall invariant: the original memory text is always recoverable exactly
  and findable by its exact tokens, so structure is only ever added alongside the raw memory rather
  than substituted for it.
- `memory-core`: hybrid recall. `MemoryStore.recall` accepts a query's text alongside its embedding
  and fuses semantic and lexical results by reciprocal rank, so a memory both retrievers rank well
  outranks one a single retriever is confident about. Each retriever contributes more candidates
  than are returned, so a memory ranked highly by only one still surfaces. Falls back to semantic
  retrieval when no lexical index is configured.
- `memory-api`: `Tokenizer` — pluggable word tokenization for lexical retrieval, defaulting to
  Unicode UAX #29 segmentation via the JDK's `BreakIterator`. Keeps decimals and contractions whole
  and segments Japanese, all of which naive splitting on non-alphanumerics gets wrong. Stemming,
  stop-words, or dictionary segmentation are supplied by passing a different tokenizer. Distinct
  from the subword tokenization an embedding model performs, which belongs with the model.
- `memory-api`: `TextIndex` — the lexical-retrieval SPI, the half of hybrid search that finds exact
  tokens embeddings miss. As with `VectorIndex`, memories are indexed with their record so a filter
  can be evaluated in the implementation's own engine.
- `memory-store-embedded`: `Bm25TextIndex`, scoring with Okapi BM25 — term saturation so a rambling
  memory does not outrank a precise one, and length normalisation so a short exact match beats the
  same phrase buried in a transcript. Tokenization is delegated to a `Tokenizer`.
- `memory-core`: `MemoryStore.erase` — irreversible erasure of a subject's memories, returning an
  `ErasureCertificate` recording what was covered, when, how, and on whose request. Distinct from
  `forget` and `invalidate`, which are relevance operations that keep history answerable. Erasure
  acts on the whole segment; narrowing a scope to an agent or session does not narrow it.
- `memory-api`: invalidation records evidence rather than a timestamp. `InvalidationClaim` carries
  when a memory stopped being true, why (`InvalidationReason`), what caused it, and on whose
  authority; `TemporalValidity` accumulates claims and derives the end of the validity window as the
  earliest of them. Claims merge in any order to the same window, and a later claim cannot reopen
  what an earlier one closed.
- `memory-api`: memories carry a `MemoryScope`. Isolation is enforced by the engine at the segment,
  so a recall cannot reach another tenant's memories even with an unscoped filter, and identifiers
  may repeat across tenants without colliding. Agent and session record who wrote a memory rather
  than who may read it, so agents serving the same subject share what they learn. `contentHash()`
  covers the segment, closing the cross-tenant deduplication leak.
- `memory-api`: `MemoryRecord.strength()` is derived from the access count rather than stored.
  Recording a recall and strengthening a memory are the same event; storing both stored one fact
  twice.
- `memory-api`: `MemoryScope` — tenant and scope, optionally narrowed to an agent or session.
  `(tenantId, scopeId)` is the segment: the storage prefix, commit unit, routing key, cache-residency
  unit, residency boundary, and encryption boundary. Agent and session filter within a segment
  rather than partitioning it, so agents serving the same subject share one working set.
- `memory-api`: `VectorIndex.commit()` returns a `CommitResult` carrying the published generation
  instead of nothing, so a reader can tell whether it is behind. Generations advance by one per
  commit and never repeat.
- `memory-core`: `ReciprocalRankFusion` — combines ranked result lists by summing reciprocal ranks,
  so a vector similarity and a keyword relevance can be merged without pretending their scores are
  comparable. Ties break on identifier, making fused orderings reproducible.
- `memory-core`: `MemoryStore` — the memory engine composing a record store and a vector index:
  `remember` (record + embedding), `get`, `recall` (semantic search under a `MemoryFilter`, nearest
  first), `invalidate` (close a validity window without deleting history), and `forget` (outright
  removal). Retrieval records the access and strengthens the returned memories; the records handed
  back are the memories as they were, with the bookkeeping as a side effect. No wall clock is read:
  every operation that needs "now" takes it as a parameter.
- `memory-api`: `VectorIndex.upsertRecord` — refreshes an indexed memory's filterable attributes
  without re-supplying its embedding, for changes that alter a record but not its meaning (access
  recorded, importance rescored, validity closed).
- `memory-core`: `MemoryRecordCodec` — encodes a memory record to and from the text a document
  store holds. Fields are length-prefixed, so no value needs escaping and content that mimics the
  encoding cannot be mistaken for a delimiter; a leading format version allows a later format
  without misreading existing data. No serialization dependency.
- `memory-api`: `VectorIndex` — the semantic-retrieval SPI. Memories are indexed with their record,
  not just an identifier, so an implementation can keep the attributes a `MemoryFilter` constrains
  beside the vector and evaluate the filter in its own engine; however it is evaluated, the result
  must agree with `MemoryFilter.matches`. `ScoredId` carries a retrieval candidate.
- `memory-store-embedded`: `BruteForceVectorIndex`, an exact cosine-similarity index — the default
  for small stores and the oracle an approximate index is measured against. Vectors are normalised
  on write and copied, filters are applied before ranking so a filtered-out memory never consumes a
  result slot, and ties break on identifier so searches are deterministic. Verified by
  `VectorIndexContract`.
- `memory-api`: `MemoryFilter` — a conjunctive retrieval predicate over type, bi-temporal slice
  (`validAt`/`knownAt`/`asOf`), minimum importance, and exact metadata matches. Its `matches`
  method is the reference semantics a store must agree with when it evaluates the filter in its own
  engine, so a pushed-down predicate can be tested against it.
- `memory-api`: `DocumentStore` — the keyed-document SPI (put, TTL put, `putIfAbsent`
  compare-and-set, get, delete, prefix scan) that backs memory records, sessions, and derived
  artifacts. Synchronous; implementations supply their own time source so expiry is deterministic.
- `memory-store-embedded`: `InMemoryDocumentStore`, the default implementation over a sorted
  concurrent map — lazy expiry with explicit `purgeExpired()` reclamation, range-view prefix scans,
  injected clock. Verified by `DocumentStoreContract`, a reusable contract test any implementation
  can extend to prove conformance in-JVM, with no external service.
- `memory-api`: `Relation` — a bi-temporal subject-predicate-object fact with an edge weight for
  graph ranking. `subjectPredicateKey()` groups contradictions (same subject+predicate, different
  object) using an unambiguous unit-separator key; immutable `invalidate`/`withWeight`. 100% test
  coverage.
- `memory-api`: domain model — `MemoryRecord`, the immutable central entity (content, string
  metadata, bi-temporal validity, access tracking, `importance`, and `strength`), and `MemoryType`,
  which names the seven built-in types. A memory's type is an **open string identifier**, so a
  third party can register a domain-specific type without changing core. `contentHash()` is a
  SHA-256 digest over content fields only (type, content, metadata; never timestamps or access
  state) for exact deduplication. `withAccess` also grows retention strength. The embedding vector
  is held in the vector index keyed by id, not in the record.
- `memory-api`: dual-decay recency scoring — `HalfLifeDecay` (an exponential time-decay primitive,
  `2^(-age/halfLife)`) and `RecencyModel`, which blends freshness (age since creation) and novelty
  (age since last access) and combines the result with semantic similarity. Deterministic: all
  times, including "now", are supplied by the caller. 100% test coverage.
- `memory-api`: `TemporalValidity` — a bi-temporal validity window over two half-open timelines
  (valid time and transaction time), with point-in-time predicates (`isValidAt`, `wasKnownAt`,
  `holdsAt`) and immutable `invalidate`/`supersede` transitions for closing a window without
  deleting history. 100% test coverage.
- Gradle multi-module scaffold (Gradle 9.4.1, Java 25 toolchain): `memory-api`, `memory-core`,
  `memory-store-vectors`, `memory-store-graph`, `memory-store-embedded`, `memory-inference`,
  `memory-security`, `memory-mcp`, `memory-spring-ai`, `memory-langchain4j`, `memory-server`,
  `memory-bench`. Each module contains only its package declaration.
- Quality tooling wired at root and every source-bearing module: Spotless (google-java-format
  1.35.0) with Apache license headers, SpotBugs 6.4.4, JaCoCo, and the MFCQI 0.7.0 plugin.
  JaCoCo (0.80 floor) and MFCQI (0.85 hard gate) are configured; enforcement attaches once
  modules carry executable code.
- `JavaCompile` runs with `-Werror -Xlint:all`; test and run tasks add `jdk.incubator.vector`.
- Apache-2.0 `LICENSE` and `NOTICE`.
