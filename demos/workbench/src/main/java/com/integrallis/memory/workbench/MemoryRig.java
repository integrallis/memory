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
package com.integrallis.memory.workbench;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.models.api.TextGenerationModel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.modeljars.ModelJars;
import org.springframework.stereotype.Component;

/**
 * The engine under the workbench: this library end to end, with real in-process models.
 *
 * <p>The reference app addressed memories by {@code (userId, namespace)}; those map here as {@code
 * MemoryScope(tenant = namespace, scope = userId)}, and workbench memories carry tenant visibility
 * because the reference's namespace was a shared knowledge space by design.
 *
 * <p>Models load once, lazily, off the request path. Everything here is synchronous — the compat
 * layer wraps these calls reactively where the copied application expects Reactor.
 */
@Component
public class MemoryRig implements AutoCloseable {

  private static final String EMBEDDER_MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  private static final String CHAT_MODEL =
      "org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1";

  /** The reference's default namespace, kept so its defaults keep meaning something. */
  public static final String NAMESPACE = "demo";

  private final Object lifecycle = new Object();
  private final LinkedHashSet<String> subjects = new LinkedHashSet<>(List.of("demo-user"));
  private final List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> journal =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private ModelJarsEmbedder embedder;
  private TextGenerationModel chat;
  private MemoryStore engine;
  private SecuredMemoryStore memories;
  private WorkingMemorySessions sessions;
  private com.integrallis.memory.core.dreaming.DreamCadence dreaming;
  private com.integrallis.memory.facade.ProposalReview review;

  @jakarta.annotation.PostConstruct
  void warmUpAsync() {
    Thread.ofPlatform().name("model-warmup").daemon().start(this::ensureLoaded);
  }

  private void ensureLoaded() {
    synchronized (lifecycle) {
      if (engine != null) {
        return;
      }
      embedder = ModelJarsEmbedder.open(EMBEDDER_MODEL);
      chat = ModelJars.open(CHAT_MODEL);
      // Demo memories survive restarts: nothing is more corrosive to a demo than a store that
      // forgets what the last five minutes taught it. WORKBENCH_DATA_DIR overrides the default.
      var dataDir =
          java.nio.file.Path.of(
              System.getenv()
                  .getOrDefault(
                      "WORKBENCH_DATA_DIR",
                      System.getProperty("user.home") + "/.integrallis/workbench"));
      engine =
          new MemoryStore(
              new com.integrallis.memory.store.embedded.FileDocumentStore(
                  dataDir.resolve("memories.log")),
              new BruteForceVectorIndex(embedder.dimension()),
              new Bm25TextIndex(),
              RetrievalSettings.defaults());
      // The admission journal, kept in memory so a scenario can show what the engine recorded:
      // an invalidation event's closures and no-match lines (#26) are only as visible as this.
      engine.admissionJournal(
          com.integrallis.memory.api.admission.AdmissionJournal.inMemory(journal));
      memories = SecuredMemoryStore.withDefaults(engine);
      // Dreaming on demand only (#29): no trigger fires, the page's "dream now" runs the demo
      // stage, and review goes through the library's ProposalReview over this rig's stores.
      var clock = java.time.Clock.systemUTC();
      dreaming =
          new com.integrallis.memory.core.dreaming.DreamCadence(
              com.integrallis.memory.core.dreaming.DreamTriggers.off(),
              com.integrallis.memory.core.dreaming.Dream.staged(
                  clock, List.of(new RestatementStage())),
              engine,
              segment -> List.of(),
              clock,
              com.integrallis.memory.core.dreaming.DreamCadence.Ticker.daemon());
      review =
          new com.integrallis.memory.facade.ProposalReview(
              engine,
              memories,
              // This rig built the secured store, so it holds the store's engine token.
              memories.claimEngineToken(),
              dreaming,
              this::embed,
              AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              clock,
              // The facade hands what an acceptance closed to its consolidation tiers (#609).
              // This rig builds no tier, so nothing holds a summary of a closed record.
              (scope, ids) -> {});
      sessions =
          new WorkingMemorySessions(
              new com.integrallis.memory.store.embedded.FileDocumentStore(
                  dataDir.resolve("sessions.log")),
              engine);
      System.out.println("[workbench] memories persist in " + dataDir.toAbsolutePath());
      // Restored records need their vectors back, or search answers nothing while get answers
      // fine — a failure that reads like a retrieval bug. Subjects come from the restored keys.
      var restoredScopes = engine.segments();
      restoredScopes.forEach(scope -> noteSubject(scope.scopeId()));
      var reindexed = engine.reindex(restoredScopes, this::embed);
      if (reindexed > 0) {
        System.out.println("[workbench] reindexed " + reindexed + " restored memories");
      }
      System.out.println(
          "[workbench] chat model ready: " + chat.modelName() + " via " + chat.diagnostics());
    }
  }

