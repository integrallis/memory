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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.WindowedEmbedder;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.vectors.EmbeddingRecipes;
import com.integrallis.memory.store.vectors.EmbeddingSpaceMismatchException;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import com.integrallis.vectors.core.EmbeddingRecipe;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A store directory in this process: no server, no daemon.
 *
 * <p>Every operation goes through the {@link Memory} facade as the settings' principal, in that
 * principal's own segment, exactly as memory-server's endpoints call it: access control,
 * attachments, the write policy and agent isolation (#83) are the facade's, never bypassed here.
 * The directory holds the records ({@code memories.log}, {@code sessions.log}, via {@link
 * Memory.Builder#persistentIn}) and the admission journal ({@value #JOURNAL_FILE}).
 *
 * <p>The store's write policy and isolation are read from the same environment variables, with the
 * same meaning, as memory-server's ({@link #POLICY_VARIABLES}); unset, both are the library's
 * defaults (every authority admits and supersedes, no isolation).
 *
 * <p>The vector index is persisted under {@value #VECTORS_DIR} (#199): the vectors library's
 * collection, through the same {@code VectorCollectionIndex} memory-server uses with a data
 * directory, bound to the embedder's recipe (#34). A command reopens it rather than re-embedding
 * the segment, and an embedder with another recipe is refused. A store written before the index was
 * persisted has none; the first command that searches or admits builds it once, embedding every
 * record of the caller's segment, and says so on stderr. The lexical (BM25) index is still rebuilt
 * in memory on open, from the records and without the model: measured at about 50 ms for 1,000
 * memories, against the model's load (see the CHANGELOG entry for #199).
 *
 * <p>Commands that never embed ({@code get}, {@code list}, {@code history}, {@code log}, {@code
 * blame}, {@code retract}) do not load the model: the embedder is opened on first use ({@link
 * LazyEmbedder}), and the recipe check reads the identity the embedder source declares and the
 * dimension the store recorded. Every command that opens an existing store takes its writer lock
 * ({@link StoreLock}), because restart maintenance can write even for a read command. Nothing is
 * created by a read: a store directory that does not exist reads as an empty store, and {@code
 * config} only describes it.
 */
final class EmbeddedBackend implements Backend {

  /** The admission journal, newline-delimited JSON, inside the store directory. */
  static final String JOURNAL_FILE = "journal.ndjson";

  /** The persisted vector index, a vectors collection, inside the store directory. */
  static final String VECTORS_DIR = "vectors";

  /**
   * The store-policy variables and what each sets, the names memory-server's configuration reads
   * (application.yml): a policy means the same thing in both modes.
   */
  static final Map<String, String> POLICY_VARIABLES = policyVariables();

  private final Path store;
  private final Settings settings;
  private final CliEnvironment env;
  private final WritePolicies writePolicies;
  private final IsolationPolicy isolation;
  private final boolean taskOutcomeGate;

  private Memory memory;
  private LazyEmbedder embedder;
  private VectorIndex vectors;
  private StoreLock lock;
  private boolean indexed;

  EmbeddedBackend(Settings settings, CliEnvironment env) {
    this.settings = settings;
    this.env = env;
    this.store = settings.store().orElseThrow();
    this.writePolicies = writePolicies(env.variables());
    this.isolation = isolation(env.variables());
    this.taskOutcomeGate = flag(env.variables(), "MEMORY_TASKS_OUTCOME_GATE");
  }

  static Map<String, String> policyVariables() {
    var variables = new LinkedHashMap<String, String>();
    variables.put("MEMORY_ADMISSION_MAY_ADMIT", "embedded write policy: who may admit");
    variables.put("MEMORY_ADMISSION_MAY_SUPERSEDE", "embedded write policy: who may supersede");
    variables.put("MEMORY_ADMISSION_SCOPE_POLICIES", "embedded write policy: per-scope overrides");
    variables.put("MEMORY_ISOLATION_REQUIRE_AGENT", "embedded isolation: writes need an agent");
    variables.put("MEMORY_ISOLATION_REQUIRE_SESSION", "embedded isolation: writes need a session");
    variables.put("MEMORY_ISOLATION_AGENT_PRIVATE", "embedded isolation: agent memories private");
    variables.put("MEMORY_ISOLATION_GRANTS", "embedded isolation: reader>owner:cap grants");
    variables.put(
        "MEMORY_TASKS_OUTCOME_GATE", "embedded task scopes: promote only a verified success");
    return Collections.unmodifiableMap(variables);
  }

  private static WritePolicies writePolicies(Map<String, String> variables) {
    try {
      return WritePolicies.parse(
          variables.getOrDefault("MEMORY_ADMISSION_MAY_ADMIT", "ALL"),
          variables.getOrDefault("MEMORY_ADMISSION_MAY_SUPERSEDE", "ALL"),
          variables.getOrDefault("MEMORY_ADMISSION_SCOPE_POLICIES", ""));
    } catch (IllegalArgumentException invalid) {
      throw CliException.usage("invalid write policy: " + invalid.getMessage());
    }
  }

  private static IsolationPolicy isolation(Map<String, String> variables) {
    try {
      return IsolationPolicy.parse(
          flag(variables, "MEMORY_ISOLATION_REQUIRE_AGENT"),
          flag(variables, "MEMORY_ISOLATION_REQUIRE_SESSION"),
          flag(variables, "MEMORY_ISOLATION_AGENT_PRIVATE"),
          variables.getOrDefault("MEMORY_ISOLATION_GRANTS", ""));
    } catch (IllegalArgumentException invalid) {
      throw CliException.usage("invalid isolation policy: " + invalid.getMessage());
    }
  }

  private static boolean flag(Map<String, String> variables, String name) {
    var value = variables.getOrDefault(name, "false").strip().toLowerCase(Locale.ROOT);
    return switch (value) {
      case "true" -> true;
      case "false", "" -> false;
      default -> throw CliException.usage(name + " must be true or false, not '" + value + "'");
    };
  }

  @Override
  public String mode() {
    return "embedded";
  }

  @Override
  public String location() {
    return store.toString();
  }

  @Override
  public SortedMap<String, String> reported() {
    var reported = new TreeMap<String, String>();
    reported.put("build", MemoryCli.version());
    reported.put("persistence", store.toString());
    reported.put("storeExists", String.valueOf(Files.isDirectory(store)));
    reported.put("embedder", env.embedders().name());
    reported.put("journal", store.resolve(JOURNAL_FILE).toString());
    reported.put("vectors", describeVectors(store.resolve(VECTORS_DIR)));
    reported.put("writePolicy", writePolicies.describe());
    reported.put("isolation", isolation.describe());
    reported.put("taskOutcomeGate", String.valueOf(taskOutcomeGate));
    if (Files.isDirectory(store)) {
      // Lines of erasures already PURGED that this read found in the journal and could only hide
      // (#317): the next write command removes them. Opened as a reader, which writes nothing.
      reported.put(
          "erasure.journalLinesAwaitingWriter",
          String.valueOf(open(false, false).engine().journalLinesAwaitingWriter()));
    }
    return reported;
  }

  /** The persisted vector index as {@code config} reports it, read without opening it. */
  private static String describeVectors(Path root) {
    if (!VectorCollectionIndex.holdsCollection(root)) {
      return root + " (not built yet)";
    }
    return VectorCollectionIndex.recordedRecipe(root)
        .map(
            recipe ->
                root
                    + " ("
                    + recipe.modelId()
                    + ' '
                    + recipe.modelVersion()
                    + ", "
                    + recipe.dimension()
                    + " dimensions, recipe "
                    + recipe.recipeHash()
                    + ')')
        .orElse(root + " (no recorded recipe)");
  }

  // ------------------------------------------------------------------ the memory verbs

  @Override
  public Written remember(Remember request) {
    var memory = open(true, true);
    // Refused before anything is written, as memory-server refuses it (400, exit 1).
    if (memory.types().spec(request.type()).isEmpty()) {
      throw new CliException(
          ExitCode.ERROR,
          "Unknown memory type: "
              + request.type()
              + " (available: "
              + memory.types().all().stream().map(spec -> spec.typeId()).toList()
              + ")");
    }
    var metadata = new HashMap<String, String>();
    metadata.put(WriteAuthority.KEY, request.authority().name());
    // Keyed as memory-server keys a stated claim (#193): the subject by the extractor's rule, the
    // predicate by the store's own resolver, so both modes write the key admission compares.
    request
        .subject()
        .ifPresent(
            subject ->
                metadata.put(
                    "subject", com.integrallis.memory.api.inference.ClaimSubject.key(subject)));
    request
        .predicate()
        .ifPresent(
            predicate ->
                metadata.put("predicate", memory.engine().predicateSchema().resolve(predicate)));
    var now = Instant.now();
    var record =
        MemoryRecord.create(newId(), ownScope(), request.type(), request.text(), metadata, now);
    if (request.validFrom().isPresent()) {
      // Valid time moves; transaction time stays the arrival, as memory-server's validFrom does.
      record = record.withValidity(TemporalValidity.startingAt(request.validFrom().get(), now));
    }
    var decision = memory.remember(principal(), record);
    return written(decision, refusedAs("Not stored: "));
  }

  @Override
  public List<CliRecord> recall(Recall request) {
    var memory = open(false, true);
    var filter = MemoryFilter.any();
    if (request.type().isPresent()) {
      filter = filter.withTypeIds(request.type().get());
    }
    if (request.asOf().isPresent()) {
      filter = filter.validAt(request.asOf().get());
    }
    if (request.knownAt().isPresent()) {
      filter = filter.knownAt(request.knownAt().get());
    }
    return memory
        .recall(principal(), segment(), request.query(), request.k(), filter, request.touch())
        .stream()
        .map(CliRecord::of)
        .toList();
  }

  @Override
  public Optional<CliRecord> get(String id) {
    return open(false, false).get(principal(), segment(), id).map(CliRecord::of);
  }

  @Override
  public List<CliRecord> versions(String id) {
    return open(false, false).versions(principal(), segment(), id).stream()
        .map(CliRecord::of)
        .toList();
  }

  @Override
  public List<CliRecord> records(Optional<Instant> since) {
    return open(false, false).since(principal(), segment(), since.orElse(Instant.MIN)).stream()
        .map(CliRecord::of)
        .toList();
  }

  /**
   * As memory-server's {@code PUT /api/v1/memories/{type}/{id}}: a new version under a new id, in
   * the old version's scope and type, carrying the old metadata with the writer's authority, never
   * pinned, and without an attestation the old text carried when the text changed.
   */
  @Override
  public Written update(
      String id, String text, WriteAuthority authority, Optional<String> ifMatch) {
    var memory = open(true, true);
    var old =
        memory
            .get(principal(), segment(), id)
            .orElseThrow(() -> CliException.notFound("no memory " + id));
    var metadata = new HashMap<>(old.metadata());
    metadata.put(WriteAuthority.KEY, authority.name());
    metadata.remove(LifecycleMaintenance.PINNED_KEY);
    if (!text.equals(old.content())) {
      Attestation.strip(metadata);
    }
    var replacement =
        MemoryRecord.create(newId(), old.scope(), old.typeId(), text, metadata, Instant.now());
    var decision =
        memory.supersede(principal(), old.scope(), old.id(), ifMatch.orElse(null), replacement);
    if (decision instanceof AdmissionDecision.ExactDuplicate duplicate) {
      var existing = memory.get(principal(), old.scope(), duplicate.existingId()).orElse(old);
      return new Written(decisionName(decision), CliRecord.of(existing));
    }
    return written(decision, refusedAs("Not updated: "));
  }

  @Override
  public CliRecord retract(String id, Optional<String> ifMatch) {
    var memory = open(true, false);
    var retired =
        memory.invalidate(
            principal(), segment(), id, InvalidationReason.RETRACTED, null, ifMatch.orElse(null));
    if (!retired) {
      throw CliException.notFound("no memory " + id);
    }
    return memory
        .get(principal(), segment(), id)
        .map(CliRecord::of)
        .orElseThrow(() -> CliException.notFound("no memory " + id));
  }

  @Override
  public Optional<List<AdmissionJournal.Entry>> journal() {
    return open(false, false).journal(principal(), segment());
  }

  // ------------------------------------------------------------------ task scopes (#292)

  /**
   * As memory-server's {@code POST /api/v1/tasks}: a task in the principal's own scope, or a child
   * of an open task. The task is a session in the store's {@code sessions.log}, so it outlives this
   * invocation and the next command reaches it by id.
   */
  @Override
  public TaskBegun beginTask(TaskBegin request) {
    var memory = open(true, request.contextQuery().isPresent());
    var options = com.integrallis.memory.facade.TaskOptions.defaults();
    if (request.contextQuery().isPresent()) {
      options = options.withContext(request.contextQuery().get(), request.contextLimit());
    }
    if (request.onUnsettled().isPresent()) {
      options =
          options.withOnUnsettled(
              com.integrallis.memory.facade.TaskOptions.OnUnsettled.parse(
                  request.onUnsettled().get()));
    }
    var chosen = options;
    var task =
        settling(
            () ->
                request.parent().isEmpty()
                    ? memory.openTask(principal(), ownScope(), chosen)
                    : openTask(memory, request.parent().get()).child(chosen));
    return new TaskBegun(
        task.id(), task.parentId(), task.context().stream().map(CliRecord::of).toList());
  }

  @Override
  public TaskNoted noteTask(String taskId, String text, String type) {
    var memory = open(true, false);
    var task = openTask(memory, taskId);
    var noted = settling(() -> task.note(text, type));
    var staged =
        memory.session(principal(), task.scope()).map(session -> session.staged().size()).orElse(0);
    return new TaskNoted(taskId, noted.id(), staged);
  }

  /** As memory-server's {@code POST /api/v1/tasks/{id}/end}: report the outcome, then settle. */
  @Override
  public TaskEnded endTask(TaskEnd request) {
    var memory = open(true, true);
    var task = openTask(memory, request.taskId());
    var result =
        settling(
            () -> {
              if (request.outcome().filter("succeeded"::equals).isPresent()) {
                task.succeed(
                    new com.integrallis.memory.facade.TaskEvidence(
                        request.authority().orElseThrow(),
                        request.command(),
                        request.exitCode(),
                        request.reportHash()));
              } else if (request.outcome().filter("failed"::equals).isPresent()) {
                task.fail(request.reason().orElse(null));
              }
              task.close();
              return task.result().orElseThrow();
            });
    return new TaskEnded(
        result.taskId(),
        result.parentTaskId().orElse(null),
        result.outcome().name(),
        result.settlement().name(),
        result.staged(),
        result.promoted(),
        result.duplicates(),
        result.refused(),
        result.leftStanding(),
        result.queuedForReview(),
        result.merged(),
        result.discarded(),
        result.authority().map(Enum::name).orElse(null),
        result.outcomeGate(),
        result.gateRefused(),
        result.reason());
  }

  /** As memory-server's {@code GET /api/v1/tasks/{id}}. */
  @Override
  public TaskStatusView taskStatus(String taskId) {
    // Opened as a writer, holding the store lock: the read is read-only in intent, but finding an
    // expired task session removes it and journals its staged notes, which is a write.
    var memory = open(true, false);
    var status =
        memory
            .taskStatus(principal(), ownScope(), taskId)
            .orElseThrow(() -> CliException.notFound("no task " + taskId));
    return new TaskStatusView(
        status.taskId(),
        status.parentTaskId().orElse(null),
        status.state().name(),
        status.staged(),
        status.children().stream()
            .map(
                child ->
                    TaskStatusView.child(
                        child.taskId(),
                        child.state().name(),
                        child.outcome().map(Enum::name).orElse(null)))
            .toList(),
        status.outcome().map(Enum::name).orElse(null),
        status.settlement().map(Enum::name).orElse(null),
        status.reason().orElse(null));
  }

  private com.integrallis.memory.facade.TaskScope openTask(Memory memory, String taskId) {
    return memory
        .task(principal(), ownScope(), taskId)
        .orElseThrow(() -> CliException.notFound("no open task " + taskId));
  }

  /**
   * Runs a task operation, reporting a task that already has an outcome, or whose parent has
   * settled, as the conflict memory-server answers with 409.
   */
  private static <T> T settling(java.util.function.Supplier<T> operation) {
    try {
      return operation.get();
    } catch (IllegalStateException conflict) {
      throw new CliException(ExitCode.CONFLICT, conflict.getMessage(), conflict);
    }
  }

  @Override
  public void close() {
    try {
      if (memory != null) {
        memory.close();
      }
    } finally {
      try {
        if (embedder != null) {
          embedder.close();
        }
      } finally {
        if (lock != null) {
          lock.close();
        }
      }
    }
  }

  // ------------------------------------------------------------------ assembly

  /**
   * The memory over the store, opened once per invocation.
   *
   * @param write whether the command writes; a write creates the store directory, a read of a
   *     directory that does not exist opens an empty in-memory store instead
   * @param index whether the command searches or admits, which needs the vector index open and the
   *     segment's records in it
   */
  private Memory open(boolean write, boolean index) {
    if (memory == null) {
      var persisted = write || Files.isDirectory(store);
      if (persisted) {
        try {
          Files.createDirectories(store);
        } catch (IOException e) {
          throw new UncheckedIOException("cannot create the store directory " + store, e);
        }
      }
      if (persisted) {
        // Even a log-only command opens a facade whose restart maintenance can write (for
        // example, dismissing orphaned proposals). It must not open beside a live owner (#249).
        lock = StoreLock.acquire(store);
      }
      embedder = new LazyEmbedder(env.embedders(), env.err());
      vectors = vectorIndex(persisted, write, index);
      var builder =
          Memory.builder().embedder(embedder).vectorIndex(vectors).taskOutcomeGate(taskOutcomeGate);
      // The journal goes to the builder, so it is attached before build() resumes any erasure or
      // runs a pass (#317): a pass with it detached would certify PURGED over its lines.
      AdmissionJournal journal;
      if (persisted) {
        // This adapter owns the shared lock before opening the vector index or either log;
        // the facade uses those stores without acquiring the same lock twice.
        builder.documentStore(
            new com.integrallis.memory.store.embedded.FileDocumentStore(
                store.resolve("memories.log")));
        builder.sessionStore(
            new com.integrallis.memory.store.embedded.FileDocumentStore(
                store.resolve("sessions.log")));
        builder.erasureLedger(
            new com.integrallis.memory.store.embedded.FileErasureLedger(
                store.resolve("erasures.log")));
        var file = AdmissionJournal.toFile(store.resolve(JOURNAL_FILE));
        if (write || index) {
          // A write or indexed command repairs what a crash left (#317).
          file.deleteStaleRewrite();
          file.cutTornTail();
        }
        journal = file;
      } else {
        journal = AdmissionJournal.inMemory(Collections.synchronizedList(new ArrayList<>()));
      }
      builder.admissionJournal(journal);
      if (!write && !index) {
        // A log-only read owns the directory but has not opened its vector collection.
        // It cannot certify a complete purge, so leave that to an indexed or write command.
        builder.resumeErasuresOnBuild(false).purgeScheduling(false);
      }
      memory = builder.build();

      memory.engine().writePolicies(writePolicies);
      memory.secured().isolation(isolation);
    } else if (index && vectors instanceof UnopenedVectorIndex) {
      throw new IllegalStateException("the store was opened for a command that does not search");
    }
    if (index && !indexed) {
      indexSegment();
      indexed = true;
    }
    return memory;
  }

  /**
   * The vector index this command needs.
   *
   * <ul>
   *   <li>No store directory (a read of a store that does not exist): in memory, and empty.
   *   <li>A command that searches or admits: the persisted collection, created if the store has
   *       none yet.
   *   <li>A write that never embeds (retract), when the collection exists: the persisted one, so
   *       the rewritten record's filter attributes are refreshed in it.
   *   <li>Otherwise (reads by id, listings, the journal): an index that is never opened.
   * </ul>
   */
  private VectorIndex vectorIndex(boolean persisted, boolean write, boolean index) {
    var root = store.resolve(VECTORS_DIR);
    if (!persisted) {
      return index
          ? VectorCollectionIndex.inMemory(embedder.dimension())
          : new UnopenedVectorIndex(OptionalInt.empty());
    }
    if (index || (write && VectorCollectionIndex.holdsCollection(root))) {
      return persistedIndex(root);
    }
    var recorded = VectorCollectionIndex.recordedRecipe(root);
    return new UnopenedVectorIndex(
        recorded.isPresent() ? OptionalInt.of(recorded.get().dimension()) : OptionalInt.empty(),
        java.util.Optional.of(root));
  }

  /**
   * The persisted collection under {@code root}, bound to the embedder's recipe.
   *
   * <p>The dimension comes from the recipe the collection records, so reopening needs no model;
   * only a collection that records none (an embedder declaring no identity) or a store with no
   * collection yet asks the embedder. The recipe compared is built from the identity the embedder
   * source declares, and {@link VectorCollectionIndex#persistentIn(Path, EmbeddingRecipe)} refuses
   * a collection recorded under another.
   */
  private VectorIndex persistedIndex(Path root) {
    var recorded = VectorCollectionIndex.recordedRecipe(root);
    var dimension = recorded.map(EmbeddingRecipe::dimension).orElseGet(embedder::dimension);
    VectorCollectionIndex index;
    try {
      index =
          embedder
              .identity()
              .map(
                  id ->
                      VectorCollectionIndex.persistentIn(root, EmbeddingRecipes.of(id, dimension)))
              .orElseGet(() -> VectorCollectionIndex.persistentIn(root, dimension));
    } catch (EmbeddingSpaceMismatchException refused) {
      throw new CliException(
          ExitCode.ERROR,
          refused.getMessage()
              + "\nIn the memory CLI: the records are in "
              + store.resolve("memories.log")
              + " and are not affected. To change models, remove "
              + root
              + "; the next command that searches or remembers rebuilds the index under the new"
              + " embedder, embedding every memory once.",
          refused);
    }
    embedder.expectDimension(dimension);
    return index;
  }

  /**
   * Puts the caller's segment in the indexes. Only that segment: admission and recall are
   * segment-local, and the store may hold other users' segments this invocation never reads.
   *
   * <p>With the persisted vector index nothing is embedded unless a record is missing from it: a
   * store written before the index was persisted (the migration), or a command that died between
   * writing a record and committing the index. Either is said on stderr before the embedding
   * starts, because with the real model it takes a while and must never happen silently.
   */
  private void indexSegment() {
    var engine = memory.engine();
    var missing =
        engine.records(segment()).stream().filter(record -> !vectors.contains(record.id())).count();
    if (missing > 0 && vectors instanceof VectorCollectionIndex) {
      env.err()
          .println(
              "memory: embedding "
                  + missing
                  + " memories that the persisted vector index "
                  + store.resolve(VECTORS_DIR)
                  + " does not hold yet (a store written before the index was persisted, or a"
                  + " command interrupted before it indexed). This happens once; later commands"
                  + " reuse the index.");
    }
    engine.reindex(List.of(segment()), WindowedEmbedder.over(embedder)::embed);
  }

  private Principal principal() {
    return settings.principal();
  }

  /** The principal's segment, where reads look. */
  private MemoryScope segment() {
    return MemoryScope.of(settings.tenant(), settings.user());
  }

  /** Where the principal writes: its segment, narrowed to the agent when it is one (#83). */
  private MemoryScope ownScope() {
    var scope = segment();
    return settings.agent().map(scope::withAgent).orElse(scope);
  }

  private static String newId() {
    return "mem-" + UUID.randomUUID();
  }

  private interface Refusal {
    CliException of(String reason);
  }

  private static Refusal refusedAs(String prefix) {
    return reason -> new CliException(ExitCode.REFUSED, prefix + reason);
  }

  /** The version a decision left in place, or the refusal it was. */
  private Written written(AdmissionDecision decision, Refusal refusal) {
    var stored =
        switch (decision) {
          case AdmissionDecision.Refused refused -> throw refusal.of(refused.reason());
          case AdmissionDecision.Admitted admitted -> admitted.candidate();
          case AdmissionDecision.NearDuplicate near -> near.candidate();
          case AdmissionDecision.Contradicts contradicts -> contradicts.candidate();
          case AdmissionDecision.ContradictsUntrusted unseated -> unseated.candidate();
          case AdmissionDecision.SupersessionDenied denied -> denied.candidate();
          case AdmissionDecision.ExactDuplicate duplicate ->
              memory
                  .get(principal(), segment(), duplicate.existingId())
                  .orElse(duplicate.candidate());
          case AdmissionDecision.PossibleUpdate pu -> pu.candidate();
        };
    // Read back as stored, so the version shown is the one the store holds.
    var read = memory.get(principal(), segment(), stored.id()).orElse(stored);
    return new Written(decisionName(decision), CliRecord.of(read));
  }

  /**
   * The decision's type as an upper-case name ({@code NearDuplicate} is NEAR_DUPLICATE), the names
   * memory-server sends in its {@code Memory-Decision} header.
   */
  static String decisionName(AdmissionDecision decision) {
    return decision
        .getClass()
        .getSimpleName()
        .replaceAll("([a-z])([A-Z])", "$1_$2")
        .toUpperCase(Locale.ROOT);
  }
}
