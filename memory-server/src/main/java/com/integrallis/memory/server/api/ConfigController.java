/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.server.api;

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.inference.LocalReranker;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.consolidation.LocalSummarizer;
import com.integrallis.memory.server.consolidation.OpenAiSummarizer;
import com.integrallis.memory.server.extraction.LlmFactExtractor;
import com.integrallis.memory.server.extraction.LocalFactExtractor;
import com.integrallis.memory.server.provenance.ServerConstruction;
import com.integrallis.memory.server.rerank.OpenAiReranker;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * What this server actually has switched on, asked of the server rather than assumed of it.
 *
 * <p>This exists because of a measurement that cost about five hours of a benchmark box and two
 * thousand model calls and measured nothing. A bench box was provisioned with a jar built before
 * the reranker existed. The arm was switched on by substituting {@code -DMEMORY_RERANK=true} into a
 * start script — which sets a property and proves nothing — and a jar that has never heard of a
 * property cannot fail on it. Both arms ran identically, and nothing said so, because {@link
 * RetrievalSettings#describe()} does not mention the reranker and the two boot logs were therefore
 * byte-identical.
 *
 * <p>The lesson is not "read the logs more carefully". It is that <b>a stale artifact cannot report
 * a feature it does not contain</b>, so the check has to be made by the caller against a positive
 * statement from the server, before the run rather than after it. A harness arm that requires
 * reranking asks for this document and refuses to start unless it says so; against a jar too old to
 * serve this endpoint at all, the request 404s and the arm still refuses. Either way the failure
 * arrives in seconds instead of hours, and it arrives as a failure rather than as a number.
 */
@RestController
@RequestMapping("/api/v1")
public class ConfigController {

  /** The namespace a request without one is stored under, as on the memories API. */
  private final RetrievalSettings retrieval;

  private final TypeRegistry types;
  private final String embedder;
  private final SessionCounters sessionCounters;
  private final int sessionMaxTokens;
  private final String contextPacking;
  private final int contextBudgetTokens;
  private final int sessionKeepRecent;
  private final boolean sessionAutoCompact;
  private final int embedderWorkers;
  private final boolean rerank;
  private final com.integrallis.memory.server.StageModels models;
  private final int rerankOverFetch;
  private final boolean facts;
  private final boolean canonicalPredicates;
  private final String vocabulary;
  private final boolean summarizer;
  private final boolean consolidation;
  private final FactExtractor factExtractor;
  private final ObjectProvider<Summarizer> summarizers;
  private final ObjectProvider<Reranker> rerankers;
  private final String dataDir;
  private final String journalFile;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.profile.MemoryProfile profile;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.profile.ProfileOverrides profileOverrides;

  /** The HTTP surfaces served (#36), as {@code SurfaceGate} enforces them. */
  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.profile.MemoryProfile.Surfaces surfaces;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.access.ApiAccess access;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.access.IdentityResolver identity;

  @org.springframework.beans.factory.annotation.Autowired
  private ObjectProvider<com.integrallis.memory.api.admission.TypedDecisionGate> decisionGates;

  /** Each local chat stage's context bound (models#392). */
  @org.springframework.beans.factory.annotation.Autowired
  private ObjectProvider<com.integrallis.memory.server.LocalContextBounds> localContextBounds;

  /** {@code memory.server.testing.*}: test infrastructure, reported so it cannot hide. */
  @org.springframework.beans.factory.annotation.Autowired
  private ObjectProvider<com.integrallis.memory.server.ChatReplayWiring.Settings> chatReplay;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.InferenceBudget localInferenceBudget;

  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.access.ApiAccessConfiguration.Bind bind;

  /** The DNS rebinding check on every route (#678), for the origins and hosts it admits. */
  @org.springframework.beans.factory.annotation.Autowired
  private com.integrallis.memory.server.access.HostOriginFilter hostOrigin;

  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<
          com.integrallis.memory.server.access.RouteCredentials>
      delegatedCredentials;

  /** MCP over HTTP (#46), present only while {@code memory.server.mcp.enabled} mounts it. */
  @org.springframework.beans.factory.annotation.Autowired
  private ObjectProvider<com.integrallis.memory.server.mcp.McpHttpEndpoint> mcpEndpoint;

  /** {@code memory.server.storage.*} (#61), for the locations the floor itself does not know. */
  @org.springframework.beans.factory.annotation.Autowired
  private ObjectProvider<com.integrallis.memory.server.ObjectStorage.Settings> objectStorage;

  /**
   * The object-store floor (#61) as {@code storage.*}: the settings' locations (never a credential:
   * there is no credential property to report) and, when on, what the floor serving the memory
   * reports of itself (prefix, generation, whether this boot restored from the bucket, the restore
   * time, commit counts and the last commit error). {@code storage.backend=none} when off.
   */
  private void putStorage(Map<String, String> config) {
    var storage = memory.durableStorage();
    if (storage.isEmpty()) {
      config.put("storage.backend", "none");
      return;
    }
    objectStorage
        .getIfAvailable(com.integrallis.memory.server.ObjectStorage.Settings::none)
        .describe()
        .forEach((key, value) -> config.put("storage." + key, value));
    storage.get().describe().forEach((key, value) -> config.put("storage." + key, value));
  }

  private final ObjectProvider<com.integrallis.memory.server.consolidation.ConsolidationService>
      consolidationService;
  private final boolean erasureEnabled;
  private final ErasureAuthority erasureAuthority;
  private final com.integrallis.memory.facade.Memory memory;
  private final com.integrallis.memory.api.provenance.TrustPolicy trustPolicy;
  private final com.integrallis.memory.server.access.TrustCredentials trustCredentials;
  private final com.integrallis.memory.server.access.TrustAudit trustAudit;

  @org.springframework.beans.factory.annotation.Autowired private OkfImportLimits okfLimits;

  @org.springframework.beans.factory.annotation.Autowired private RequestSizeLimit requestSizeLimit;

  @org.springframework.beans.factory.annotation.Autowired
  private ProjectionWriteBackSwitch projectionWriteBack;

  private final com.integrallis.memory.server.trunk.TrunkService trunks;

  @SuppressWarnings("checkstyle:ParameterNumber")
  public ConfigController(
      RetrievalSettings retrieval,
      TypeRegistry types,
      SessionCounters sessionCounters,
      @Value("${memory.server.sessions.max-tokens:8000}") int sessionMaxTokens,
      @Value("${memory.server.context.packing:greedy}") String contextPacking,
      @Value("${memory.server.context.budget-tokens:0}") int contextBudgetTokens,
      @Value("${memory.server.sessions.keep-recent:4}") int sessionKeepRecent,
      @Value("${memory.server.sessions.auto-compact:false}") boolean sessionAutoCompact,
      @Value("${memory.server.embedder:gemma}") String embedder,
      @Value("${memory.server.embedder-workers:0}") int embedderWorkers,
      @Value("${memory.server.rerank.enabled:false}") boolean rerank,
      com.integrallis.memory.server.StageModels models,
      @Value("${memory.server.rerank.over-fetch:3}") int rerankOverFetch,
      @Value("${memory.server.facts.enabled:false}") boolean facts,
      @Value("${memory.server.facts.canonical-predicates:true}") boolean canonicalPredicates,
      @Value("${memory.server.facts.vocabulary:}") String vocabulary,
      @Value("${memory.server.summarizer.enabled:false}") boolean summarizer,
      @Value("${memory.server.consolidation.enabled:false}") boolean consolidation,
      @Value("${memory.server.data-dir:}") String dataDir,
      @Value("${memory.server.audit.journal:}") String journalFile,
      ErasureSwitch erasureSwitch,
      ErasureAuthority erasureAuthority,
      com.integrallis.memory.facade.Memory memory,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      com.integrallis.memory.server.access.TrustCredentials trustCredentials,
      com.integrallis.memory.server.access.TrustAudit trustAudit,
      com.integrallis.memory.server.trunk.TrunkService trunks,
      FactExtractor factExtractor,
      ObjectProvider<Summarizer> summarizers,
      ObjectProvider<Reranker> rerankers,
      ObjectProvider<com.integrallis.memory.server.consolidation.ConsolidationService>
          consolidationService) {
    this.consolidationService = consolidationService;
    this.erasureEnabled = erasureSwitch.enabled();
    this.erasureAuthority = erasureAuthority;
    this.memory = memory;
    this.trustPolicy = trustPolicy;
    this.trustCredentials = trustCredentials;
    this.trustAudit = trustAudit;
    this.trunks = trunks;
    this.retrieval = retrieval;
    this.types = types;
    this.embedder = embedder;
    this.sessionCounters = sessionCounters;
    this.sessionMaxTokens = sessionMaxTokens;
    // Parsed by the same rule the Memory bean applies, which refuses to start on a bad value.
    this.contextPacking =
        com.integrallis.memory.server.MemoryServerConfig.contextStrategy(contextPacking)
            .configName();
    this.contextBudgetTokens =
        com.integrallis.memory.server.MemoryServerConfig.contextBudget(contextBudgetTokens);
    this.sessionKeepRecent = sessionKeepRecent;
    this.sessionAutoCompact = sessionAutoCompact;
    this.embedderWorkers = embedderWorkers;
    this.rerank = rerank;
    this.models = models;
    this.rerankOverFetch = rerankOverFetch;
    this.facts = facts;
    this.canonicalPredicates = canonicalPredicates;
    this.vocabulary = vocabulary;
    this.summarizer = summarizer;
    this.consolidation = consolidation;
    this.factExtractor = factExtractor;
    this.summarizers = summarizers;
    this.rerankers = rerankers;
    this.dataDir = dataDir;
    this.journalFile = journalFile;
  }

  /**
   * Where a model-backed stage runs (#134), read off the bean that serves it when the stage is on:
   * {@code hosted} for the hosted client, the local model's own route ({@code modeljars/<backend>
   * ...}) for a local one, {@code absent} when no bean serves it, and {@code custom <class>} for
   * anything else a deployment installed. When the stage is off nothing serves it, and the route
   * its setting selects is reported with {@code (off)}: {@code modeljars (off)} or {@code hosted
   * (off)} (#201), so the default's locality is visible before anyone switches a stage on.
   *
   * @param on whether the stage is switched on
   * @param configured the stage's model setting
   * @param stage the bean serving it, or {@code null}
   * @return the route as reported on {@code /api/v1/config}
   */
  static String route(
      boolean on, com.integrallis.memory.inference.ModelRef configured, Object stage) {
    if (!on) {
      return configured.route() + " (off)";
    }
    return switch (stage) {
      case null -> "absent";
      case LlmFactExtractor _, OpenAiReranker _, OpenAiSummarizer _ -> "hosted";
      case LocalFactExtractor local -> local.route();
      case LocalReranker local -> local.route();
      case LocalSummarizer local -> local.route();
      default -> "custom " + stage.getClass().getName();
    };
  }

  /** The id a stage's model answers to: the vendor's id when hosted, the coordinate when local. */
  static String pinned(com.integrallis.memory.inference.ModelRef model) {
    return model.local() ? model.configured() : model.id();
  }

  /**
   * Every switch that changes what a measurement means, flat and machine-readable.
   *
   * <p>Flat and string-keyed on purpose: a harness asserts {@code rerank=true} without needing to
   * know this class, and a new switch becomes assertable by appearing here.
   *
   * @param namespace the scope's namespace, as on the memories API; {@code default} when absent
   * @param userId when given, the scope whose stored construction is added under {@code
   *     scopeConstruction.*} (#55)
   * @return every reported setting
   */
  @GetMapping("/config")
  public ApiResponse<Map<String, String>> config(
      @RequestParam(name = "namespace", required = false) String namespace,
      @RequestParam(name = "userId", required = false) String userId) {
    var config = new LinkedHashMap<String, String>();
    config.put("build", ServerConstruction.buildVersion());
    // The source commit (#55): the version above is a SNAPSHOT string shared by every build.
    config.put("buildCommit", ServerConstruction.buildCommit());
    // Who can reach this server and what they must present (#187): the listen address, the auth
    // mode, where the token came from (a file path or the property name, never the token), and any
    // route family that checks its own deployment credentials instead.
    config.put("bind", bind.address());
    // What a request's Origin and Host must match (#678): the loopback patterns, the bind address
    // and memory.server.allowed-origins / allowed-hosts. "unchecked": a wildcard bind with no
    // allowed-hosts, where the server cannot know the names it is reached by.
    config.put("allowedOrigins", String.join(",", hostOrigin.allowedOrigins()));
    config.put(
        "allowedHosts",
        hostOrigin.allowedHosts().isEmpty()
            ? "unchecked"
            : String.join(",", hostOrigin.allowedHosts()));
    config.put("auth", access.mode());
    config.put("authTokenSource", access.tokenSource());
    var delegated = new StringBuilder();
    delegatedCredentials
        .orderedStream()
        .forEach(
            family ->
                delegated
                    .append(delegated.isEmpty() ? "" : ", ")
                    .append(family.prefix())
                    .append("** by ")
                    .append(family.credentials()));
    config.put("authDelegated", delegated.isEmpty() ? "none" : delegated.toString());
    // Credential identity (#458 S1): what a request's identity rests on, the principals file read
    // when it rests on a credential, and who this request's credential resolved to (never its
    // secret): "asserted" when each request names its own principal.
    config.put("identity", identity.identity());
    config.put(
        "identityPrincipalsFile",
        identity.principals().map(f -> f.file().toString()).orElse("none"));
    // Why the last change to the principals file did not load, until one loads (it fails closed).
    config.put(
        "identityReloadError", identity.principals().flatMap(f -> f.reloadError()).orElse("none"));
    var caller = com.integrallis.memory.server.access.RequestIdentity.current().binding();
    config.put("callerPrincipal", caller.principal().orElse("asserted"));
    config.put("callerKeyId", caller.keyId().orElse("none"));
    config.put("callerTenants", String.join(",", new java.util.TreeSet<>(caller.tenants())));
    // MCP over HTTP (#46): whether the Streamable HTTP endpoint is mounted, where, and how many
    // sessions are open server-wide (a count naming nobody, like attachments and the session
    // counters; bounded by memory.server.mcp.max-sessions).
    var mcp = mcpEndpoint.getIfAvailable();
    config.put("mcp", String.valueOf(mcp != null));
    config.put(
        "mcpEndpoint",
        mcp != null ? com.integrallis.memory.server.mcp.McpHttpEndpoint.PATH : "none");
    config.put("mcpSessions", String.valueOf(mcp == null ? 0 : mcp.sessions()));
    config.put("retrieval", retrieval.describe());
    config.put("graphHops", String.valueOf(retrieval.graphHops()));
    config.put("narrateExpansion", String.valueOf(retrieval.narrateExpansion()));
    config.put("profileCapTokens", String.valueOf(retrieval.profileCapTokens()));
    config.put("profileCadence", String.valueOf(retrieval.profileCadence()));
    // #71/#12: the fusion algorithm; #391: the intent gate the store actually has installed.
    config.put("fusion", retrieval.fusionType().name().toLowerCase(java.util.Locale.ROOT));
    // #68 and #71: the further fusion inputs, each a switch.
    config.put("temporalWindow", String.valueOf(retrieval.temporalWindow()));
    config.put("entityBoost", String.valueOf(retrieval.entityBoost()));
    // #390: the occupancy quota on untrusted results; 1.0 is off.
    config.put("trustQuota", String.valueOf(retrieval.trustQuota()));
    // #844: hybrid recall's fused-score re-rank window; 0 is off.
    config.put("fusedRerankWindow", String.valueOf(retrieval.fusedRerankWindow()));
    // #12: adaptive fusion's gate as recalls exercised it, read from the store that fuses:
    // fusion.gate (the rule, or off), and under adaptive the fusion, zeroed-channel and all-flat
    // counts. Counts only: a recall's scores belong to whoever recalled (review of #600).
    memory
        .engine()
        .fusionGate()
        .forEach(
            (key, value) ->
                config.put(key.equals("gate") ? "fusion.gate" : "fusion.gate." + key, value));
    config.put(
        "intentGate",
        memory
            .engine()
            .intentClassifier()
            .map(
                c ->
                    c instanceof com.integrallis.memory.core.inference.HeuristicIntentClassifier
                        ? "heuristic"
                        : c.getClass().getName())
            .orElse("off"));
    config.put("embedder", embedder);
    // The pool size the setting resolves to, not the setting: 0 means auto (#240).
    config.put(
        "embedderWorkers",
        String.valueOf(
            com.integrallis.memory.server.MemoryServerConfig.embedderPoolSize(embedderWorkers)));
    // Working-memory sessions (W1.5, #10): the budget and window, and what has fired since start,
    // so an arm reads "compaction fired" from the server rather than inferring it.
    config.put("sessionMaxTokens", String.valueOf(sessionMaxTokens));
    config.put("sessionKeepRecent", String.valueOf(sessionKeepRecent));
    config.put("sessionAutoCompact", String.valueOf(sessionAutoCompact));
    config.put("sessionMessagesAppended", String.valueOf(sessionCounters.messagesAppended.get()));
    config.put("sessionPromotions", String.valueOf(sessionCounters.promotions.get()));
    config.put("sessionRecordsPromoted", String.valueOf(sessionCounters.recordsPromoted.get()));
    config.put("sessionCompactions", String.valueOf(sessionCounters.compactions.get()));
    config.put("sessionMessagesFolded", String.valueOf(sessionCounters.messagesFolded.get()));
    // What working memory dropped without promoting since start (#294), so a loss is a number on
    // this page rather than an absence nobody can see.
    var discards = memory.sessionDiscards();
    config.put("sessionsExpired", String.valueOf(discards.sessionsExpired()));
    config.put("sessionStagedExpired", String.valueOf(discards.stagedExpired()));
    config.put("sessionStagedCleared", String.valueOf(discards.stagedCleared()));
    config.put("sessionStagedOverwritten", String.valueOf(discards.stagedOverwritten()));
    // Task scopes (#292): the outcome gate, and the staged notes each kind of task end discarded.
    config.put("taskOutcomeGate", String.valueOf(memory.taskOutcomeGate()));
    // Packed recall context (#73): the strategy and the ceiling POST /memories/context applies.
    config.put(
        "contextSlices",
        memory
            .contextSlices()
            .map(com.integrallis.memory.api.packing.BudgetSlices::version)
            .orElse("off"));
    memory
        .contextSlices()
        .ifPresent(
            policy -> {
              config.put("contextSlicesClassifier", "heuristic");
              config.put("contextSlicesFallback", policy.fallback());
              config.put("contextSlicesOverflow", String.join(",", policy.overflow()));
              policy
                  .types()
                  .forEach((type, slice) -> config.put("contextSliceType." + type, slice));
              for (var intent : com.integrallis.memory.api.inference.Intent.values()) {
                policy
                    .weights(intent)
                    .forEach(
                        (slice, share) ->
                            config.put(
                                "contextSlice." + intent.name() + "." + slice,
                                String.valueOf(share)));
              }
            });
    var tiers = memory.contextTiers();
    var windows = memory.contextWindowLimits();
    config.put("contextTiers", tiers.enabled() ? "v1" : "off");
    config.put("contextTierEstimator", tiers.enabled() ? "ceil(UTF-16-code-units/4)" : "off");
    config.put("contextTierBudgetScope", "initial-context-only; expansion-is-additional");
    config.put("contextTierSummaries", String.valueOf(tiers.summaries()));
    config.put("contextTierPointers", String.valueOf(tiers.pointers()));
    config.put("contextTierExpand", String.valueOf(tiers.expand()));
    config.put("contextWindowMaximum", String.valueOf(windows.maximum()));
    config.put("contextWindowLifetime", windows.lifetime().toString());
    config.put("contextPacking", contextPacking);
    config.put("contextBudgetTokens", String.valueOf(contextBudgetTokens));
    config.put("sessionStagedFailed", String.valueOf(discards.stagedFailed()));
    config.put("sessionStagedAbandoned", String.valueOf(discards.stagedAbandoned()));
    config.put("sessionStagedUnverified", String.valueOf(discards.stagedUnverified()));
    // Staged memories a segment erasure removed (#300): counted here, never journalled.
    config.put("sessionStagedErased", String.valueOf(discards.stagedErased()));
    config.put("sessionStagedFailedTurn", String.valueOf(discards.stagedFailedTurn()));
    // Staged memories extracted from a turn a framework then hid (#349).
    config.put("sessionStagedHiddenTurn", String.valueOf(discards.stagedHiddenTurn()));
    // Staged memories extracted from a session turn forgotten through
    // DELETE /api/v1/sessions/{id}/messages/{turnId} (#278).
    config.put("sessionStagedForgottenTurn", String.valueOf(discards.stagedForgottenTurn()));
    // The embedder's window is handled, not relayed as a refusal (#65): the policy's name and how
    // often it has been hit, so an arm can report what fraction of its texts were pooled.
    var longTexts = memory.longTexts();
    config.put("longTextPolicy", longTexts.policy());
    config.put("longTextsSplit", String.valueOf(longTexts.splitTexts()));
    config.put("longTextMaxPieces", String.valueOf(longTexts.maxPieces()));
    // Each stage's model is reported whether or not the stage is on (#201): local by default, so
    // what switching a stage on would run -- and whether it would call a vendor -- is a fact on
    // this page rather than an inference from a properties file. The id is the one the stage pins:
    // a hosted model's vendor id without its openai: prefix (what its responses are compared
    // against), a local model's modeljars: coordinate. The route says which of the two it is.
    config.put("rerank", String.valueOf(rerank));
    config.put("rerankModel", pinned(models.rerank()));
    config.put("rerankOverFetch", rerank ? String.valueOf(rerankOverFetch) : "");
    // #289: the difficulty gate acts only with the reranker on, so it is blank when rerank is off
    // (the server refuses a gate without one); 0.0 is the gate off.
    config.put(
        "rerankDifficultyGate", rerank ? String.valueOf(retrieval.difficultyGateThreshold()) : "");
    // What the precision stage did since start: reranked, or skipped by either gate (#289, #391).
    config.put("rerankRuns", String.valueOf(memory.engine().rerankRuns()));
    config.put("rerankSkippedByGate", String.valueOf(memory.engine().rerankSkippedByGate()));
    config.put("rerankSkippedByIntent", String.valueOf(memory.engine().rerankSkippedByIntent()));
    // #478: the deepening cap, and the recalls that stopped at it short of their limit.
    config.put("recallDeepening", String.valueOf(memory.engine().recallDeepening()));
    // #85: the repetition counter (memory.server.admission.repetition-counter) and the scoped
    // forget's selectors, the query among them. Per-type decay is profile.lifecycle.decay, with
    // each type's resulting constants under type.<id>.ttl and type.<id>.forgetting.
    config.put("repetitionCounter", String.valueOf(memory.engine().repetitionCounter()));
    config.put("forgetSelectors", ForgetController.describeSelectors());
    config.put("recallDeepeningCapped", String.valueOf(memory.engine().recallDeepeningCapped()));
    // The policy version a recall manifest records (#519): equal means taken under this policy.
    config.put("recallPolicyVersion", memory.recallPolicyVersion());
    // #503: the claim limit per record, and the claims it refused since start.
    config.put("claimsMaxPerRecord", String.valueOf(memory.engine().maxClaimsPerRecord()));
    config.put("claimLimitRefusals", String.valueOf(memory.engine().claimLimitRefusals()));
    config.put("facts", String.valueOf(facts));
    config.put("factsModel", pinned(models.facts()));
    // Every hosted model id above is a dated snapshot, because the stages refuse to construct on an
    // alias (ModelSnapshots). What the vendor actually served is a separate fact, and it is taken
    // from the responses: the id reported on the latest one, how many responses named a different
    // id than the pinned one, and -- for extraction, whose default failure policy stores the
    // document whole and says nothing -- how many calls failed. All three are empty until a call
    // has been made, which is why preflight reads them again after it has stored a sample. A
    // server that reports facts=true with a misspelled snapshot id otherwise runs for hours as a
    // chunks arm; E26 was the same shape of failure with a reranker that was not in the jar.
    // A local model (#134) has no vendor to disagree with its pin: what answered is the coordinate
    // it was opened by, and the route is the backend and template its qualification selected.
    var hostedExtractor = facts && factExtractor instanceof LlmFactExtractor e ? e : null;
    var localExtractor = facts && factExtractor instanceof LocalFactExtractor l ? l : null;
    config.put(
        "factsModelResolved",
        hostedExtractor != null
            ? hostedExtractor.resolvedModel()
            : localExtractor != null ? localExtractor.model() : "");
    config.put("factsRoute", route(facts, models.facts(), factExtractor));
    // #463: secret redaction on write, and the secrets it replaced since start.
    config.put("credentialRedaction", memory.secured().secretRedaction() ? "on" : "off");
    config.put("credentialsRedacted", String.valueOf(memory.secured().secretsRedacted()));
    config.put("factsEvidence", models.factsEvidence());
    config.put(
        "factsResponseMismatches",
        hostedExtractor == null ? "" : String.valueOf(hostedExtractor.responseModelMismatches()));
    config.put(
        "factsCallFailures",
        hostedExtractor != null
            ? String.valueOf(hostedExtractor.callFailures())
            : localExtractor != null ? String.valueOf(localExtractor.callFailures()) : "");
    config.put(
        "factsCalls",
        hostedExtractor != null
            ? String.valueOf(hostedExtractor.calls())
            : localExtractor != null ? String.valueOf(localExtractor.calls()) : "");
    var hostedReranker =
        rerank && rerankers.getIfAvailable() instanceof OpenAiReranker r ? r : null;
    config.put(
        "rerankModelResolved",
        hostedReranker != null
            ? hostedReranker.resolvedModel()
            : rerank && rerankers.getIfAvailable() instanceof LocalReranker local
                ? local.id()
                : "");
    config.put("rerankRoute", route(rerank, models.rerank(), rerankers.getIfAvailable()));
    config.put("rerankEvidence", models.rerankEvidence());
    config.put(
        "rerankResponseMismatches",
        hostedReranker == null ? "" : String.valueOf(hostedReranker.responseModelMismatches()));
    config.put("rerankCalls", hostedReranker == null ? "" : String.valueOf(hostedReranker.calls()));
    config.put("canonicalPredicates", String.valueOf(canonicalPredicates));
    config.put("vocabulary", vocabulary == null || vocabulary.isBlank() ? "none" : vocabulary);
    config.put("summarizer", String.valueOf(summarizer));
    config.put("summarizerModel", pinned(models.summarizer()));
    var hostedSummarizer =
        summarizer && summarizers.getIfAvailable() instanceof OpenAiSummarizer o ? o : null;
    config.put(
        "summarizerModelResolved",
        hostedSummarizer != null
            ? hostedSummarizer.resolvedModel()
            : summarizer && summarizers.getIfAvailable() instanceof LocalSummarizer local
                ? local.model()
                : "");
    config.put(
        "summarizerRoute", route(summarizer, models.summarizer(), summarizers.getIfAvailable()));
    config.put("summarizerEvidence", models.summarizerEvidence());
    config.put(
        "summarizerCalls",
        hostedSummarizer == null ? "" : String.valueOf(hostedSummarizer.calls()));
    config.put(
        "summarizerResponseMismatches",
        hostedSummarizer == null ? "" : String.valueOf(hostedSummarizer.responseModelMismatches()));
    // Each local chat stage's context bound (models#357, #201), passed with that stage's own load
    // rather than set on the JVM (models#392), and whether the operator set it.
    var bounds = localContextBounds.getIfAvailable();
    if (bounds == null) {
      bounds = com.integrallis.memory.server.LocalContextBounds.defaults();
    }
    config.put("factsMaxContextLength", String.valueOf(bounds.facts().tokens()));
    config.put("factsMaxContextLengthSource", bounds.facts().source());
    config.put("summarizerMaxContextLength", String.valueOf(bounds.summarizer().tokens()));
    config.put("summarizerMaxContextLengthSource", bounds.summarizer().source());
    // Hosted clients this process has constructed, counted by their own constructors (#201): 0
    // proves no stage can call a vendor, whatever the properties say.
    config.put(
        "hostedClientsConstructed",
        String.valueOf(com.integrallis.memory.server.HostedModels.constructed()));
    // Test infrastructure (memory.server.testing.*): whether the test-only switch is on, and
    // whether
    // local chat stages answer from recorded fixtures (chat replay) and how often they did.
    chatReplay.ifAvailable(settings -> config.putAll(settings.describe()));
    config.putAll(localInferenceBudget.describe());
    config.put("consolidation", String.valueOf(consolidation));
    // How the tier cuts sections (#282): arrival, event-time or session.
    var ordered = consolidationService.getIfAvailable();
    config.put(
        "consolidationOrder",
        ordered == null
            ? com.integrallis.memory.core.consolidation.Consolidation.Order.ARRIVAL.configName()
            : ordered.order().configName());
    // Consolidation builds its own summarizer from summarizer.model when the summarizer stage is
    // off (#241), so where it runs is reported separately from summarizerRoute.
    var consolidating = consolidationService.getIfAvailable();
    config.put(
        "consolidationSummarizerRoute",
        route(
            consolidation,
            models.summarizer(),
            consolidating == null ? null : consolidating.summarizer()));
    // POST /api/v1/memories/consolidate/rebuild-legacy (#488): available, or why it is off.
    // The isolation policy, read once for this report (agent privacy, and isolationPolicy below).
    var isolation = memory.secured().isolation();
    config.put(
        "consolidationLegacyRebuild",
        !consolidation
            ? "off: consolidation is off"
            : isolation.agentPrivate() ? "available" : "off: agent privacy is off");
    // Consolidation steps that failed after an admitted write; the write still answered 201.
    config.put(
        "consolidationFailures",
        String.valueOf(consolidating == null ? 0 : consolidating.failures()));
    // The dreaming job contract this build implements (#27), read off the core type, not a
    // property: a proposal written under another version is refused by this build.
    config.put(
        "dreamContract",
        String.valueOf(com.integrallis.memory.core.dreaming.ProposedGeneration.FORMAT_VERSION));
    putDreaming(config, memory.dreaming());
    config.put("persistence", dataDir == null || dataDir.isBlank() ? "off" : dataDir);
    putStorage(config);
    // A torn tail cut off when a log was opened (#229): reported, never dropped silently.
    memory
        .tornBytesDropped()
        .forEach(
            (log, bytes) ->
                config.put("recovery." + log + ".tornBytesDropped", String.valueOf(bytes)));
    // Derivations an erasure refused and dropped (#317): the trunk re-derivation after a removal,
    // and the consolidation tiers' own; the requests that offered them succeeded.
    config.put(
        "erasure.followOnDerivationsDropped",
        String.valueOf(memory.followOnDerivationsDroppedByErasure()));
    config.put(
        "erasure.tierDerivationsDropped", String.valueOf(memory.tierDerivationsDroppedByErasure()));
    // Restore-guard failures when the memory resumed its erasures (#445 review): each left its
    // erasure uncertified, pending again or BEGUN, until a purge pass succeeds.
    config.put("erasure.guardFailures", String.valueOf(memory.erasurePurge().guardFailures()));
    config.put(
        "erasure.journalLinesAwaitingWriter",
        String.valueOf(memory.engine().journalLinesAwaitingWriter()));
    // Which index served a result decides whether that result is exact. A benchmark arm that
    // cannot tell brute force from ANN is comparing two things it cannot name.
    // Read off the engine, never off the property. Flipping the default on 2026-09-08 (E86)
    // immediately desynchronised the two -- the bean defaulted to `vectors` and this endpoint
    // still defaulted to `brute`, so /config would have reported an index the server was not
    // running. That is the declaration-without-effect failure this endpoint exists to prevent,
    // committed by the endpoint itself. It now reports what is installed.
    config.put("index", ServerConstruction.indexNameOf(this.memory));
    // The embedding recipe of the serving collection (#34), read off the index the engine holds
    // rather than off the embedder or the tier property: the collection is what holds the vectors,
    // and it is the collection that would be mixed if the two ever disagreed. "none" is a reported
    // fact -- an index that records no recipe cannot refuse another model's vectors.
    var space = memory.engine().embeddingSpace();
    config.put(
        "embeddingRecipe",
        space.isEmpty() ? "none" : space.get("model") + " " + space.get("version"));
    space.forEach((key, value) -> config.put("embeddingRecipe." + key, value));
    // What the vector index found on its storage when it opened (#339): a collection whose retained
    // generations could not be read is discarded and rebuilt from the document store, and that
    // must be visible here rather than only in a log line. Keys appear only for an index with
    // storage; "vectors.damageRecoveries" above 0 means the index was rebuilt on this boot.
    memory.engine().indexDiagnostics().forEach((key, value) -> config.put("vectors." + key, value));
    // The construction in force (#55), read off the engine that records it, never rebuilt here:
    // what scopes admitted to from now on are built under. Its fingerprint is one string to compare
    // across arms; the flat keys say which part differs. The census counts scopes by the
    // construction each was last built under, so a store built across two configurations shows
    // two fingerprints. With ?namespace=&userId= the scope's own stored construction is added.
    var engine = memory.engine();
    var construction = engine.construction();
    config.put("construction", construction.map(Construction::fingerprint).orElse("none"));
    construction.ifPresent(
        c -> c.toMap().forEach((key, value) -> config.put("construction." + key, value)));
    var census = new StringBuilder();
    engine
        .constructionCensus()
        .forEach(
            (fingerprint, scopes) ->
                census
                    .append(census.isEmpty() ? "" : ",")
                    .append(fingerprint)
                    .append('=')
                    .append(scopes));
    config.put("constructionScopes", census.isEmpty() ? "none" : census.toString());
    if (userId != null && !userId.isBlank()) {
      var identity = com.integrallis.memory.server.access.RequestIdentity.current();
      var tenant = identity.tenant(namespace);
      identity.requirePartition(tenant, userId);
      var scope = MemoryScope.of(tenant, userId);
      var history = engine.constructionHistory(scope);
      config.put(
          "scopeConstruction",
          history.isEmpty() ? "none" : history.getLast().construction().fingerprint());
      config.put("scopeConstructionRevisions", String.valueOf(history.size()));
      if (!history.isEmpty()) {
        var latest = history.getLast();
        config.put("scopeConstruction.revision", String.valueOf(latest.number()));
        config.put("scopeConstruction.since", latest.since().toString());
        latest
            .construction()
            .toMap()
            .forEach((key, value) -> config.put("scopeConstruction." + key, value));
      }
    }
    // B3, the two remaining invisible settings. Trust decides which claims may supersede which,
    // and the trunk strategy decides how much of the graph reaches the reader -- both change what
    // a result means, and neither was reportable. Asked of the beans, not of the properties: on
    // 2026-09-08 the index default moved and /config kept reporting the old value because it was
    // reading a property instead of the thing configured by it.
    // Read from the facade's own settings object. The arm that distinguishes adjudicating from
    // accumulating is the one a reader of these results most needs to know, and it is exactly the
    // kind of switch this project has previously reported from a property while the artifact did
    // something else.
    var admissionSettings = memory.admissionSettings();
    config.put("admission", admissionSettings.describe());
    // #389: the near-duplicate rejection gate and both of its cuts, reported whether or not it is
    // on, beside the describe string, which names the gate only when it is on.
    config.put("nearDuplicateRejection", admissionSettings.describeNearDuplicateRejection());
    // A bare boolean beside the describe string, because an arm asserts with an exact match
    // (`--require supersede=false`) and matching against a whole settings description would break
    // the moment an unrelated field is added to it. The assertion has to be robust or arms stop
    // using it.
    config.put("supersede", String.valueOf(admissionSettings.contradictionDetection()));
    // #39: the memory types supersession applies to; "all" when unscoped, the default.
    config.put("supersedeTypes", profile.describeSupersedeTypes());
    // The supersession path and decision gate (#69) and the admission quota (#56).
    com.integrallis.memory.server.AdmissionWiring.report(
        config, memory, models, decisionGates.getIfAvailable());
    // The rule, not just whether adjudication is on. last-write-wins revokes on any new value and
    // ignores cardinality; role-typed adjudication consults the relation. An arm that cannot
    // report WHICH rule it ran cannot say what it measured -- and this key was missing on the
    // first attempt while the server was already running in that mode, which is the same
    // declaration-without-effect gap /config exists to prevent.
    config.put("lastWriteWins", String.valueOf(memory.engine().isLastWriteWins()));
    config.put("trust", trustPolicy.describe());
    // How many X-Trust-Credentials are configured (#504 review), naming none: without one nothing
    // is written above REPORTED and no verification can be recorded.
    config.put("trustCredentials", String.valueOf(trustCredentials.size()));
    // Records above REPORTED at start with nothing recorded as raising them (#515 review): raised
    // before raised trust was bound to a credential. They keep their trust; a number, naming none.
    // Counted off the start-up path (#529): "pending" until the count is done, never a guess.
    config.put("trust.raisedWithoutCredentialAtStart", trustAudit.report());
    config.put("trunks", trunks.describe());
    // Trunks are embedded outside the segment's trunk lock and committed under it (#656): how
    // often a write changed a trunk meanwhile and the work was prepared again, how often the
    // attempts ran out and it was embedded under the lock, and the attempt limit.
    config.put("trunkEmbeddingRetries", String.valueOf(memory.trunkEmbeddingRetries()));
    config.put("trunkEmbeddingLockFallbacks", String.valueOf(memory.trunkEmbeddingLockFallbacks()));
    config.put(
        "trunkEmbeddingMaxAttempts",
        String.valueOf(com.integrallis.memory.facade.Memory.MAX_TRUNK_EMBEDDING_ATTEMPTS));
    // A rebuild leaves an anchor a write touched while it prepared to that write's re-derivation,
    // and takes it under the lock after the bound (#656): anchors deferred, anchors forced, bound.
    config.put("trunkRebuildDeferrals", String.valueOf(memory.trunkRebuildDeferrals()));
    config.put("trunkRebuildForcedAnchors", String.valueOf(memory.trunkRebuildForcedAnchors()));
    config.put(
        "trunkRebuildMaxDeferrals",
        String.valueOf(com.integrallis.memory.facade.Memory.MAX_TRUNK_DEFERRALS));
    config.put("auditJournal", journalFile == null || journalFile.isBlank() ? "off" : journalFile);
    if (journalFile != null && !journalFile.isBlank()) {
      // A torn final line cut off when the journal was opened (#234).
      config.put(
          "recovery.journal.tornBytesDropped",
          String.valueOf(memory.engine().journalTornBytesDropped()));
    }
    // Who may admit and who may supersede (#22), read from the store that enforces it: the default
    // policy, and how many segments override it, never which (#499 review). A segment's name is a
    // tenant's user id; the report names nobody, as for attachments.
    var writePolicies = memory.engine().writePolicies();
    config.put("admissionPolicy", "default: " + writePolicies.defaults().describe());
    config.put("admissionPolicyOverrides", String.valueOf(writePolicies.byScope().size()));
    config.put("roleLadderTenants", String.valueOf(memory.engine().roleLadderTenants()));
    // OKF interchange (#19, #20) at /api/v1/okf: export always, import as IMPORT through admission,
    // so the default write policy decides whether it admits (a scope's own policy may differ).
    config.put(
        "okf",
        "export, import ("
            + (memory
                    .engine()
                    .writePolicies()
                    .defaults()
                    .mayAdmit(com.integrallis.memory.api.provenance.WriteAuthority.IMPORT)
                ? "admitted"
                : "refused")
            + " as IMPORT by the default write policy)");
    // The import route's bounds (#454 review), from the bean the route checks.
    config.put("okf.maxFiles", String.valueOf(okfLimits.maxFiles()));
    config.put("okf.maxBytes", String.valueOf(okfLimits.maxBytes()));
    // The projection's write path (#15), POST /api/v1/projection/sync, from the bean the route
    // reads.
    config.put("projection.writeBack", projectionWriteBack.enabled() ? "enabled" : "disabled");
    config.put("projection.maxFiles", String.valueOf(projectionWriteBack.maxFiles()));
    // #135: the capped MEMORY.md, 0 when off; the line and byte ceilings are fixed.
    var projection = memory.projectionPolicy();
    config.put("projection.indexMaxEntries", String.valueOf(projection.maxMemories()));
    config.put(
        "projection.indexMaxTokens",
        String.valueOf(projection.tokenBudget().map(b -> b.maxTokens()).orElse(0)));
    config.put(
        "projection.indexTokenizer",
        projection.tokenBudget().map(b -> b.tokenizer()).orElse("none"));
    // Every API request body is capped before it is parsed (#469 review).
    config.put("maxRequestBytes", String.valueOf(requestSizeLimit.maxBytes()));
    // The gates compaction passes through (#268): the same policy, trust gate and pins.
    config.put("compaction", com.integrallis.memory.core.Compaction.describeGates());
    // What a derived memory does when a source is retired (#267), read from the store that acts.
    var derivedPolicy = memory.engine().derivedSourcePolicy();
    config.put("derivedOnSourceRetired", derivedPolicy.configName());
    // The cascade of the policy in force, not of every policy (#554).
    config.put(
        "derivedCascade",
        com.integrallis.memory.core.MemoryStore.describeDerivedCascade(derivedPolicy));
    // Which principals are attached to which scopes, and how (#23).
    // A count, never who is attached to what (owner decision, #489 review).
    config.put("attachments", String.valueOf(memory.secured().attachments().count()));
    // Kept under the data directory (#222), or for the life of the process without one.
    config.put("attachmentsPersisted", String.valueOf(memory.secured().attachments().persisted()));
    // Agents as principals (#83): what is required, whether agents are private, which grants exist.
    config.put("isolationPolicy", isolation.describe());
    // Records withheld from recalls for clearance since start (#462, owner decision): a count for
    // operators only; the caller's response carries no hint, and each such recall is one journal
    // line with the count and the caller.
    config.put(
        "recallWithheldByClearance", String.valueOf(memory.secured().recallWithheldByClearance()));
    // The authored lifecycle (#58): status is surfaced and not filtered, stale_after retires as
    // STALE when maintenance runs. Not per type: both are the author's, on each record. With
    // memory.server.retrieval.exclude-stale (excludeStale) recall also leaves a stale memory out
    // at read time, and the description says so.
    config.put("excludeStale", String.valueOf(memory.engine().excludeStale()));
    // #520: memory.server.retrieval.append-current-version, whether a recall that serves a
    // historical record (superseded, or derived from a retired source) also serves the current one.
    config.put("appendCurrentVersion", String.valueOf(memory.engine().appendCurrentVersion()));
    config.put(
        "authoredLifecycle",
        com.integrallis.memory.core.LifecycleMaintenance.describeAuthoredLifecycle(
            memory.engine().excludeStale()));
    // Attested computation (#59): every record says attested or asserted; what a re-run can check
    // is fixed in code, and whether one runs on recall is the validator below.
    config.put(
        "attestedComputation",
        "provenance=attested|asserted identity=in-content-hash rerun-by="
            + com.integrallis.memory.core.validation.AttestedComputationValidator.describePolicy());
    // Whether the invalidation-event webhook (#26) can retire claims on this server.
    config.put("eventsEnabled", String.valueOf(profile.eventsEnabled()));
    // The deployment profile (#36, #37): its name, its hash, and every field as applied.
    config.putAll(profile.describe());
    // The individual policy properties the profile overrode at start (#245); empty when none.
    config.put("profile.overridden", profileOverrides.describe());
    // The HTTP surfaces served beside the memory API (#36); an off surface answers 404.
    config.put("surfaces.tools", String.valueOf(surfaces.tools()));
    config.put("surfaces.projection", String.valueOf(surfaces.projection()));
    // The review queue (#84): whether conflicts are queued, and how many items are open across
    // every
    // segment (inferred items can be open with the conflict queue off). Per-segment lists come from
    // GET /api/v1/review.
    config.put("reviewQueue", memory.engine().reviewQueueEnabled() ? "on" : "off");
    config.put("reviewQueueOpen", String.valueOf(memory.engine().openReviewCount()));
    // Validation on read (#25): the validator recall consults, or none.
    config.put(
        "validator",
        memory
            .secured()
            .validator()
            .map(com.integrallis.memory.api.provenance.Validator::id)
            .orElse("none"));
    // Erasure is reported as two facts, not one, because either alone is misleading: a route can
    // be exposed with nothing able to authorise it, and an authority can be installed on a server
    // whose route is off. An operator asking "can anything destroy a segment here" needs both.
    config.put("erasure", erasureEnabled ? "enabled" : "disabled");
    config.put(
        "erasureAuthority",
        erasureAuthority == ErasureAuthority.denyAll()
            ? "none (every call refused)"
            : erasureAuthority.getClass().getName());
    // The erasure ledger (#317), the operator's view: erasures whose bytes are still on disk, the
    // earliest deadline among them ("" when none), every erasure recorded, and purge passes run.
    var purge = memory.erasurePurge();
    config.put("erasure.pending", String.valueOf(purge.pending().size()));
    config.put(
        "erasure.oldestPurgeDeadline",
        memory.engine().erasureLedger().oldestDeadline().map(Object::toString).orElse(""));
    config.put("erasure.ledgerEntries", String.valueOf(purge.entries().size()));
    config.put("erasure.purgePasses", String.valueOf(purge.passes()));
    // B3: the per-type policy table. A type that declines extraction or changes retrieval breadth
    // alters what a measurement means, and a policy nobody can read is the same failure as a stage
    // that never runs -- arriving through configuration instead of through a bug. Every registered
    // type is listed, including the ones that override nothing, so "inherits" is an assertion a
    // harness can make rather than an absence it has to infer.
    for (var spec : types.all()) {
      config.put("type." + spec.typeId(), spec.policy().describe());
      // TTL and forgetting per type (#37): what expires and what is evicted is part of what a
      // measurement means, and until now neither was printed.
      config.put("type." + spec.typeId() + ".ttl", spec.ttl().describe());
      config.put("type." + spec.typeId() + ".forgetting", spec.forgetting().describe());
    }
    return ApiResponse.success(config);
  }

  /**
   * Dreaming's triggers (#30), read off the cadence the facade runs rather than off the properties:
   * each trigger's setting, the active ones on one line, how often each fired, how many runs
   * produced a proposal and how many failed, and the last run's proposal id. "Fired" counts
   * conditions met, so fired minus runs is the failures and a broken job cannot read as a quiet
   * one. Empty strings, never absent keys, before the first run.
   */
  static void putDreaming(
      Map<String, String> config, com.integrallis.memory.core.dreaming.DreamCadence cadence) {
    var triggers = cadence.triggers();
    config.put("dreaming.triggers", triggers.describe());
    config.put(
        "dreaming.trigger.every-turns",
        triggers.everyTurns() == 0 ? "off" : String.valueOf(triggers.everyTurns()));
    config.put(
        "dreaming.trigger.every-admissions",
        triggers.everyAdmissions() == 0 ? "off" : String.valueOf(triggers.everyAdmissions()));
    config.put("dreaming.trigger.on-session-end", String.valueOf(triggers.onSessionEnd()));
    config.put(
        "dreaming.trigger.schedule",
        triggers.schedule().map(java.time.Duration::toString).orElse("off"));
    config.put("dreaming.dream", cadence.dreamDescription());
    // The stages the job runs (#28), read off the job itself: "identity" by default, the
    // switched-on
    // built-in stages in run order, or "unknown" for an application's job that does not say. One
    // line per built-in stage's switch; none has an evidence row yet (#31).
    var stages = cadence.dreamStages();
    config.put("dreaming.stages", stages.map(names -> String.join(",", names)).orElse("unknown"));
    for (var name : com.integrallis.memory.core.dreaming.DreamStages.NAMES) {
      config.put(
          "dreaming.stage." + name,
          stages.map(names -> String.valueOf(names.contains(name))).orElse("unknown"));
    }
    config.put(
        "dreaming.stagesEvidence", "proposal applicability measured; reader quality unmeasured");
    config.put("dreaming.nextDue", cadence.nextDue().map(java.time.Instant::toString).orElse(""));
    // Per process (#230): a restart resets these, and the every-N counts start again.
    config.put(
        "dreaming.countersSince", "start (dreaming.fired.*, dreaming.runs, dreaming.lastRunAt)");
    for (var cause : com.integrallis.memory.core.dreaming.DreamCadence.Cause.values()) {
      config.put("dreaming.fired." + cause.label(), String.valueOf(cadence.fired(cause)));
    }
    config.put("dreaming.runs", String.valueOf(cadence.runs()));
    config.put("dreaming.failures", String.valueOf(cadence.failures()));
    config.put("dreaming.lastFailure", cadence.lastFailure().orElse(""));
    var last = cadence.lastRun();
    config.put(
        "dreaming.lastProposal",
        last.map(com.integrallis.memory.core.dreaming.DreamCadence.Run::proposalId).orElse(""));
    config.put("dreaming.lastCause", last.map(run -> run.cause().label()).orElse(""));
    config.put("dreaming.lastRunAt", last.map(run -> run.at().toString()).orElse(""));
    config.put("dreaming.proposalsHeld", String.valueOf(cadence.proposalsHeld()));
    config.put("dreaming.proposalsDropped", String.valueOf(cadence.proposalsDropped()));
  }
}