  /** The in-process generation model, for the Spring AI adapter bean. Blocks until warm. */
  public TextGenerationModel chatModel() {
    ensureLoaded();
    return chat;
  }

  public float[] embed(String text) {
    ensureLoaded();
    return embedder.embed(text);
  }

  public void noteSubject(String userId) {
    if (userId != null && !userId.isBlank()) {
      synchronized (subjects) {
        subjects.add(userId);
      }
    }
  }

  private static String normalize(String userId) {
    return userId == null || userId.isBlank() ? "demo-user" : userId;
  }

  private static MemoryScope scopeOf(String userId) {
    return MemoryScope.of(NAMESPACE, normalize(userId));
  }

  private static Principal principalOf(String userId) {
    return Principal.user(normalize(userId), NAMESPACE);
  }

  // ------------------------------------------------------------------
  // Long-term memory, in the reference's vocabulary
  // ------------------------------------------------------------------

  public MemoryRecord store(
      String id,
      String userId,
      String memoryType,
      String text,
      List<String> topics,
      List<String> entities) {
    return store(id, userId, memoryType, text, topics, entities, null, null);
  }

  /**
   * Stores a memory; with a claim subject and predicate it is a claim an invalidation event can
   * close (#26). Either both are given or the memory is not a claim.
   */
  public MemoryRecord store(
      String id,
      String userId,
      String memoryType,
      String text,
      List<String> topics,
      List<String> entities,
      String claimSubject,
      String claimPredicate) {
    ensureLoaded();
    noteSubject(normalize(userId));
    var metadata = new HashMap<String, String>();
    // The secured store refuses a write with no authority (#22); every workbench write is typed
    // or scripted by the person driving it.
    metadata.put(
        com.integrallis.memory.api.provenance.WriteAuthority.KEY,
        com.integrallis.memory.api.provenance.WriteAuthority.HUMAN.name());
    if (claimSubject != null
        && !claimSubject.isBlank()
        && claimPredicate != null
        && !claimPredicate.isBlank()) {
      metadata.put("subject", claimSubject);
      metadata.put("predicate", claimPredicate);
    }
    if (topics != null && !topics.isEmpty()) {
      metadata.put("topics", String.join(",", topics));
    }
    if (entities != null && !entities.isEmpty()) {
      metadata.put("entities", String.join(",", entities));
    }
    var typeId =
        MemoryType.fromId(memoryType == null ? "" : memoryType)
            .map(MemoryType::id)
            .orElse(MemoryType.SEMANTIC.id());
    var record =
        MemoryRecord.create(
                id == null ? newId() : id, scopeOf(userId), typeId, text, metadata, Instant.now())
            .withAccess(AccessPolicy.defaults().withVisibility(Visibility.TENANT));
    var decision =
        memories.admit(
            principalOf(userId),
            record,
            this::embed,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            Instant.now());
    if (decision instanceof AdmissionDecision.ExactDuplicate duplicate) {
      return engine.get(record.scope(), duplicate.existingId()).orElse(record);
    }
    return record;
  }

  /** What an invalidation event did: the claims it closed and the journal lines it wrote. */
  public record EventOutcome(List<String> closedIds, List<String> journalLines) {}

