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
package com.integrallis.memory.server;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.types.VerticalTypes;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.inference.PooledEmbedder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Assembles the {@link Memory} facade behind the REST surface.
 *
 * <p>One configuration per server run, on purpose: external harnesses fix a configuration per
 * process (MemoryAgentBench sets its search weights at agent construction), and our own ablation
 * discipline requires the exact configuration recorded beside every result — so the retrieval
 * profile is server state, logged at boot via {@link RetrievalSettings#describe()}, and any
 * per-request override the engine cannot honor is warn-logged rather than silently swallowed.
 *
 * <p>Embedder tiers are the qualified in-process models: {@code gemma} (embeddinggemma-300m, the
 * measured-best JVM embedder — with hybrid retrieval it matched text-embedding-3-large hybrid on
 * LongMemEval, EVIDENCE.md) and {@code minilm} (all-MiniLM-L6-v2, small and fast for development).
 * An OpenAI embedder tier is a recorded follow-up: the bench module's client is package-private and
 * belongs in memory-inference before the server can offer it.
 */
@Configuration
public class MemoryServerConfig {

  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(MemoryServerConfig.class);

  /** Set by {@link #memoryProfile}; read by {@link #profileOverrides} (#245). */
  private java.util.List<String> profileOverridden = java.util.List.of();

  /**
   * The policy properties the deployment profile overrode at start (#245). Depends on the profile
   * bean, which computes them.
   */
  @Bean
  public com.integrallis.memory.server.profile.ProfileOverrides profileOverrides(
      com.integrallis.memory.server.profile.MemoryProfile profile) {
    return new com.integrallis.memory.server.profile.ProfileOverrides(profileOverridden);
  }

  static final String GEMMA =
      "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";
  static final String MINILM =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  /**
   * How many embedder instances {@code memory.server.embedder-workers} opens: the setting when
   * positive, otherwise ("auto", 0) about a third of the cores and at least one. One function for
   * the bean and for {@code /config}, so the reported value is the one that runs (#240).
   */
  public static int embedderPoolSize(int workers) {
    return workers > 0 ? workers : Math.max(1, Runtime.getRuntime().availableProcessors() / 3);
  }

  @Bean
  @Profile("!test")
  public Embedder embedder(
      @Value("${memory.server.embedder:gemma}") String tier,
      @Value("${memory.server.embedder-workers:0}") int workers) {
    var coordinate =
        switch (tier) {
          case "gemma" -> GEMMA;
          case "minilm" -> MINILM;
          default ->
              throw new IllegalArgumentException(
                  "unknown embedder tier '" + tier + "' — expected gemma or minilm");
        };
    // One instance saturates only a few cores; default to roughly a third of them, as the bench
    // harness does, so concurrent stores actually use the machine. 0 = auto.
    var poolSize = embedderPoolSize(workers);
    if (poolSize == 1) {
      // Safe under concurrent requests: the instance serialises its own calls into the model,
      // which is not thread-safe (#466); a pool only adds instances, it is not what makes it safe.
      System.out.println("[memory-server] embedder tier: " + tier + " (" + coordinate + ")");
      return ModelJarsEmbedder.open(coordinate);
    }
    var pool = PooledEmbedder.open(coordinate, poolSize);
    System.out.println(
        "[memory-server] embedder tier: "
            + tier
            + " x"
            + pool.workers()
            + " pooled ("
            + coordinate
            + ")");
    return pool;
  }

  /**
   * Opens the local model a stage names with {@code modeljars:<coordinate>} (#134). Nothing is
   * opened unless a stage is switched on; every stage's default is a local model (#201).
   */
  @Bean
  public LocalModels localModels() {
    return LocalModels.modelJars();
  }

  /**
   * Each local chat stage's context bound (models#392): {@code
   * memory.server.local-models.facts.max-context-length} and {@code
   * memory.server.local-models.summarizer.max-context-length}, each passed with its own stage's
   * load. Unset, a stage gets {@link LocalModels#CHAT_MAX_CONTEXT_LENGTH}; a value that is not a
   * positive integer stops the server at startup.
   */
  @Bean
  public LocalContextBounds localContextBounds(
      @Value("${memory.server.local-models.facts.max-context-length:}") String facts,
      @Value("${memory.server.local-models.summarizer.max-context-length:}") String summarizer) {
    var bounds = LocalContextBounds.parse(facts, summarizer);
    System.out.println("[memory-server] local context bounds: " + bounds.describe());
    return bounds;
  }

  /**
   * Builds the hosted client a stage names with {@code openai:<id>} (#201). Never reached by a
   * default: a hosted model is an explicit opt-in.
   */
  @Bean
  public HostedModels hostedModels() {
    return HostedModels.openAi();
  }

  /**
   * Every stage's model, parsed once under one rule (#201): {@code modeljars:<coordinate>} or
   * {@code openai:<id>}. Built in every profile and whether or not a stage is on, so a bare id is a
   * startup refusal rather than a surprise on the day its stage is enabled.
   */
  @Bean
  public StageModels stageModels(
      @Value("${memory.server.facts.model:" + StageModels.DEFAULT_FACTS + "}") String facts,
      @Value("${memory.server.summarizer.model:" + StageModels.DEFAULT_SUMMARIZER + "}")
          String summarizer,
      @Value("${memory.server.rerank.model:" + StageModels.DEFAULT_RERANK + "}") String rerank,
      @Value(
              "${memory.server.admission.decision-gate.model:"
                  + StageModels.DEFAULT_DECISION_GATE
                  + "}")
          String decisionGate) {
    var models = StageModels.parse(facts, summarizer, rerank, decisionGate);
    System.out.println("[memory-server] models: " + models.describe());
    return models;
  }

  /**
   * The summarizer a setting names: local through {@code localModels}, hosted only for {@code
   * openai:}. Shared by the summarizer bean and by consolidation's fallback, so both obey one rule.
   */
  public static com.integrallis.memory.api.inference.Summarizer summarizerFor(
      com.integrallis.memory.inference.ModelRef model,
      LocalContextBounds bounds,
      LocalModels localModels,
      HostedModels hostedModels) {
    return model.local()
        ? new com.integrallis.memory.server.consolidation.LocalSummarizer(
            localModels.chat(model.configured(), bounds.summarizer().tokens()))
        : hostedModels.summarizer(model.id());
  }

  @Bean
  public com.integrallis.memory.mcp.MemoryTools memoryTools(
      Memory memory, @Value("${memory.server.tenant:default}") String tenant) {
    // Over HTTP a call acts as the request's credential says (#458 S1).
    return new com.integrallis.memory.mcp.MemoryTools(
        memory,
        tenant,
        java.time.Clock.systemUTC(),
        com.integrallis.memory.server.access.RequestIdentity.TOOLS);
  }

  /**
   * The summarizer curation and consolidation use, when one is configured. Absent by default: a
   * server without it still runs lifecycles and deduplication, and says so rather than silently
   * reporting nothing folded.
   */
  @Bean
  @Profile("!test")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
      name = "memory.server.summarizer.enabled",
      havingValue = "true")
  public com.integrallis.memory.api.inference.Summarizer summarizer(
      StageModels models,
      LocalContextBounds bounds,
      LocalModels localModels,
      HostedModels hostedModels) {
    System.out.println("[memory-server] summarizer: " + models.summarizer().configured());
    return summarizerFor(models.summarizer(), bounds, localModels, hostedModels);
  }

  /**
   * The reranker, when the stage is on: the local cross-encoder by default, a hosted listwise one
   * only when named {@code openai:<id>} (#201). Its own bean so that {@code /config} can ask it
   * which model actually served; built inside the store it was unreachable, and a pinned id nobody
   * can check against a response is a declaration, not a measurement.
   */
  @Bean
  @Profile("!test")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
      name = "memory.server.rerank.enabled",
      havingValue = "true")
  public com.integrallis.memory.api.inference.Reranker reranker(
      StageModels models, LocalModels localModels, HostedModels hostedModels) {
    var model = models.rerank();
    return model.local()
        ? localModels.reranker(model.configured())
        : hostedModels.reranker(model.id());
  }

  /**
   * The typed decision gate (#69), when switched on: the decision-gate model through ModelJars'
   * decision runtime. Local only; a hosted decision route does not exist. An application's own
   * {@code TypedDecisionGate} bean marked {@code @Primary} is installed instead of this one.
   */
  @Bean
  @Profile("!test")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
      name = "memory.server.admission.decision-gate.enabled",
      havingValue = "true")
  public com.integrallis.memory.api.admission.TypedDecisionGate decisionGate(
      StageModels models,
      @Value("${memory.server.admission.decision-gate.timeout:PT10S}") String timeout) {
    var model = models.decisionGate();
    if (!model.local()) {
      throw new IllegalStateException(
          "memory.server.admission.decision-gate.model must be a modeljars: model; got "
              + model.configured());
    }
    // The runtime serves one classification at a time; a caller waits for it no longer than the
    // store's gate timeout, after which the (subject, predicate) rule decides.
    return com.integrallis.memory.inference.LocalDecisionGate.open(
        model.configured(), java.time.Duration.parse(timeout));
  }

  /**
   * Fact-level extraction at store time. Off by default — it costs a model call per document and
   * whether it beats whole-text storage is a benchmark's decision, per corpus.
   */
  // No @ConditionalOnMissingBean here: it is only reliable inside auto-configuration classes, and
  // trusting it in a plain @Configuration silently wins over a caller's own bean — found live when
  // a test's extractor was ignored and the run measured the fallback path instead.
  /**
   * The declared relation vocabulary, shared by everything that needs it.
   *
   * <p>Discovered from the classpath, plus a file when one is named. Empty by default: the obvious
   * vocabulary for our benchmark is the ontology the benchmark was built from, and shipping it
   * would raise the score while saying nothing about anyone's real corpus.
   *
   * <p>Its own bean because <em>two</em> things need it and only one used to get it. The resolver
   * reads it for canonicalisation and cardinality; {@link
   * com.integrallis.memory.api.inference.PredicateEquivalence} needs it to widen a claim lookup
   * across differently-named relations. Building it inside the resolver left the equivalence seam
   * unable to reach it, so it was never installed and a declared vocabulary bought cardinality
   * only.
   */
  @Bean
  public com.integrallis.memory.api.inference.PredicateVocabulary predicateVocabulary(
      @Value("${memory.server.facts.vocabulary:}") String vocabularyFile) {
    var vocabularies =
        new java.util.ArrayList<com.integrallis.memory.api.inference.PredicateVocabulary>();
    vocabularies.add(com.integrallis.memory.api.inference.PredicateVocabulary.discover());
    if (vocabularyFile != null && !vocabularyFile.isBlank()) {
      vocabularies.add(
          com.integrallis.memory.api.inference.PredicateVocabulary.fromTsv(
              java.nio.file.Path.of(vocabularyFile)));
    }
    return com.integrallis.memory.api.inference.PredicateVocabulary.combined(vocabularies);
  }

  /**
   * The declared relation schema: one bean, because extraction canonicalises predicates with it and
   * the store reads cardinality from it, and two copies could disagree about what {@code language}
   * means. Built even when fact extraction is off, since cardinality still governs supersession for
   * claims a caller supplies directly.
   */
  @Bean
  public com.integrallis.memory.api.inference.PredicateResolver predicateResolver(
      @Value("${memory.server.facts.canonical-predicates:true}") boolean canonical,
      com.integrallis.memory.api.inference.PredicateVocabulary vocabulary) {
    return com.integrallis.memory.api.inference.PredicateResolver.of(canonical, vocabulary);
  }

  @Bean
  public com.integrallis.memory.api.inference.FactExtractor factExtractor(
      @Value("${memory.server.facts.enabled:false}") boolean enabled,
      StageModels models,
      @Value("${memory.server.facts.vocabulary:}") String vocabularyFile,
      @Value("${memory.facts.max-output-tokens:0}") int maxOutputTokens,
      @Value("${memory.facts.fail-on-error:false}") boolean failOnError,
      @Value("${memory.server.facts.salience:all}") String salience,
      com.integrallis.memory.api.inference.PredicateResolver resolver,
      LocalContextBounds bounds,
      LocalModels localModels,
      HostedModels hostedModels) {
    if (!enabled) {
      return com.integrallis.memory.api.inference.FactExtractor.none();
    }
    var model = models.facts();
    System.out.println(
        "[memory-server] fact extraction: ON model="
            + model.configured()
            + " "
            + resolver.describe()
            + (vocabularyFile == null || vocabularyFile.isBlank()
                ? " vocabulary=none"
                : " vocabulary=" + vocabularyFile));
    if (model.local()) {
      return new com.integrallis.memory.server.extraction.LocalFactExtractor(
          localModels.chat(model.configured(), bounds.facts().tokens()),
          resolver,
          maxOutputTokens,
          failOnError,
          AdmissionWiring.salience(salience));
    }
    return hostedModels.factExtractor(model.id(), resolver, AdmissionWiring.salience(salience));
  }

  /**
   * The credentials that raise trust (#504 review, owner decision "restrict first"): a trusted
   * source's writes and a verifier's verifications need one, sent as {@code X-Trust-Credential};
   * the server token and the request body never raise trust. Empty by default: nothing can then be
   * written above REPORTED, and no verification can be recorded.
   */
  @Bean
  public com.integrallis.memory.server.access.TrustCredentials trustCredentials(
      @Value("${memory.server.trust.credentials:}") String credentials) {
    var parsed = com.integrallis.memory.server.access.TrustCredentials.parse(credentials);
    System.out.println("[memory-server] trust credentials: " + parsed.size());
    return parsed;
  }

  /**
   * The records the store held at start above REPORTED with nothing recorded as raising them (#515
   * review): raised before raised trust was bound to a credential. They keep their trust; the count
   * is reported on /config so an operator learns they exist. It decodes every record, so it is
   * taken on its own thread once the application is ready, never while start-up waits (#529); a
   * {@code trustAuditThreads} bean supplies that thread, a daemon platform thread by default.
   */
  @Bean
  public com.integrallis.memory.server.access.TrustAudit trustAudit(
      com.integrallis.memory.facade.Memory memory,
      @org.springframework.beans.factory.annotation.Qualifier("trustAuditThreads")
          org.springframework.beans.factory.ObjectProvider<java.util.concurrent.ThreadFactory>
              threads) {
    return com.integrallis.memory.server.access.TrustAudit.inBackground(
        memory.engine(),
        threads.getIfAvailable(() -> Thread.ofPlatform().daemon().name("trust-audit").factory()),
        count -> {
          if (count > 0) {
            System.out.println(
                "[memory-server] trust: "
                    + count
                    + " current records are above REPORTED with nothing recorded as raising them"
                    + " (raised before trust was bound to a credential); they keep their trust");
          }
        });
  }

  /**
   * Starts the trust audit once the application is ready (#529), off the start-up path. {@link
   * com.integrallis.memory.server.access.TrustAudit#start} never throws: a thread that cannot start
   * fails the audit ({@code /api/v1/config} says {@code failed}) and the server keeps serving
   * (#537).
   */
  @Bean
  public org.springframework.context.ApplicationListener<
          org.springframework.boot.context.event.ApplicationReadyEvent>
      trustAuditStarter(com.integrallis.memory.server.access.TrustAudit trustAudit) {
    return ready -> trustAudit.start();
  }

  /**
   * {@code memory.server.projection.index-max-entries} as a projection policy (#135): 0 is
   * unlimited, a positive number caps MEMORY.md at that many entries (and within the policy's line
   * and byte ceilings); a negative number stops the server.
   */
  public static com.integrallis.memory.core.projection.ProjectionPolicy projectionPolicy(
      int maxEntries, int maxTokens, String tokenizer) {
    if (maxTokens < 0)
      throw new IllegalArgumentException("projection.index-max-tokens must be 0 (off) or positive");
    if (maxTokens > 0 && tokenizer.isBlank())
      throw new IllegalArgumentException(
          "projection.index-tokenizer is required with a token budget");
    if (maxEntries < 0) {
      throw new IllegalArgumentException(
          "memory.server.projection.index-max-entries must be 0 (off) or positive: " + maxEntries);
    }
    var policy =
        maxEntries == 0
            ? com.integrallis.memory.core.projection.ProjectionPolicy.unlimited()
            : com.integrallis.memory.core.projection.ProjectionPolicy.capped(maxEntries);
    if (maxTokens == 0) return policy;
    return new com.integrallis.memory.core.projection.ProjectionPolicy(
        maxEntries,
        policy.selector(),
        java.util.Optional.of(
            new com.integrallis.memory.core.projection.ProjectionPolicy.TokenBudget(
                maxTokens,
                tokenizer,
                com.integrallis.memory.inference.ModelTokenizer.open(tokenizer))));
  }

  /**
   * Which writers this deployment believes, from configuration the caller cannot reach.
   *
   * <p>Format: {@code memory.server.trust.authoritative=payroll,hr-system} and the same for {@code
   * corroborated} and {@code untrusted}. Everything unnamed is REPORTED, so a deployment that
   * declares nothing gets the behaviour it had before trust existed.
   */
  @Bean
  public com.integrallis.memory.api.provenance.TrustPolicy trustPolicy(
      @Value("${memory.server.trust.authoritative:}") String authoritative,
      @Value("${memory.server.trust.corroborated:}") String corroborated,
      @Value("${memory.server.trust.untrusted:}") String untrusted) {
    var rules = new java.util.LinkedHashMap<String, com.integrallis.memory.api.provenance.Trust>();
    record Level(String writers, com.integrallis.memory.api.provenance.Trust trust) {}
    for (var level :
        java.util.List.of(
            new Level(authoritative, com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE),
            new Level(corroborated, com.integrallis.memory.api.provenance.Trust.CORROBORATED),
            new Level(untrusted, com.integrallis.memory.api.provenance.Trust.UNTRUSTED))) {
      if (level.writers() == null || level.writers().isBlank()) {
        continue;
      }
      for (var writer : level.writers().split(",")) {
        if (!writer.isBlank()) {
          rules.put(writer.strip(), level.trust());
        }
      }
    }
    if (rules.isEmpty()) {
      System.out.println("[memory-server] trust: uniform (everything REPORTED)");
      return com.integrallis.memory.api.provenance.TrustPolicy.uniform();
    }
    System.out.println("[memory-server] trust: " + rules);
    return com.integrallis.memory.api.provenance.TrustPolicy.of(rules);
  }

  /**
   * The trust a caller's write earns from {@code policy} (#651): its level for the request's own
   * source, the one a write naming none is attributed to on {@code POST /api/v1/memories} (the
   * credential's principal, or the segment's user under asserted identity). Outside a request,
   * where no credential can name one, the segment's user.
   */
  static java.util.function.BiFunction<
          com.integrallis.memory.api.security.Principal,
          com.integrallis.memory.api.model.MemoryScope,
          com.integrallis.memory.api.provenance.Trust>
      writerTrust(com.integrallis.memory.api.provenance.TrustPolicy policy) {
    java.util.Objects.requireNonNull(policy, "policy");
    return (who, scope) -> {
      String source;
      try {
        source =
            com.integrallis.memory.server.access.RequestIdentity.current()
                .source(java.util.Optional.empty(), scope.scopeId());
      } catch (com.integrallis.memory.server.access.IdentityRefused noRequest) {
        source = scope.scopeId();
      }
      return policy.trustFor(scope.tenantId(), source);
    };
  }

  /** memory.server.context.packing (#73), refused at startup unless greedy or index. */
  public static com.integrallis.memory.api.packing.PackingStrategy contextStrategy(String name) {
    try {
      return com.integrallis.memory.api.packing.PackingStrategy.parse(name);
    } catch (IllegalArgumentException e) {
      // The parse message names the accepted values; the setting is named here, as the root cause.
      throw new IllegalArgumentException("memory.server.context.packing: " + e.getMessage());
    }
  }

  /** memory.server.context.budget-tokens (#73): 0 sets no ceiling; a negative one is refused. */
  public static int contextBudget(int budgetTokens) {
    if (budgetTokens < 0) {
      throw new IllegalArgumentException(
          "memory.server.context.budget-tokens must not be negative: " + budgetTokens);
    }
    return budgetTokens;
  }

  /** memory.server.erasure.enabled, parsed once and strictly (#469 review). */
  @Bean
  public com.integrallis.memory.server.api.ErasureSwitch erasureSwitch(
      org.springframework.core.env.Environment environment) {
    return new com.integrallis.memory.server.api.ErasureSwitch(environment);
  }

  /**
   * Who may authorise an erasure.
   *
   * <p>Resolution order is deliberately narrow: an authority on the classpath wins, otherwise a
   * configured shared secret, otherwise nothing is authorised. There is no "allow all" to fall back
   * to and none should be added — a deployment that has not decided who may destroy tenant data has
   * decided nobody may.
   *
   * <p>Announced at startup so the answer to "is erasure reachable here" is in the log rather than
   * inferred from configuration files, which is the same reason the verticals loader prints.
   */
  @Bean
  public com.integrallis.memory.api.erasure.ErasureAuthority erasureAuthority(
      com.integrallis.memory.server.api.ErasureSwitch erasureSwitch,
      @Value("${memory.server.erasure.shared-secret:}") String sharedSecret) {
    var enabled = erasureSwitch.enabled();
    var discovered = com.integrallis.memory.api.erasure.ErasureAuthority.discover();
    var authority =
        discovered == com.integrallis.memory.api.erasure.ErasureAuthority.denyAll()
            ? com.integrallis.memory.api.erasure.ErasureAuthority.sharedSecret(sharedSecret)
            : discovered;
    var kind =
        authority == com.integrallis.memory.api.erasure.ErasureAuthority.denyAll()
            ? "none (deny)"
            : (authority == discovered ? discovered.getClass().getName() : "shared-secret");
    System.out.println(
        "[memory-server] erasure: endpoint="
            + (enabled ? "enabled" : "disabled")
            + ", authority="
            + kind
            + (enabled && "none (deny)".equals(kind)
                ? "  <-- route is exposed but every call will be refused"
                : ""));
    return authority;
  }

  @Bean
  public TypeRegistry typeRegistry(
      @Value("${memory.server.types.verticals:}") String verticalsFile,
      com.integrallis.memory.server.profile.MemoryProfile profile) {
    return com.integrallis.memory.server.profile.ProfileApplier.types(
        verticals(verticalsFile), profile);
  }

  private static TypeRegistry verticals(String verticalsFile) {
    var registry = TypeRegistry.discover();
    if (verticalsFile == null || verticalsFile.isBlank()) {
      return registry;
    }
    // Declared verticals, loaded from a file an administrator edits rather than a jar someone
    // builds. Failure here is fatal on purpose: a definitions file that silently failed to load
    // looks exactly like one that declared nothing, and the server would then serve the built-in
    // behaviour while its operator believed a Contract type was in force.
    var specs = VerticalTypes.fromTsv(java.nio.file.Path.of(verticalsFile));
    for (var spec : specs) {
      registry = registry.register(spec);
    }
    System.out.println(
        "[memory-server] verticals: loaded "
            + specs.size()
            + " from "
            + verticalsFile
            + specs.stream()
                .map(s2 -> "\n  " + s2.typeId() + " -> " + s2.policy().describe())
                .reduce("", String::concat));
    return registry;
  }

  /**
   * The retrieval defaults (#36): the profile's {@code retrieval} section when it sets one,
   * otherwise the {@code memory.server.retrieval.*} properties, built by the one {@link
   * com.integrallis.memory.server.profile.MemoryProfile.Retrieval#settings()} either way.
   */
  @Bean
  public RetrievalSettings retrievalSettings(
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.server.profile.MemoryProfile.PropertySettings properties,
      @Value("${memory.server.rerank.difficulty-gate:0}") float difficultyGate,
      @Value("${memory.server.rerank.enabled:false}") boolean rerank,
      @Value("${memory.server.retrieval.fused-rerank-window:9}") int fusedRerankWindow) {
    var applied = profile.retrievalOr(properties);
    // #71/#12: the fusion algorithm, and #289: the difficulty-gated rerank. describe() names both
    // when they leave the default, so the CONFIG line and /config carry them.
    var settings = applied.settings();
    settings =
        settings.withDifficultyGateThreshold(
            difficultyGate(difficultyGate, rerank, applied.mode()));
    // #844: the fused-score re-rank's window, a property only (no profile key); 0 is off.
    settings = settings.withFusedRerankWindow(fusedRerankWindow);
    if (applied.sourceChannel()) {
      // #266: the source layer as its own retriever; served text changes, so it is a switch.
      System.out.println("[memory-server] retrieval: SOURCE CHANNEL ON — recall fuses source text");
    }
    // The configuration is part of the evidence: record it beside anything this server produces.
    System.out.println("[memory-server] retrieval: " + settings.describe());
    return settings;
  }

  /**
   * The retrieval, dreaming and surface settings as the {@code memory.server.*} properties set them
   * (#36): what applies where the profile leaves a section unset, and what {@code
   * profile.overridden} compares against where it sets one. An invalid value stops the server.
   *
   * <p>Recency was reachable in the API and not from configuration, so it could not be ablated on a
   * running server -- and E62 needs exactly that. It re-ranks on occurredAt, which the benchmark
   * harness derives from a chunk's position in its document, so on a corpus that corrects itself
   * later in the text this stage is already doing part of what "prefer the later statement" asks
   * the reader to do. Whether those overlap is a measurement, and it needs a switch to take it.
   *
   * <p>No dreaming trigger or stage is on by default, on purpose: no cadence or stage has been
   * measured here (#31), so a default would be a guess every later result depended on.
   */
  @Bean
  public com.integrallis.memory.server.profile.MemoryProfile.PropertySettings profileProperties(
      @Value("${memory.server.retrieval.mode:hybrid}") String mode,
      @Value("${memory.server.retrieval.graph-hops:0}") int graphHops,
      @Value("${memory.server.retrieval.narrate-expansion:true}") boolean narrateExpansion,
      @Value("${memory.server.retrieval.recency:0.80}") String recency,
      @Value("${memory.server.retrieval.source-channel:false}") boolean sourceChannel,
      @Value("${memory.server.retrieval.fusion:rrf}") String fusion,
      @Value("${memory.server.retrieval.temporal-window:false}") boolean temporalWindow,
      @Value("${memory.server.retrieval.entity-boost:false}") boolean entityBoost,
      @Value("${memory.server.retrieval.trust-quota:1.0}") double trustQuota,
      @Value("${memory.server.dreaming.trigger.every-turns:0}") int everyTurns,
      @Value("${memory.server.dreaming.trigger.every-admissions:0}") int everyAdmissions,
      @Value("${memory.server.dreaming.trigger.on-session-end:false}") boolean onSessionEnd,
      @Value("${memory.server.dreaming.trigger.schedule:}") String schedule,
      @Value("${memory.server.dreaming.stages.duplicate-merge:false}") boolean duplicateMerge,
      @Value("${memory.server.dreaming.stages.stale-invalidation:false}") boolean staleInvalidation,
      @Value("${memory.server.dreaming.stages.verification-backfill:false}")
          boolean verificationBackfill,
      @Value("${memory.server.dreaming.stages.pattern-notes:false}") boolean patternNotes,
      @Value("${memory.server.surfaces.tools:true}") boolean tools,
      @Value("${memory.server.surfaces.projection:true}") boolean projection) {
    var stages = new java.util.ArrayList<String>();
    var flags =
        java.util.List.of(duplicateMerge, staleInvalidation, verificationBackfill, patternNotes);
    for (int i = 0; i < flags.size(); i++) {
      if (flags.get(i)) {
        stages.add(com.integrallis.memory.core.dreaming.DreamStages.NAMES.get(i));
      }
    }
    return new com.integrallis.memory.server.profile.MemoryProfile.PropertySettings(
        new com.integrallis.memory.server.profile.MemoryProfile.Retrieval(
            mode,
            graphHops,
            narrateExpansion,
            recency,
            sourceChannel,
            fusion,
            temporalWindow,
            entityBoost,
            trustQuota),
        new com.integrallis.memory.server.profile.MemoryProfile.Dreaming(
            everyTurns, everyAdmissions, onSessionEnd, schedule, stages),
        new com.integrallis.memory.server.profile.MemoryProfile.Surfaces(tools, projection));
  }

  /**
   * The HTTP surfaces served beside the memory API (#36): the profile's {@code surfaces} section
   * when it sets one, otherwise {@code memory.server.surfaces.*}. {@code SurfaceGate} enforces it.
   */
  @Bean
  public com.integrallis.memory.server.profile.MemoryProfile.Surfaces surfaces(
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.server.profile.MemoryProfile.PropertySettings properties) {
    var surfaces = profile.surfacesOr(properties);
    System.out.println(
        "[memory-server] surfaces: tools="
            + (surfaces.tools() ? "on" : "OFF")
            + " projection="
            + (surfaces.projection() ? "on" : "OFF"));
    return surfaces;
  }

  /**
   * {@code memory.server.rerank.difficulty-gate} (#289), checked against what it gates: it decides
   * when to skip the reranker by reading the semantic ranking, so a gate with the reranker off or
   * with lexical-only retrieval would never act. Such a configuration stops the server rather than
   * running as if the gate were in force.
   */
  static float difficultyGate(float gate, boolean rerank, String mode) {
    if (!(gate >= 0.0f && gate <= 1.0f)) {
      throw new IllegalArgumentException(
          "memory.server.rerank.difficulty-gate must be in [0, 1] (0 is off): " + gate);
    }
    if (gate > 0.0f && !rerank) {
      throw new IllegalArgumentException(
          "memory.server.rerank.difficulty-gate="
              + gate
              + " needs memory.server.rerank.enabled=true: the gate only decides when to skip"
              + " the reranker, so with no reranker it would do nothing");
    }
    if (gate > 0.0f && "lexical".equals(mode)) {
      throw new IllegalArgumentException(
          "memory.server.rerank.difficulty-gate="
              + gate
              + " reads the semantic ranking, and memory.server.retrieval.mode=lexical has none");
    }
    return gate;
  }

  /** Read a local, explicitly selected allocation document; blank means off. */
  static com.integrallis.memory.api.packing.BudgetSlices contextSlices(String location) {
    if (location.isBlank()) return null;
    // Configuration is local data, never an arbitrary URL fetched at startup.
    var windowsDrive = location.matches("[A-Za-z]:[\\\\/].*");
    if (location.contains(":")
        && !windowsDrive
        && !location.startsWith("classpath:")
        && !location.startsWith("file:")) {
      throw new IllegalArgumentException(
          "context slices must use a local file or classpath resource");
    }
    var path =
        location.contains(":") && !windowsDrive
            ? location
            : java.nio.file.Path.of(location).toUri().toString();
    var resource = new org.springframework.core.io.DefaultResourceLoader().getResource(path);
    try (var input = resource.getInputStream()) {
      var bytes = input.readNBytes(65537);
      if (bytes.length > 65536) throw new IllegalArgumentException("context slices exceed 64 KiB");
      return com.integrallis.memory.api.packing.BudgetSlices.read(
          new java.io.StringReader(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException("cannot read context slice configuration", e);
    }
  }

  /**
   * {@code memory.server.retrieval.intent-gate} (#391): {@code off} (none) or {@code heuristic}.
   * {@code model} is the issue's third value, and is refused: no model-backed intent classifier
   * exists in this codebase, and accepting the value would run with no gate while reporting one.
   */
  static com.integrallis.memory.api.inference.IntentClassifier intentClassifier(
      String gate, boolean rerank) {
    return switch (gate.strip().toLowerCase(java.util.Locale.ROOT)) {
      case "off" -> null;
      // The gate's only effect is skipping the reranker, so with none it would do nothing while
      // /config reported it on: refused, as a difficulty gate without the reranker is.
      case "heuristic" -> {
        if (!rerank) {
          throw new IllegalArgumentException(
              "memory.server.retrieval.intent-gate=heuristic needs memory.server.rerank.enabled=true:"
                  + " the gate only decides when to skip the reranker, so with no reranker it would"
                  + " do nothing");
        }
        yield new com.integrallis.memory.core.inference.HeuristicIntentClassifier();
      }
      case "model" ->
          throw new IllegalArgumentException(
              "memory.server.retrieval.intent-gate=model: no model-backed intent classifier exists"
                  + " yet (#391 item 3); use heuristic or off");
      default ->
          throw new IllegalArgumentException(
              "unknown memory.server.retrieval.intent-gate '"
                  + gate
                  + "' — expected off or heuristic");
    };
  }

  /** The CONFIG line's intent-gate suffix: empty when off, the normalised value otherwise. */
  static String intentGateSuffix(String intentGate) {
    var normalised = intentGate.strip().toLowerCase(java.util.Locale.ROOT);
    return "off".equals(normalised) ? "" : " intentGate=" + normalised;
  }

  /**
   * The deployment's policy as one object (#36): a shipped profile ({@code swe}, {@code harness},
   * {@code enterprise}, {@code assistant}, #41) or a profile file when {@code
   * memory.server.profile} names one (which then supplies every policy setting below), otherwise
   * the individual properties, as the profile {@code adhoc}. Everything that applies policy reads
   * this bean, so a setting means the same thing on every path.
   */
  @Bean
  public com.integrallis.memory.server.profile.MemoryProfile memoryProfile(
      @Value("${memory.server.profile:}") String profileFile,
      @Value("${memory.server.admission.supersede:true}") boolean supersede,
      @Value("${memory.server.admission.policy.may-admit:ALL}") String mayAdmit,
      @Value("${memory.server.admission.policy.may-supersede:ALL}") String maySupersede,
      @Value("${memory.server.admission.policy.scopes:}") String scopePolicies,
      @Value("${memory.server.isolation.require-agent:false}") boolean requireAgent,
      @Value("${memory.server.isolation.require-session:false}") boolean requireSession,
      @Value("${memory.server.isolation.agent-private:false}") boolean agentPrivate,
      @Value("${memory.server.isolation.grants:}") String agentGrants,
      @Value("${memory.server.validation.validator:none}") String validatorKind,
      @Value("${memory.server.validation.file-root:}") String validationRoot,
      @Value("${memory.server.events.enabled:false}") boolean eventsEnabled,
      @Value("${memory.server.review.enabled:false}") boolean reviewQueue,
      @Value("${memory.server.admission.supersede-types:}") String supersedeTypes,
      @Value("${memory.server.lifecycle.decay:}") String decay,
      com.integrallis.memory.server.profile.MemoryProfile.PropertySettings settingsProperties)
      throws java.io.IOException {
    if (profileFile != null && !profileFile.isBlank()) {
      // A shipped profile by name (#41: swe, harness, enterprise, assistant), or a file.
      var profile = com.integrallis.memory.server.profile.ProfileLoader.resolve(profileFile);
      System.out.println(
          "[memory-server] profile: "
              + profile.name()
              + " ("
              + profile.hash()
              + ") from "
              + profileFile.trim());
      // The profile wins (#245, owner decision option B); each property it discards is named
      // here and on /config as profile.overridden, so the setting is not silently ignored.
      var overridden =
          new java.util.ArrayList<>(
              profile.overriddenBy(
                  supersede,
                  mayAdmit,
                  maySupersede,
                  scopePolicies,
                  requireAgent,
                  requireSession,
                  agentPrivate,
                  agentGrants,
                  validatorKind,
                  validationRoot,
                  eventsEnabled,
                  reviewQueue,
                  supersedeTypes,
                  decay));
      // #36: the retrieval, dreaming and surface properties, for the sections the profile sets.
      overridden.addAll(profile.overriddenBy(settingsProperties));
      profileOverridden = java.util.List.copyOf(overridden);
      for (var property : profileOverridden) {
        LOG.warn(
            "{} is set to a value the profile '{}' overrides; the profile's value applies",
            property,
            profile.name());
      }
      return profile;
    }
    return new com.integrallis.memory.server.profile.MemoryProfile(
        "adhoc",
        supersede,
        mayAdmit,
        maySupersede,
        scopePolicies,
        requireAgent,
        requireSession,
        agentPrivate,
        agentGrants,
        validatorKind,
        validationRoot,
        eventsEnabled,
        reviewQueue,
        supersedeTypes,
        decay);
  }

  /**
   * When dreaming runs without being asked (#30): every N turns, every M admitted memories, on
   * session end, on a schedule. Every one is off by default, on purpose: no cadence has been
   * measured here (#31 sweeps them), so a default would be a guess every later result depended on.
   * An out-of-range value or a schedule that is not an ISO-8601 duration stops the server.
   */
  @Bean
  public com.integrallis.memory.core.dreaming.DreamTriggers dreamTriggers(
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.server.profile.MemoryProfile.PropertySettings properties) {
    // The profile's dreaming section when it sets one (#36), otherwise the properties.
    var triggers = profile.dreamingOr(properties).triggers();
    System.out.println("[memory-server] dreaming triggers: " + triggers.describe());
    return triggers;
  }

  /**
   * The built-in dreaming stages a run calls (#28), one switch each, in {@link
   * com.integrallis.memory.core.dreaming.DreamStages#NAMES} order. Every one is off by default: no
   * stage has an evidence row here (#31 measures them), so with none on a run is the identity stage
   * alone. No stage needs a model. Switching one on beside an application's own {@code Dream} bean
   * stops the server, because only one job can run.
   */
  @Bean
  public DreamStageSwitches dreamStageSwitches(
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.server.profile.MemoryProfile.PropertySettings properties) {
    // The profile's dreaming section when it sets one (#36), otherwise the properties.
    var on = profile.dreamingOr(properties).stages();
    System.out.println("[memory-server] dreaming stages: " + (on.isEmpty() ? "none" : on));
    return new DreamStageSwitches(on);
  }

  /** The dreaming stages switched on, in run order; empty when none is. */
  public record DreamStageSwitches(java.util.List<String> enabled) {}

  /** Owns the directory before any journal, attachment log or vector rebuild is opened. */
  @Bean(destroyMethod = "close")
  MemoryDirectory memoryDirectory(@Value("${memory.server.data-dir:}") String dataDir) {
    return MemoryDirectory.open(dataDir);
  }

  /**
   * Tenant role ladders are parsed before constructing resources; malformed policy fails startup.
   */
  private static com.integrallis.memory.api.admission.RoleLadders configuredRoles(
      org.springframework.core.env.Environment environment) {
    var roleConfiguration =
        org.springframework.boot.context.properties.bind.Binder.get(environment)
            .bind(
                "memory.server.roles",
                org.springframework.boot.context.properties.bind.Bindable
                    .<java.util.Map<String, java.util.Map<String, String>>>of(
                        org.springframework.core.ResolvableType.forType(
                            new org.springframework.core.ParameterizedTypeReference<
                                java.util.Map<
                                    String, java.util.Map<String, String>>>() {}.getType())))
            .orElse(java.util.Map.of());
    var ladders = new java.util.LinkedHashMap<String, String>();
    roleConfiguration.forEach(
        (tenant, setting) -> {
          if (!setting.keySet().equals(java.util.Set.of("ladder"))) {
            throw new IllegalArgumentException("memory.server.roles entries require only a ladder");
          }
          ladders.put(tenant, setting.get("ladder"));
        });
    return new com.integrallis.memory.api.admission.RoleLadders(ladders);
  }

  /**
   * The partition ACLs (#459 S3), held by the memory beside its attachments so they persist
   * wherever attachments do. The request gate and the membership routes take them from here; they
   * describe who may reach a partition and hold no memory.
   */
  @Bean
  com.integrallis.memory.security.PartitionAcls partitionAcls(Memory memory) {
    return memory.partitionAcls();
  }

  @Bean(destroyMethod = "close")
  public Memory memory(
      Embedder embedder,
      org.springframework.core.env.Environment environment,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      TypeRegistry types,
      RetrievalSettings retrieval,
      @Value("${memory.server.rerank.enabled:false}") boolean rerank,
      StageModels models,
      @Value("${memory.server.rerank.over-fetch:3}") int rerankOverFetch,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.inference.Reranker>
          rerankers,
      MemoryDirectory directoryOwner,
      @Value("${memory.server.index:vectors}") String indexKind,
      @Value("${memory.server.vectors.rebuild:false}") boolean rebuildVectors,
      @Value("${memory.server.vectors.retain-generations:2}") int vectorsRetainGenerations,
      @Value("${memory.server.admission.last-write-wins:false}") boolean lastWriteWins,
      @Value("${memory.server.retrieval.deepening:16}") int recallDeepening,
      @Value("${memory.server.retrieval.exclude-stale:false}") boolean excludeStale,
      @Value("${memory.server.retrieval.append-current-version:false}")
          boolean appendCurrentVersion,
      @Value(
              "${memory.server.claims.max-per-record:"
                  + com.integrallis.memory.core.MemoryStore.DEFAULT_MAX_CLAIMS_PER_RECORD
                  + "}")
          int maxClaimsPerRecord,
      @Value("${memory.server.admission.repetition-counter:false}") boolean repetitionCounter,
      @Value("${memory.server.admission.source-layer:false}") boolean sourceLayer,
      @Value("${memory.server.derived.on-source-retired:off}") String derivedOnSourceRetired,
      @Value("${memory.server.audit.journal:}") String journalFile,
      @Value("${memory.server.tasks.outcome-gate:false}") boolean taskOutcomeGate,
      @Value("${memory.server.secrets.redact:true}") boolean secretsRedact,
      @Value("${memory.server.context.packing:greedy}") String contextPacking,
      @Value("${memory.server.context.budget-tokens:0}") int contextBudgetTokens,
      @Value("${memory.server.context.slices:}") String contextSlices,
      @Value("${memory.server.context.tiers.enabled:false}") boolean contextTiersEnabled,
      @Value("${memory.server.context.tiers.summaries:false}") boolean contextTierSummaries,
      @Value("${memory.server.context.tiers.pointers:false}") boolean contextTierPointers,
      @Value("${memory.server.context.tiers.expand:false}") boolean contextTierExpand,
      @Value("${memory.server.context.tiers.max-windows:1000}") int contextMaxWindows,
      @Value("${memory.server.context.tiers.window-lifetime:PT5M}") String contextWindowLifetime,
      @Value("${memory.server.erasure.purge-window:PT24H}") String purgeWindow,
      @Value("${memory.server.erasure.purge-margin:PT1H}") String purgeMargin,
      @Value("${memory.server.erasure.purge-batch:100}") int purgeBatch,
      @Value("${memory.server.erasure.ledger:}") String erasureLedger,
      @Value("${memory.server.retrieval.intent-gate:off}") String intentGate,
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.api.inference.PredicateResolver predicateResolver,
      com.integrallis.memory.api.inference.PredicateVocabulary vocabulary,
      com.integrallis.memory.core.dreaming.DreamTriggers dreamTriggers,
      DreamStageSwitches dreamStages,
      org.springframework.beans.factory.ObjectProvider<com.integrallis.memory.core.dreaming.Dream>
          dreams,
      // Admission switches (#69, #56, #70, #269, #389), composed by AdmissionWiring; all off.
      @Value("${memory.server.admission.near-duplicate-similarity:0.90}") double nearDuplicate,
      @Value("${memory.server.admission.near-duplicate-rejection.enabled:false}")
          boolean rejectNearDuplicates,
      @Value("${memory.server.admission.near-duplicate-rejection.cosine:0.97}") double rejectCosine,
      @Value("${memory.server.admission.near-duplicate-rejection.jaccard:0.5}")
          double rejectJaccard,
      @Value("${memory.server.admission.update-gate:0}") double updateGate,
      @Value("${memory.server.facts.salience:all}") String salience,
      @Value("${memory.server.facts.attribution:off}") String attribution,
      @Value("${memory.server.admission.quota.max-per-writer:}") String quotaMaxPerWriter,
      @Value("${memory.server.admission.decision-gate.enabled:false}") boolean decisionGate,
      // One default for each threshold, the store's own (#456 review D7).
      @Value(
              "${memory.server.admission.decision-gate.duplicate-threshold:"
                  + com.integrallis.memory.core.MemoryStore.DEFAULT_GATE_DUPLICATE_AT
                  + "}")
          double gateDuplicateAt,
      @Value(
              "${memory.server.admission.decision-gate.contradiction-threshold:"
                  + com.integrallis.memory.core.MemoryStore.DEFAULT_GATE_CONTRADICTS_AT
                  + "}")
          double gateContradictsAt,
      @Value("${memory.server.admission.decision-gate.timeout:PT10S}") String gateTimeout,
      @Value("${memory.server.projection.index-max-entries:0}") int indexMaxEntries,
      @Value("${memory.server.projection.index-max-tokens:0}") int indexMaxTokens,
      @Value("${memory.server.projection.index-tokenizer:}") String indexTokenizer,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.admission.TypedDecisionGate>
          decisionGates,
      org.springframework.beans.factory.ObjectProvider<ObjectStorage.Settings> objectStorages,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.server.consolidation.ConsolidationService>
          consolidations) {
    // Refused on every index, so the setting means the same thing wherever it is read: one that
    // only the vectors index checked would boot silently with index=brute (review of #525).
    requireVectorsRetention(vectorsRetainGenerations);
    var dataDir = directoryOwner.configured();
    // Off when no ObjectStorage configuration is in the context (a sliced test context).
    var objectStorage = objectStorages.getIfAvailable(ObjectStorage.Settings::none);
    var roles = configuredRoles(environment);
    var builder =
        Memory.builder()
            .embedder(embedder)
            .types(types)
            .retrieval(retrieval)
            .dreaming(dreamTriggers)
            // Task scopes (#292): promote only a verified success when on. Off by default, so the
            // scope ships as hygiene; /config reports it as taskOutcomeGate.
            .taskOutcomeGate(taskOutcomeGate)
            // Every caller write that states no trust is held as the writer's source is (#651): the
            // catalog tool, promotions, task successes and projection edits as well as the routes
            // that grant trust themselves.
            .writerTrust(writerTrust(trustPolicy))
            // Packed recall context (#73), POST /api/v1/memories/context: greedy with no ceiling
            // unless set; /config reports contextPacking and contextBudgetTokens.
            .contextPacking(contextStrategy(contextPacking), contextBudget(contextBudgetTokens))
            .contextSlices(contextSlices(contextSlices))
            .contextTiers(
                new com.integrallis.memory.api.packing.ContextTiers(
                    contextTiersEnabled,
                    contextTierSummaries,
                    contextTierPointers,
                    contextTierExpand))
            .contextWindows(contextMaxWindows, java.time.Duration.parse(contextWindowLifetime))
            // The capped MEMORY.md (#135): off (0) unless set; the served projection and the
            // directory a sync writes cap alike. /config reports projection.indexMaxEntries.
            .projectionPolicy(projectionPolicy(indexMaxEntries, indexMaxTokens, indexTokenizer))
            // #463: secrets are redacted on write unless switched off; /config reports it.
            .secretRedaction(secretsRedact)
            // Erasure purges in the background, by erasedAt + the window (#317). Resumed once
            // every store has registered its purge step (erasureResume), not on build.
            .purgeWindow(java.time.Duration.parse(purgeWindow))
            .purgeSchedule(java.time.Duration.parse(purgeMargin), purgeBatch)
            .resumeErasuresOnBuild(false)
            // The intent gate (#391): off unless memory.server.retrieval.intent-gate names one.
            .intentClassifier(intentClassifier(intentGate, rerank))
            // Every admission, from every route, reaches the consolidation tiers through one
            // governor (#561): promotions and compaction summaries as well as REST writes. Read
            // when a decision arrives, since the service reads this bean back. A no-op while
            // consolidation is off, the default.
            .governor(
                decision -> {
                  var consolidation = consolidations.getIfAvailable();
                  if (consolidation != null) {
                    consolidation.governor().onAdmission(decision);
                  }
                })
            // A removal reaches a tier no write has built since a restart (#566): the facade has
            // the service build it first. A no-op while consolidation is off.
            .tierBuilder(
                scope -> {
                  var consolidation = consolidations.getIfAvailable();
                  if (consolidation != null) {
                    consolidation.buildTier(scope);
                  }
                });
    // The dreaming job (#29): a Dream bean when the application defines one, otherwise the
    // identity stage alone. /config reports which ("dreaming.dream").
    dreams.ifAvailable(builder::dream);
    // The built-in stages (#28), when any is switched on; /config reports them as
    // dreaming.stages. Beside a Dream bean the server refuses to start, naming both.
    if (!dreamStages.enabled().isEmpty()) {
      if (dreams.getIfAvailable() != null) {
        throw new IllegalStateException(
            "memory.server.dreaming.stages."
                + dreamStages.enabled().getFirst()
                + " is on, and the application also defines a Dream bean; a run calls one job:"
                + " switch the stages off or remove the bean");
      }
      builder.dreamStages(dreamStages.enabled());
    }
    // Supersession, switchable. It was not, until 2026-09-10: AdmissionSettings carried
    // withoutContradictionDetection() and nothing outside a unit test could reach it, so the
    // server always adjudicated and the one arm that separates ATOMISING from ADJUDICATING could
    // not be run at all. That arm is the decisive cell of the attribution question -- graph
    // memory already extracts claims, so if extraction alone carries the effect the contribution
    // belongs to that line and not to this one. A toggle nobody can set is an experiment nobody
    // can run.
    // #389: the retired single threshold stops the server rather than being silently ignored.
    AdmissionWiring.refuseRetiredNearDuplicateThreshold(environment);
    com.integrallis.memory.server.profile.ProfileApplier.beforeBuild(
        builder,
        profile,
        AdmissionWiring.settings(
            sourceLayer,
            nearDuplicate,
            rejectNearDuplicates,
            rejectCosine,
            rejectJaccard,
            updateGate,
            salience,
            attribution));
    // The audit trail. Off unless a path is given, because every row in EVIDENCE.md was measured
    // without one and a stage that starts writing to disk because it was merged is a stage that
    // changed a measurement nobody asked it to change. Opening is fatal on purpose: a journal that
    // silently failed to open is indistinguishable from a store that made no decisions.
    java.util.Optional<com.integrallis.memory.api.admission.AdmissionJournal> journal =
        journalFile == null || journalFile.isBlank()
            ? java.util.Optional.empty()
            : java.util.Optional.of(
                // quiet() per the SPI's own contract: losing an audit line is bad, losing the
                // customer's memory because the audit disk filled is worse. This wiring path was
                // the one place that did not honour it.
                com.integrallis.memory.api.admission.AdmissionJournal.quiet(
                    writerOpened(
                        com.integrallis.memory.api.admission.AdmissionJournal.toFile(
                            java.nio.file.Path.of(journalFile)))));
    journal.ifPresent(j -> System.out.println("[memory-server] audit journal: " + journalFile));
    // The object-store durable floor (#61), off unless memory.server.storage.backend names one:
    // the same four logs as below, kept in the data directory and shipped to the bucket.
    com.integrallis.memory.store.vectors.ObjectStoreFloor floor = null;
    if (objectStorage.enabled()) {
      var ledgerFile =
          erasureLedger != null && !erasureLedger.isBlank()
              ? java.nio.file.Path.of(erasureLedger)
              : java.nio.file.Path.of(dataDir == null ? "" : dataDir).resolve("erasures.log");
      floor = ObjectStorage.open(objectStorage, dataDir, ledgerFile);
      builder.persistentIn(floor);
      System.out.println(
          "[memory-server] persistence: "
              + java.nio.file.Path.of(dataDir).toAbsolutePath()
              + " with an object-store floor: "
              + objectStorage.backend()
              + " prefix="
              + floor.describe().get("prefix")
              + " generation="
              + floor.currentGeneration()
              + (floor.restored()
                  ? " (restored from the bucket in " + floor.restoreMillis() + " ms)"
                  : ""));
    } else if (dataDir != null && !dataDir.isBlank()) {
      var directory = java.nio.file.Path.of(dataDir);
      System.out.println("[memory-server] persistence: " + directory.toAbsolutePath());
      // The Spring-owned directory lease was acquired before this bean was invoked. It is
      // released after this Memory closes, including when startup fails before build().
      builder.documentStore(
          new com.integrallis.memory.store.embedded.FileDocumentStore(
              directory.resolve("memories.log")));
      builder.sessionStore(
          new com.integrallis.memory.store.embedded.FileDocumentStore(
              directory.resolve("sessions.log")));
      // Preserve the durable ledger when stores are opened under the Spring-owned lease.
      builder.erasureLedger(
          new com.integrallis.memory.store.embedded.FileErasureLedger(
              erasureLedger != null && !erasureLedger.isBlank()
                  ? java.nio.file.Path.of(erasureLedger)
                  : directory.resolve("erasures.log")));
      // A read-only attachment is an access-control decision; a restart must not widen it (#222).
      builder.attachmentStore(
          new com.integrallis.memory.store.embedded.FileDocumentStore(
              directory.resolve("attachments.log")));
    } else {
      System.out.println("[memory-server] persistence: OFF (in-memory; restarts lose everything)");
    }
    // The retrieval index, chosen explicitly and never switched by another setting. `brute` is an
    // exact scan; `vectors` is the library's ANN over its own storage, memory-mapped when a data
    // directory is set. Exactness is what is being traded, so the trade stays a property an
    // operator types rather than a consequence of turning on persistence.
    //
    // Default flipped to `vectors` on 2026-09-08 (E86). The pre-registered condition was a
    // measured recall comparison against exact search, and it ran twice: recall@10 1.0000 on
    // 20,009 vectors at 768-d, and 0.9960 on 12,570 at 384-d, with 1.9x-3.7x lower latency.
    // Perfect recall is also what makes the swap safe for continuity: the two indexes returned
    // the same ten records, so no earlier result measured on brute force is invalidated.
    //
    // What it does not license: 40/40 perfect means the index was never stressed at this size.
    // `brute` remains available and remains the instrument to compare against when the corpus
    // grows an order of magnitude, where the recall loss and the speed gain move in opposite
    // directions.
    if (floor != null) {
      installFloorIndex(
          builder, floor, indexKind, embedder, rebuildVectors, vectorsRetainGenerations);
    } else {
      installIndex(builder, indexKind, embedder, dataDir, rebuildVectors, vectorsRetainGenerations);
    }
    var rerankModel = models.rerank().configured();
    if (rerank) {
      // The configuration is part of the evidence: a rerank arm and a plain arm must be
      // distinguishable from their boot logs alone.
      System.out.println(
          "[memory-server] rerank: ON model=" + rerankModel + " overFetch=" + rerankOverFetch);
      builder.reranker(rerankers.getObject(), rerankOverFetch);
    }
    // One line that fully identifies the arm. The reranker used to be absent from it -- described
    // separately, in a comment, as something callers "must record beside" the retrieval line --
    // and so a rerank arm and a plain arm produced byte-identical boot logs. Five hours of a bench
    // box were spent before anyone could tell they were the same run twice.
    System.out.println(
        "[memory-server] CONFIG "
            + retrieval.describe()
            + " rerank="
            + (rerank ? rerankModel + "/overFetch=" + rerankOverFetch : "off")
            + " persistence="
            + (dataDir == null || dataDir.isBlank() ? "off" : dataDir)
            + " index="
            + indexKind
            + intentGateSuffix(intentGate));
    // Attached before build() (#317), so no pass runs with the journal detached; with no audit
    // journal configured, the deployment says it has none.
    builder.admissionJournal(
        journal.orElseGet(com.integrallis.memory.api.admission.AdmissionJournal::none));
    var memory = builder.build();
    // Every policy setting, from the one profile (#36): the path the ablation test exercises.
    com.integrallis.memory.server.profile.ProfileApplier.afterBuild(memory, profile);
    memory.engine().roleLadders(roles);
    memory.engine().admissionQuota(AdmissionWiring.quota(quotaMaxPerWriter));
    AdmissionWiring.installGate(
        memory,
        decisionGate,
        decisionGates.getIfAvailable(),
        gateDuplicateAt,
        gateContradictsAt,
        java.time.Duration.parse(gateTimeout));
    // The declared relation schema is authoritative for cardinality, and the extractor's per-record
    // guess is the fallback. Without this the store read only what a model wrote on each claim, so
    // a deployment could declare `language` multi-valued and be overruled every time -- see
    // docs/proposals/datomic-concepts.md, Predicate cardinality.
    memory.engine().predicateSchema(predicateResolver);
    // Measured 2026-09: on the FactConsolidation workload this scores 64.00% against 63.79% for
    // the cardinality-aware path and 33.38% with supersession off. Maintaining a current view is
    // worth about thirty points; inferring cardinality in order to do it is worth nothing there.
    // So this stopped being only an arm. It is still not a safe default, and the reason is the
    // workload rather than the result: that corpus is single-valued almost everywhere, and on a
    // relation that genuinely holds many values last-write-wins destroys every value but the
    // newest. Declared cardinality remains the default authority for exactly that reason.
    // What a summary or trunk does when a source it cites is retired (#267). Off by default: the
    // issue's rule moves the default only on a zero exclusive leak rate AND an unchanged
    // knowledge-update accuracy, and the accuracy arm has not been run. It decides only what the
    // store does to the derived record: with consolidation on, a correction, a PUT, a DELETE or a
    // forget re-derives the tier's summaries under every value, off included (#276, #267).
    memory
        .engine()
        .derivedSourcePolicy(
            com.integrallis.memory.api.model.DerivedSourcePolicy.parse(derivedOnSourceRetired));
    // #478: how deep a secured recall may fetch past records the caller is not served.
    memory.engine().recallDeepening(recallDeepening);
    // #58: an authored staleAfter applied at read time, off by default (maintenance closes it).
    memory.engine().excludeStale(excludeStale);
    // #520: a recall serving a historical record also serves its current version, off by default.
    memory.engine().appendCurrentVersion(appendCurrentVersion);
    // #503: the claim that would take a record past this many is refused (409).
    memory.engine().maxClaimsPerRecord(maxClaimsPerRecord);
    // #85: "strengthen on repetition" as an admission counter, off by default (unmeasured).
    memory.engine().repetitionCounter(repetitionCounter);
    if (lastWriteWins) {
      memory.engine().lastWriteWins(true);
      System.out.println(
          "[memory-server] admission: LAST-WRITE-WINS — declared cardinality ignored; every new"
              + " value retires the incumbent. Supported where relations are single-valued;"
              + " on a many-valued relation this discards every value but the newest.");
    }
    // The other half of what a declared vocabulary buys, and until 2026-09-07 the seam existed,
    // was tested, and was never installed: the store's equivalence stayed none() in every
    // deployment, so a vocabulary gave cardinality but no cross-name correction. Inert without a
    // vocabulary, since combined(discover()) then resolves nothing.
    memory
        .engine()
        .predicateEquivalence(
            com.integrallis.memory.api.inference.PredicateEquivalence.fromVocabulary(vocabulary));
    if (dataDir != null && !dataDir.isBlank()) {
      var restored = memory.reindexAll();
      if (restored > 0) {
        System.out.println("[memory-server] reindexed " + restored + " restored memories");
      }
    }
    return memory;
  }

  /**
   * The audit journal, opened by its only writer (#317): the server repairs what a crash left (a
   * stale rewrite copy, a torn final line) at once, as no reader may.
   */
  private static com.integrallis.memory.api.admission.AdmissionJournal.FileJournal writerOpened(
      com.integrallis.memory.api.admission.AdmissionJournal.FileJournal journal) {
    journal.deleteStaleRewrite();
    journal.cutTornTail();
    return journal;
  }

  /**
   * Resumes the erasures the ledger holds (#317) once every singleton exists, so the structured and
   * guarded sessions have registered their purge step, and before the web server accepts a request:
   * the restore guard re-erases what a restored backup brought back, and anything past its purge
   * deadline is purged at once and logged as late.
   */
  @Bean
  org.springframework.beans.factory.SmartInitializingSingleton erasureResume(Memory memory) {
    return () -> {
      // The server is the store's only writer: it repairs what a crash left (#317).
      memory.repairAsWriter();
      var resumed = memory.erasurePurge().resume();
      System.out.println(
          "[memory-server] erasures: window="
              + memory.engine().purgeWindow()
              + " restored-and-re-erased="
              + resumed.segmentsRestored()
              + " purged-late="
              + resumed.purgedLate()
              + " pending="
              + resumed.stillPending()
              + " guard-failures="
              + memory.erasurePurge().guardFailures());
    };
  }

  /**
   * The construction every scope is built under (#55), installed on the engine before any request
   * can reach it. Read off the beans the write path actually calls — the extractor injected into
   * the controller, the index the engine holds — so a stub, a disabled stage or a stale jar reports
   * what it is rather than what a property asked for.
   *
   * <p>Installing it does not write anything. Each scope's stored construction is compared with
   * this one at the scope's first admission after boot, and a new revision is recorded only when
   * they differ, which is how a restart under different settings becomes visible per scope.
   */
  @Bean
  public com.integrallis.memory.api.provenance.Construction construction(
      Memory memory,
      com.integrallis.memory.api.inference.FactExtractor factExtractor,
      com.integrallis.memory.api.inference.PredicateResolver predicateResolver,
      @Value("${memory.server.facts.vocabulary:}") String vocabularyFile,
      Embedder embedder) {
    var construction =
        com.integrallis.memory.server.provenance.ServerConstruction.of(
            memory, factExtractor, predicateResolver, vocabularyFile, embedder);
    memory.engine().construction(construction);
    System.out.println(
        "[memory-server] construction "
            + construction.fingerprint().substring(0, 12)
            + " extractor="
            + construction.extractorModel()
            + " index="
            + construction.index()
            + " commit="
            + construction.build().get("commit"));
    return construction;
  }

  /**
   * Every value {@code memory.server.index} accepts. {@code IndexRouteParityTest} runs the same
   * fixture through each one, so a route added here that answers differently from the exact scan
   * fails a test rather than a parity suite three modules away (#200).
   */
  static final java.util.List<String> INDEXES = java.util.List.of("brute", "vectors");

  /**
   * The retrieval index over the object-store floor (#61): {@code vectors} is the floor's
   * collection, shipped to the bucket beside the logs; {@code brute} stays the in-memory exact
   * scan, rebuilt from the restored records at boot.
   */
  static void installFloorIndex(
      Memory.Builder builder,
      com.integrallis.memory.store.vectors.ObjectStoreFloor floor,
      String indexKind,
      Embedder embedder,
      boolean rebuildVectors,
      int retainGenerations) {
    if (retainGenerations
            != com.integrallis.memory.store.vectors.VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS
        && "vectors".equals(indexKind)) {
      // The floor's collection is opened by ObjectStoreFloor, which keeps the default; a setting
      // that silently did nothing there would read as "retention does not matter" (#329).
      throw new IllegalStateException(
          "memory.server.vectors.retain-generations is not supported with an object-store floor"
              + " yet; the bucket's retention is memory.server.storage.retain-generations");
    }
    if (rebuildVectors) {
      throw new IllegalStateException(
          "memory.server.vectors.rebuild=true is not supported with an object-store floor yet:"
              + " the collection's generations are in the bucket as well as the data directory");
    }
    switch (indexKind) {
      case "brute" -> {
        builder.vectorIndex(
            new com.integrallis.memory.store.embedded.BruteForceVectorIndex(embedder.dimension()));
        System.out.println("[memory-server] index: brute (exact scan, in-memory)");
      }
      case "vectors" -> {
        var index = floor.vectorIndex(embedder).orElseThrow();
        builder.vectorIndex(index);
        System.out.println(
            "[memory-server] index: vectors dim="
                + embedder.dimension()
                + " storage=object-store "
                + floor.describe().get("vectors"));
      }
      default ->
          throw new IllegalArgumentException(
              "unknown index '" + indexKind + "' — expected one of " + INDEXES);
    }
  }

  /**
   * Installs the retrieval index {@code indexKind} names on {@code builder}. {@code brute} installs
   * nothing, leaving the builder's own exact scan in place.
   *
   * @throws IllegalArgumentException if {@code indexKind} is not one of {@link #INDEXES}
   */
  /**
   * Refuses a {@code memory.server.vectors.retain-generations} outside 1 to {@link
   * com.integrallis.memory.store.vectors.VectorCollectionIndex#MAX_RETAIN_GENERATIONS}, whatever
   * the index (review of #525).
   */
  static void requireVectorsRetention(int retain) {
    var max = com.integrallis.memory.store.vectors.VectorCollectionIndex.MAX_RETAIN_GENERATIONS;
    if (retain < 1 || retain > max) {
      throw new IllegalStateException(
          "memory.server.vectors.retain-generations must be between 1 and "
              + max
              + " (the current generation included): "
              + retain);
    }
  }

  static void installIndex(
      Memory.Builder builder,
      String indexKind,
      Embedder embedder,
      String dataDir,
      boolean rebuildVectors) {
    installIndex(
        builder,
        indexKind,
        embedder,
        dataDir,
        rebuildVectors,
        com.integrallis.memory.store.vectors.VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS);
  }

  /**
   * {@link #installIndex(Memory.Builder, String, Embedder, String, boolean)}, keeping {@code
   * retainGenerations} vectors generations on disk ({@code
   * memory.server.vectors.retain-generations}, #329).
   */
  static void installIndex(
      Memory.Builder builder,
      String indexKind,
      Embedder embedder,
      String dataDir,
      boolean rebuildVectors,
      int retainGenerations) {
    switch (indexKind) {
      case "brute" -> System.out.println("[memory-server] index: brute (exact scan, in-memory)");
      case "vectors" -> {
        var dimension = embedder.dimension();
        var index = vectorsIndex(embedder, dimension, dataDir, rebuildVectors, retainGenerations);
        builder.vectorIndex(index);
        var space = index.embeddingSpace();
        System.out.println(
            "[memory-server] index: vectors dim="
                + dimension
                + " storage="
                + (dataDir == null || dataDir.isBlank() ? "in-memory" : "mmap")
                + " recipe="
                + (space.isEmpty()
                    ? "none (the embedder declares no identity)"
                    : space.get("model") + " " + space.get("version") + " " + space.get("hash")));
      }
      default ->
          throw new IllegalArgumentException(
              "unknown index '" + indexKind + "' — expected one of " + INDEXES);
    }
  }

  /**
   * The vectors index, bound to the embedder's recipe whenever the embedder can name its model.
   *
   * <p>A persistent collection built under one recipe refuses an embedder with another (#34), and
   * the server does not start: a mixed space degrades every recall without a single error, so a
   * failed boot is the cheaper outcome. The one sanctioned way to change models is {@code
   * memory.server.vectors.rebuild=true}: the whole collection is deleted and recreated under the
   * new recipe, and the boot-time {@code reindexAll} then re-embeds every record from the document
   * store, because none of them is in the new index. Only the derived index is deleted — the
   * records themselves are untouched.
   */
  static com.integrallis.memory.store.vectors.VectorCollectionIndex vectorsIndex(
      Embedder embedder, int dimension, String dataDir, boolean rebuild) {
    return vectorsIndex(
        embedder,
        dimension,
        dataDir,
        rebuild,
        com.integrallis.memory.store.vectors.VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS);
  }

  /**
   * {@link #vectorsIndex(Embedder, int, String, boolean)} keeping {@code retainGenerations}
   * generation directories on disk (#329); it has no effect on an in-memory index.
   */
  static com.integrallis.memory.store.vectors.VectorCollectionIndex vectorsIndex(
      Embedder embedder, int dimension, String dataDir, boolean rebuild, int retainGenerations) {
    var recipe =
        embedder
            .identity()
            .map(id -> com.integrallis.memory.store.vectors.EmbeddingRecipes.of(id, dimension));
    if (dataDir == null || dataDir.isBlank()) {
      if (rebuild) {
        System.out.println(
            "[memory-server] vectors: rebuild requested with no data directory; an in-memory"
                + " index starts empty on every boot, so there is nothing to rebuild");
      }
      return recipe
          .map(com.integrallis.memory.store.vectors.VectorCollectionIndex::inMemory)
          .orElseGet(
              () -> com.integrallis.memory.store.vectors.VectorCollectionIndex.inMemory(dimension));
    }
    var root = java.nio.file.Path.of(dataDir).toAbsolutePath().resolve("vectors");
    if (rebuild) {
      var target =
          recipe.orElseThrow(
              () ->
                  new IllegalStateException(
                      "memory.server.vectors.rebuild=true needs an embedder that declares its"
                          + " model identity; this one declares none, so the rebuilt collection"
                          + " could not record which model filled it"));
      System.out.println(
          "[memory-server] vectors: REBUILD — deleting the collection at "
              + root
              + " and re-embedding every record under "
              + target.modelId()
              + " "
              + target.modelVersion()
              + ". Remove memory.server.vectors.rebuild once this boot completes.");
      return com.integrallis.memory.store.vectors.VectorCollectionIndex.rebuildIn(
          root, target, retainGenerations);
    }
    try {
      return recipe
          .map(
              r ->
                  com.integrallis.memory.store.vectors.VectorCollectionIndex.persistentIn(
                      root, r, retainGenerations))
          .orElseGet(
              () ->
                  com.integrallis.memory.store.vectors.VectorCollectionIndex.persistentIn(
                      root, dimension, retainGenerations));
    } catch (com.integrallis.memory.store.vectors.EmbeddingSpaceMismatchException refused) {
      throw new IllegalStateException(
          refused.getMessage()
              + "\nOn the memory server: restart once with memory.server.vectors.rebuild=true to"
              + " rebuild the index and re-embed every record from the document store"
              + " (docs/embedding-recipe.md).",
          refused);
    }
  }
}
