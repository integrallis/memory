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
  private final boolean erasureEnabled;
  private final RetrievalOptions retrieval;

  private Memory memory;
  private LazyEmbedder embedder;
  private LazyReranker reranker;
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
    this.erasureEnabled = flag(env.variables(), ERASURE_ENABLED);
    // An invalid retrieval setting refuses only the commands that recall (#626): each recall entry
    // point below (recall, recallExplained, beginTask with a context, forgetPreview with a query,
    // openForServing) calls requireRetrieval before opening. A store opened for any other command
    // keeps every valid setting; only an invalid one is replaced, by its default (review of #671).
    this.retrieval = RetrievalOptions.ofValid(settings);
  }

  /** Turns embedded erasure on, as memory.server.erasure.enabled turns the server's route on. */
  static final String ERASURE_ENABLED = "MEMORY_ERASURE_ENABLED";

  /** The shared secret the embedded erasure authority accepts, as the server's shared-secret. */
  static final String ERASURE_SHARED_SECRET = "MEMORY_ERASURE_SHARED_SECRET";

  /**
   * The credential an erasure presents, in both modes (remote: the X-Erasure-Credential header).
   */
  static final String ERASURE_CREDENTIAL = "MEMORY_ERASURE_CREDENTIAL";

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
    variables.put(ERASURE_ENABLED, "embedded erasure: allow `memory erase` (off by default)");
    variables.put(
        ERASURE_SHARED_SECRET,
        "embedded erasure: the secret the erasure authority accepts (none: every erasure denied)");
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

  /**
   * A boolean variable, in the spellings memory-server's configuration accepts for the same name
   * (Spring's: {@code true}/{@code false}, {@code on}/{@code off}, {@code yes}/{@code no}, {@code
   * 1}/{@code 0}, any case); unset or empty is false.
   */
  static boolean flag(Map<String, String> variables, String name) {
    var value = variables.getOrDefault(name, "false").strip().toLowerCase(Locale.ROOT);
    return switch (value) {
      case "true", "on", "yes", "1" -> true;
      case "false", "off", "no", "0", "" -> false;
      default ->
          throw CliException.usage(
              name + " must be true or false (or on/off, yes/no, 1/0), not '" + value + "'");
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
    // Every override with its segment, unlike memory-server's /config: the embedded CLI reads the
    // operator's own local store, and only that operator sees this view.
    reported.put("writePolicy", writePolicies.describe());
    reported.put("isolation", isolation.describe());
    reported.put("taskOutcomeGate", String.valueOf(taskOutcomeGate));
    reported.put("erasure", erasureEnabled ? "enabled" : "disabled");
    // Fusion, rerank and the gates (#468), under the keys memory-server's /config uses.
    if (settings.invalid().isEmpty()) {
      reported.putAll(retrieval.reported());
    }
    if (Files.isDirectory(store)) {
      // The erasure ledger (#317), the same keys memory-server reports; read without a writer.
      var purge = open(false, false).erasurePurge();
      reported.put("erasure.pending", String.valueOf(purge.pending().size()));
      reported.put(
          "erasure.oldestPurgeDeadline",
          open(false, false)
              .engine()
              .erasureLedger()
              .oldestDeadline()
              .map(Object::toString)
              .orElse(""));
      reported.put("erasure.ledgerEntries", String.valueOf(purge.entries().size()));
      reported.put("erasure.purgePasses", String.valueOf(purge.passes()));
    }
    reported.put(
        "okf",
        "export, import ("
            + (writePolicies.defaults().mayAdmit(WriteAuthority.IMPORT) ? "admitted" : "refused")
            + " as IMPORT by the default write policy)");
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
                    "subject",
                    // Redacted before keying lower-cases it (#463, review of #591).
                    com.integrallis.memory.api.inference.ClaimSubject.key(
                        memory.secured().redactAndCount(subject))));
    request
        .predicate()
        .ifPresent(
            predicate ->
                metadata.put(
                    "predicate",
                    memory
                        .engine()
                        .predicateSchema()
                        .resolve(memory.secured().redactAndCount(predicate))));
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
    settings.requireRetrieval();
    var memory = open(false, true);
    return memory
        .recall(
            principal(),
            segment(),
            request.query(),
            request.k(),
            filterOf(request),
            request.touch())
        .stream()
        .map(CliRecord::of)
        .toList();
  }

  /** As memory-server's search with {@code explain: true} (#71): the same recall, traced. */
  @Override
  public List<Explained> recallExplained(Recall request) {
    settings.requireRetrieval();
    var memory = open(false, true);
    var trace = new com.integrallis.memory.core.RecallTrace();
    return memory
        .recall(
            principal(),
            segment(),
            request.query(),
            request.k(),
            filterOf(request),
            request.touch(),
            trace)
        .stream()
        .map(record -> new Explained(CliRecord.of(record), trace.explanation(record.id())))
        .toList();
  }

  private static MemoryFilter filterOf(Recall request) {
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
    return filter;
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
   * pinned, and without an attestation the old text carried when the text changed. New text earns
   * REPORTED, except over a record held below it, whose lower trust it keeps (#536).
   */
  @Override
  public Written update(
      String id, String text, WriteAuthority authority, Optional<String> ifMatch) {
    var memory = open(true, true);
    var old =
        memory
            .get(principal(), segment(), id)
            .orElseThrow(() -> CliException.notFound("no memory " + id));
    // The engine's own provenance (version links, dreaming's stamps) is not the caller's to carry
    // into a new version; the engine stamps it again. New text carries neither the old version's
    // trust nor its verifications (#515 review); the same text keeps both.
    var metadata =
        com.integrallis.memory.api.provenance.EngineProvenance.forNewVersion(
            old.metadata(), old.content(), text);
    metadata.put(WriteAuthority.KEY, authority.name());
    // A record held below REPORTED (an UNTRUSTED source's, kept for review) is not released by
    // rewriting it (#536): the new version keeps the lower trust, with nothing recorded as raising
    // it, as memory-server's PUT does (TrustCredentials.Grant.over). The embedded CLI holds no
    // credential, so its own grant is REPORTED.
    var previousTrust = com.integrallis.memory.api.provenance.Trust.of(old.metadata());
    if (previousTrust.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0) {
      metadata.put(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, previousTrust.declared());
      metadata.remove(com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY);
    }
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

  // ------------------------------------------------------------------ OKF interchange (#19, #20)

  /** As memory-server's {@code GET /api/v1/okf/export}: the segment as the principal reads it. */
  @Override
  public SortedMap<String, String> exportOkf() {
    return open(false, false).exportOkf(principal(), segment());
  }

  /** As memory-server's {@code POST /api/v1/okf/import}: into the principal's own scope. */
  @Override
  public Map<String, Object> importOkf(Path bundle) {
    if (!Files.isDirectory(bundle)) {
      throw CliException.notFound("no OKF bundle directory at " + bundle);
    }
    try {
      return open(true, true).importOkf(principal(), ownScope(), bundle).fields();
    } catch (com.integrallis.memory.core.okf.OkfValidator.InvalidBundleException invalid) {
      // memory-server answers it 422, which the remote backend reports as an error (exit 1).
      throw new CliException(ExitCode.ERROR, invalid.getMessage(), invalid);
    }
  }

  // ------------------------------------------------------------------ projection (#15)

  /**
   * As memory-server's {@code POST /api/v1/projection/sync}: as the principal, in its scope. The
   * mass-retraction bound is the server's (#623): locally a deletion counts only against this
   * machine's render state, so {@code allowMassRetract} changes nothing here.
   */
  @Override
  public Map<String, Object> syncProjection(Path dir, boolean allowMassRetract) {
    try {
      var report = open(true, true).syncProjection(principal(), ownScope(), dir);
      var changes = new ArrayList<Map<String, Object>>();
      for (var change : report.changes()) {
        var row = new LinkedHashMap<String, Object>();
        row.put("path", change.path());
        row.put("recordId", change.recordId());
        row.put("kind", change.kind().name());
        row.put("detail", change.detail());
        changes.add(row);
      }
      var fields = new LinkedHashMap<String, Object>();
      fields.put("changes", changes);
      return fields;
    } catch (IllegalStateException notAProjection) {
      // Files the projection does not write: nothing was read or written (memory-server: 400).
      throw new CliException(ExitCode.CONFLICT, notAProjection.getMessage(), notAProjection);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot sync the projection at " + dir, e);
    }
  }

  // ------------------------------------------------------------------ scoped forget (#85)

  /** As memory-server's {@code POST /api/v1/memories/forget/preview}: as the user. */
  @Override
  public Map<String, Object> forgetPreview(ForgetQuery query) {
    if (query.query().isPresent()) {
      // --query selects by recall (#85), so it is a command that recalls (review of #671).
      settings.requireRetrieval();
    }
    var preview =
        forgetting(
            () ->
                // As a writer over an existing store: the dry run is journalled, and the apply that
                // may follow in this invocation reuses this opening.
                open(Files.isDirectory(store), false)
                    .forgetPreview(
                        user(),
                        segment(),
                        new com.integrallis.memory.api.erasure.ForgetSelector(
                            query.type(),
                            query.predicate(),
                            query.from(),
                            query.to(),
                            query.query(),
                            query
                                .limit()
                                .orElse(
                                    com.integrallis.memory.api.erasure.ForgetSelector
                                        .DEFAULT_QUERY_LIMIT))));
    return Backend.previewFields(
        preview.previewId(),
        preview.selector(),
        preview.ids(),
        preview.total(),
        preview.state(),
        preview.at().toString(),
        preview.derived());
  }

  /** As memory-server's {@code POST /api/v1/memories/forget/apply}: as the user. */
  @Override
  public Map<String, Object> forgetApply(
      String previewId,
      Optional<List<String>> ids,
      WriteAuthority authority,
      Optional<String> reason) {
    var certificate =
        forgetting(
            () ->
                open(true, false)
                    .forgetApply(
                        user(),
                        segment(),
                        previewId,
                        ids.orElse(null),
                        authority,
                        reason.orElse(null)));
    return Backend.certificateFields(
        certificate.previewId(),
        certificate.selector(),
        certificate.authority().name(),
        certificate.issuedBy(),
        certificate.reason(),
        certificate.state(),
        certificate.forgotten(),
        certificate.at().toString(),
        certificate.derived());
  }

  /** A forget step, its library failures given the exit codes memory-server's statuses map to. */
  private static <T> T forgetting(java.util.function.Supplier<T> step) {
    try {
      return step.get();
    } catch (com.integrallis.memory.api.erasure.ForgetRefusedException refused) {
      throw new CliException(ExitCode.REFUSED, refused.getMessage(), refused);
    } catch (IllegalStateException conflict) {
      // A stale preview (StaleForgetException) or no dry run: 409 on the server.
      throw new CliException(ExitCode.CONFLICT, conflict.getMessage(), conflict);
    } catch (IllegalArgumentException invalid) {
      // Ids outside the dry run, or no condition at all: 400 on the server.
      throw new CliException(ExitCode.ERROR, invalid.getMessage(), invalid);
    }
  }

  // ------------------------------------------------------------------ erasure (#317)

  /**
   * As memory-server's {@code POST /api/v1/admin/erasure}, with the same gates in the same order:
   * off unless {@value #ERASURE_ENABLED} is true (not found, as the server's disabled route is a
   * 404); the segment restated as {@code tenant/user}; an {@link
   * com.integrallis.memory.api.erasure.ErasureAuthority} resolved as the server resolves it (one on
   * the classpath, else the shared secret in {@value #ERASURE_SHARED_SECRET}, else none), which
   * denies by default and is shown the credential in {@value #ERASURE_CREDENTIAL}. There is no
   * allow-all.
   *
   * <p>The command line is one process per command, so the purge pass that the server schedules
   * runs here at once, after the erasure: the segment's bytes leave the store's files before the
   * command returns, and the certificate reports {@code PURGED}.
   */
  @Override
  public Map<String, Object> erase(Erase request) {
    if (!erasureEnabled) {
      throw CliException.notFound(
          "erasure is disabled for this store: set "
              + ERASURE_ENABLED
              + "=true, the embedded counterpart of memory.server.erasure.enabled; nothing was"
              + " erased");
    }
    var label = settings.tenant() + "/" + settings.user();
    if (!label.equals(request.confirmSegment())) {
      throw new CliException(
          ExitCode.ERROR,
          "confirmSegment must equal the segment being erased; expected "
              + label
              + " and got "
              + request.confirmSegment());
    }
    // As on the server (#474, owner decision B): no credential, no authority asked; a throwing
    // authority denies.
    var decision =
        com.integrallis.memory.api.erasure.ErasureAuthority.decide(
            authority(),
            new com.integrallis.memory.api.erasure.ErasureAuthority.Request(
                label, request.requestId(), request.issuedBy(), credential()));
    if (decision
        instanceof com.integrallis.memory.api.erasure.ErasureAuthority.Decision.Denied denied) {
      throw new CliException(ExitCode.REFUSED, denied.reason());
    }
    var allowed = (com.integrallis.memory.api.erasure.ErasureAuthority.Decision.Allowed) decision;
    var approvedBy = allowed.approvedBy();
    var body = new LinkedHashMap<String, Object>();
    if (request.dryRun()) {
      body.put("segment", label);
      body.put("requestId", request.requestId());
      body.put("wouldEraseRecords", open(false, false).engine().records(segment()).size());
      body.put("erased", false);
      return body;
    }
    var memory = open(true, true);
    com.integrallis.memory.api.erasure.ErasureCertificate certificate;
    try {
      certificate =
          // As the approver, acting for the segment's user (#474), as the server erases.
          memory.erase(allowed.principalFor(segment()), segment(), request.requestId());
    } catch (com.integrallis.memory.core.MemoryStore.DuplicateErasureRequestException duplicate) {
      throw new CliException(ExitCode.CONFLICT, duplicate.getMessage(), duplicate);
    }
    purgeOrWarn(memory::purgePending, env.err());
    certificate = memory.erasureStatus(settings.tenant(), request.requestId()).orElse(certificate);
    body.put("segment", label);
    body.put("requestId", certificate.requestId());
    body.put("erasedAt", certificate.erasedAt().toString());
    body.put("recordsErased", certificate.recordsErased());
    body.put("method", certificate.method().name());
    body.put("issuedBy", certificate.issuedBy());
    body.put("approvedBy", approvedBy);
    body.put("complete", certificate.complete());
    body.put(
        "journal",
        !certificate.journalRedactable()
            ? "cannot-redact"
            : certificate.purgeStatus() == com.integrallis.memory.api.erasure.PurgeStatus.PURGED
                ? "removed"
                : "hidden");
    body.put(
        "journalEntriesRedacted",
        certificate.journalEntriesRedacted().isPresent()
            ? certificate.journalEntriesRedacted().getAsInt()
            : null);
    // The server's guarded and structured sessions and CANTOR receipts have no embedded store.
    body.put("structuredEntriesErased", 0);
    body.put("cantorReceiptsErased", 0);
    putPurge(body, certificate);
    return body;
  }

  /**
   * As memory-server's {@code GET /api/v1/admin/erasure/{requestId}}: off unless enabled, the
   * authority asked about the segment before anything is looked up, and a refused caller, an
   * unknown request and another segment's request all answered not found.
   */
  @Override
  public Map<String, Object> erasureStatus(String requestId) {
    var label = settings.tenant() + "/" + settings.user();
    var missing =
        CliException.notFound("No erasure of " + label + " fulfilled request " + requestId);
    if (!erasureEnabled) {
      throw CliException.notFound(
          "erasure is disabled for this store: set " + ERASURE_ENABLED + "=true");
    }
    var decision =
        com.integrallis.memory.api.erasure.ErasureAuthority.decide(
            authority(),
            new com.integrallis.memory.api.erasure.ErasureAuthority.Request(
                label, requestId, "erasure status", credential()));
    if (!(decision
        instanceof com.integrallis.memory.api.erasure.ErasureAuthority.Decision.Allowed)) {
      throw missing;
    }
    var certificate =
        open(false, false)
            .erasureStatus(settings.tenant(), requestId)
            .filter(found -> found.segment().equals(segment().segment()))
            .orElseThrow(() -> missing);
    var body = new LinkedHashMap<String, Object>();
    body.put("segment", label);
    body.put("requestId", certificate.requestId());
    body.put("erasedAt", certificate.erasedAt().toString());
    body.put("recordsErased", certificate.recordsErased());
    body.put("method", certificate.method().name());
    body.put("issuedBy", certificate.issuedBy());
    body.put("complete", certificate.complete());
    putPurge(body, certificate);
    return body;
  }

  /**
   * Runs the purge pass after an erasure, which has already happened: the segment is hidden and the
   * ledger holds the obligation (#454 review). A pass that fails leaves the erasure {@code
   * PENDING}, completed by the next command's resume or pass, so it is a warning on stderr and not
   * a failure of the command; running the same erase again is harmless.
   *
   * @return whether the pass ran
   */
  static boolean purgeOrWarn(Runnable purge, java.io.PrintStream err) {
    try {
      purge.run();
      return true;
    } catch (RuntimeException failed) {
      err.println(
          "memory: warning: erased, purge pending: the purge pass failed ("
              + failed.getMessage()
              + "); the erased bytes leave the store's files on the next command that opens it"
              + " as a writer, by the purge deadline at the latest");
      return false;
    }
  }

  /** The authority the server would resolve: one on the classpath, else the shared secret. */
  private com.integrallis.memory.api.erasure.ErasureAuthority authority() {
    var discovered = com.integrallis.memory.api.erasure.ErasureAuthority.discover();
    return discovered == com.integrallis.memory.api.erasure.ErasureAuthority.denyAll()
        ? com.integrallis.memory.api.erasure.ErasureAuthority.sharedSecret(
            env.variables().get(ERASURE_SHARED_SECRET))
        : discovered;
  }

  private Optional<String> credential() {
    return Optional.ofNullable(env.variables().get(ERASURE_CREDENTIAL))
        .filter(value -> !value.isBlank());
  }

  /** The purge fields, as the server's erasure routes write them. */
  private static void putPurge(
      Map<String, Object> body, com.integrallis.memory.api.erasure.ErasureCertificate certificate) {
    body.put("purgeStatus", certificate.purgeStatus().name());
    body.put("purgeDeadline", certificate.purgeDeadline().toString());
    body.put("purgedAt", certificate.purgedAt().map(Object::toString).orElse(null));
    body.put(
        "overdue",
        certificate.purgeStatus() != com.integrallis.memory.api.erasure.PurgeStatus.PURGED
            && Instant.now().isAfter(certificate.purgeDeadline()));
  }

  /** The user, never the agent: forget and erasure act for the user's segment, as on the server. */
  private Principal user() {
    return Principal.user(settings.user(), settings.tenant());
  }

  // ------------------------------------------------------------------ task scopes (#292)

  /**
   * As memory-server's {@code POST /api/v1/tasks}: a task in the principal's own scope, or a child
   * of an open task. The task is a session in the store's {@code sessions.log}, so it outlives this
   * invocation and the next command reaches it by id.
   */
  @Override
  public TaskBegun beginTask(TaskBegin request) {
    if (request.contextQuery().isPresent()) {
      settings.requireRetrieval();
    }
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

  /**
   * Opens the store for {@code memory shell} (#402), which runs any command on this one backend:
   * persisted (the store directory is created if missing), holding the store lock until {@link
   * #close()}, with the segment indexed. A new empty store defers creation of its vector index
   * until an actual vector operation needs the dimension, so reaching the prompt loads no model.
   * Existing indexes are checked and missing vectors repaired before the session serves commands.
   */
  void openForSession() {
    open(true, true);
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
        try {
          if (reranker != null) {
            reranker.close();
          }
        } finally {
          if (lock != null) {
            lock.close();
          }
        }
      }
    }
  }

  // ------------------------------------------------------------------ assembly

  /**
   * The store opened as a writer, with its vector index, for a command that serves it rather than
   * running one operation on it ({@code memory mcp}, #46). The writer lock is held until {@link
   * #close}.
   */
  Memory openForServing() {
    // The served tools include memory_search, so serving is a command that recalls (#626).
    settings.requireRetrieval();
    return open(true, true);
  }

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
          Memory.builder()
              .embedder(embedder)
              .vectorIndex(vectors)
              .taskOutcomeGate(taskOutcomeGate)
              // Fusion and the two gates (#468), as memory-server sets them; defaults unchanged.
              .retrieval(
                  retrieval.applyTo(com.integrallis.memory.api.query.RetrievalSettings.defaults()))
              .intentClassifier(retrieval.intentClassifier());
      if (retrieval.rerank()) {
        // Opened on the first recall that reaches the rerank stage, never with rerank off.
        // The model and over-fetch rerank.model and rerank.over-fetch name, as the server's (#626).
        reranker = new LazyReranker(env.rerankers().forModel(retrieval.rerankModel()), env.err());
        builder.reranker(reranker, retrieval.overFetch());
      }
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
      // Only a demonstrably absent collection can be deferred. An existing or damaged directory
      // must keep its recipe verification and erasure/restore behavior before serving anything.
      return index && Files.notExists(root)
          ? new DeferredVectorIndex(() -> persistedIndex(root))
          : persistedIndex(root);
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
        engine.records(segment()).stream()
            .filter(record -> !vectors.contains(record.scope(), record.id()))
            .count();
    if (missing > 0
        && (vectors instanceof VectorCollectionIndex || vectors instanceof DeferredVectorIndex)) {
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
          case AdmissionDecision.SpeakerPrecedenceHeld held -> held.candidate();
          case AdmissionDecision.RoleOutranked held -> held.candidate();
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