  /**
   * Applies an invalidation event (#26) to the actor's segment, as the actor, through the secured
   * store: the claims of {@code subject} whose predicate matches {@code predicatePattern} are
   * closed with {@code reason}, never deleted, and journalled with the event as cause.
   */
  public EventOutcome applyEvent(
      String userId,
      String source,
      String subject,
      String predicatePattern,
      String reason,
      String reference) {
    ensureLoaded();
    noteSubject(normalize(userId));
    var now = Instant.now();
    var event =
        new com.integrallis.memory.api.temporal.InvalidationEvent(
            source,
            subject,
            predicatePattern,
            com.integrallis.memory.api.temporal.InvalidationReason.valueOf(
                reason.toUpperCase(java.util.Locale.ROOT)),
            now,
            now,
            com.integrallis.memory.api.provenance.WriteAuthority.PIPELINE,
            reference);
    var before = journal.size();
    var closed = memories.applyEvent(principalOf(userId), scopeOf(userId), event);
    var lines = new ArrayList<String>();
    for (var entry : journal.subList(before, journal.size())) {
      lines.add(entry.outcome() + " " + entry.recordId() + ": " + entry.detail());
    }
    return new EventOutcome(List.copyOf(closed), List.copyOf(lines));
  }

  /** Hybrid recall across every subject in the namespace, as the caller. */
  public List<MemoryRecord> search(String userId, String query, String memoryType, int limit) {
    ensureLoaded();
    var filter = MemoryFilter.any();
    var caller = principalOf(userId);
    var results = new ArrayList<MemoryRecord>();
    for (var scope : knownScopes()) {
      results.addAll(
          memories.recall(caller, scope, query, embed(query), limit, filter, Instant.now()));
    }
    if (memoryType != null && !memoryType.isBlank()) {
      results.removeIf(record -> !record.typeId().equals(memoryType));
    }
    results.sort((a, b) -> b.lastAccessedAt().compareTo(a.lastAccessedAt()));
    return results.size() > limit ? List.copyOf(results.subList(0, limit)) : results;
  }

  /** Every currently-valid memory across known subjects — the explorer's listing, not a search. */
  public List<MemoryRecord> listAll() {
    ensureLoaded();
    var now = Instant.now();
    var all = new ArrayList<MemoryRecord>();
    for (var scope : knownScopes()) {
      engine.records(scope).stream()
          .filter(record -> record.validity().isValidAt(now))
          .forEach(all::add);
    }
    all.sort((a, b) -> b.validity().recordedAt().compareTo(a.validity().recordedAt()));
    return List.copyOf(all);
  }

  public Optional<MemoryRecord> get(String id) {
    ensureLoaded();
    for (var scope : knownScopes()) {
      var record = engine.get(scope, id);
      if (record.isPresent()) {
        return record;
      }
    }
    return Optional.empty();
  }

  /**
   * Retracts a memory: a journalled invalidation, so it stops surfacing while its history stays
   * answerable (#470). There is no single-record hard delete; removing bytes is segment erasure.
   */
  public boolean delete(String id) {
    ensureLoaded();
    var now = java.time.Instant.now();
    for (var scope : knownScopes()) {
      var record = engine.get(scope, id);
      if (record.isPresent() && record.get().validity().isCurrentRecord()) {
        return engine.invalidate(
            scope,
            id,
            com.integrallis.memory.api.temporal.InvalidationClaim.of(
                now,
                com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
                "workbench",
                now));
      }
    }
    return false;
  }

  public long countAll() {
    ensureLoaded();
    var count = 0L;
    for (var scope : knownScopes()) {
      count +=
          engine
              .recall(
                  scope,
                  new float[embedder.dimension()],
                  Integer.MAX_VALUE,
                  MemoryFilter.any(),
                  Instant.now())
              .size();
    }
    return count;
  }

  /** Deletes every memory in the namespace — the workbench reset. */
  public long reset() {
    ensureLoaded();
    var removed = 0L;
    for (var scope : knownScopes()) {
      removed +=
          engine.erase(scope, "workbench-reset", Instant.now(), "workbench", true).recordsErased();
    }
    return removed;
  }

  private List<MemoryScope> knownScopes() {
    // The reference reset scanned store key patterns; until the library exposes segment listing,
    // the workbench tracks the subjects it has written to.
    synchronized (subjects) {
      var scopes = new ArrayList<MemoryScope>(subjects.size());
      subjects.forEach(subject -> scopes.add(MemoryScope.of(NAMESPACE, subject)));
      return scopes;
    }
  }

  /** Runs each type's lifecycle over every known subject; merged per-type outcomes. */
  public Map<String, LifecycleMaintenance.TypeStats> maintain() {
    ensureLoaded();
    var lifecycle =
        new LifecycleMaintenance(
            com.integrallis.memory.core.types.TypeRegistry.discover(), "workbench-maintenance");
    var merged = new HashMap<String, LifecycleMaintenance.TypeStats>();
    for (var scope : knownScopes()) {
      lifecycle
          .maintain(engine, scope, Instant.now())
          .byType()
          .forEach(
              (typeId, stats) ->
                  merged.merge(
                      typeId,
                      stats,
                      (a, b) ->
                          new LifecycleMaintenance.TypeStats(
                              a.processed() + b.processed(),
                              a.expiredByTtl() + b.expiredByTtl(),
                              a.evicted() + b.evicted(),
                              a.belowThreshold() + b.belowThreshold())));
    }
    return merged;
  }

  // ------------------------------------------------------------------
  // Dreaming proposals (#29): dream, review as a diff, accept or reject
  // ------------------------------------------------------------------

  /**
   * Runs the demo dreaming stage over the user's segment now; the proposal is kept, not applied.
   */
  public com.integrallis.memory.core.dreaming.ProposedGeneration dream(String userId) {
    ensureLoaded();
    noteSubject(normalize(userId));
    return dreaming.runNow(scopeOf(userId));
  }

  /** The proposals kept for the user's segment, oldest first. */
  public List<com.integrallis.memory.core.dreaming.ProposedGeneration> proposals(String userId) {
    ensureLoaded();
    return review.list(principalOf(userId), scopeOf(userId));
  }

  /** A kept proposal as a diff against the user's segment now. */
  public Optional<com.integrallis.memory.core.dreaming.ProposalDiff> proposalDiff(
      String userId, String id) {
    ensureLoaded();
    return review.diff(principalOf(userId), scopeOf(userId), id);
  }

  /** Accepts a kept proposal as the user, under the compare-and-set against its basis. */
  public com.integrallis.memory.facade.ProposalReview.Acceptance accept(String userId, String id) {
    ensureLoaded();
    return review.accept(principalOf(userId), scopeOf(userId), id);
  }

  /** Rejects a kept proposal: nothing is written. */
  public boolean reject(String userId, String id) {
    ensureLoaded();
    return review.reject(principalOf(userId), scopeOf(userId), id);
  }

  // ------------------------------------------------------------------
  // Working memory, in the reference's vocabulary
  // ------------------------------------------------------------------

  public void addToWorkingMemory(String sessionId, String userId, String role, String content) {
    ensureLoaded();
    var scope = scopeOf(userId).withSession(sessionId);
    var now = Instant.now();
    var memory = sessions.get(scope, now).orElseGet(() -> WorkingMemory.create(scope, now));
    var messageRole =
        switch (role == null ? "user" : role.toLowerCase(java.util.Locale.ROOT)) {
          case "assistant" -> MemoryMessage.Role.ASSISTANT;
          case "system" -> MemoryMessage.Role.SYSTEM;
          case "tool" -> MemoryMessage.Role.TOOL;
          default -> MemoryMessage.Role.USER;
        };
    sessions.save(memory.append(MemoryMessage.of(messageRole, content, now)).touched(now));
  }

  public List<MemoryMessage> workingMemory(String sessionId, String userId) {
    ensureLoaded();
    return sessions
        .get(scopeOf(userId).withSession(sessionId), Instant.now())
        // The conversation an agent reads back: a failed turn (#296) is not handed back.
        .map(WorkingMemory::contextMessages)
        .orElse(List.of());
  }

  public void clearWorkingMemory(String sessionId, String userId) {
    ensureLoaded();
    sessions.delete(scopeOf(userId).withSession(sessionId), Instant.now());
  }

  // ------------------------------------------------------------------

  public List<Map<String, String>> memoryTypes() {
    var types = new ArrayList<Map<String, String>>();
    for (var type : MemoryType.values()) {
      types.add(Map.of("id", type.id(), "name", type.name(), "description", type.id()));
    }
    return List.copyOf(types);
  }

  private static String newId() {
    return "wb-" + java.util.UUID.randomUUID().toString().substring(0, 8);
  }

  @Override
  public void close() {
    synchronized (lifecycle) {
      if (engine != null) {
        dreaming.close();
        engine.close();
        embedder.close();
        chat.close();
      }
    }
  }
}
