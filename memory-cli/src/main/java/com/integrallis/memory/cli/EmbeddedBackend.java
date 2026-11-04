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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.WindowedEmbedder;
import com.integrallis.memory.facade.Memory;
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
 * <p>Cost, recorded rather than hidden: the facade's indexes live in memory, so a command that
 * searches or admits (remember, recall, update) re-embeds the caller's segment on every invocation
 * before it runs. Reads by id, listings and the journal do not. Nothing is created by a read: a
 * store directory that does not exist reads as an empty store, and {@code config} only describes
 * it.
 */
final class EmbeddedBackend implements Backend {

  /** The admission journal, newline-delimited JSON, inside the store directory. */
  static final String JOURNAL_FILE = "journal.ndjson";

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

  private Memory memory;
  private Embedder embedder;
  private boolean indexed;

  EmbeddedBackend(Settings settings, CliEnvironment env) {
    this.settings = settings;
    this.env = env;
    this.store = settings.store().orElseThrow();
    this.writePolicies = writePolicies(env.variables());
    this.isolation = isolation(env.variables());
  }

  private static Map<String, String> policyVariables() {
    var variables = new LinkedHashMap<String, String>();
    variables.put("MEMORY_ADMISSION_MAY_ADMIT", "embedded write policy: who may admit");
    variables.put("MEMORY_ADMISSION_MAY_SUPERSEDE", "embedded write policy: who may supersede");
    variables.put("MEMORY_ADMISSION_SCOPE_POLICIES", "embedded write policy: per-scope overrides");
    variables.put("MEMORY_ISOLATION_REQUIRE_AGENT", "embedded isolation: writes need an agent");
    variables.put("MEMORY_ISOLATION_REQUIRE_SESSION", "embedded isolation: writes need a session");
    variables.put("MEMORY_ISOLATION_AGENT_PRIVATE", "embedded isolation: agent memories private");
    variables.put("MEMORY_ISOLATION_GRANTS", "embedded isolation: reader>owner:cap grants");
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
    reported.put("writePolicy", writePolicies.describe());
    reported.put("isolation", isolation.describe());
    return reported;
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

  @Override
  public void close() {
    try {
      if (memory != null) {
        memory.close();
      }
    } finally {
      if (embedder instanceof AutoCloseable closeable && env.embedders().owned()) {
        try {
          closeable.close();
        } catch (Exception e) {
          env.err().println("memory: closing the embedder failed: " + e.getMessage());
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
   * @param index whether the command searches or admits, which needs the segment re-indexed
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
      embedder = env.embedders().opener().get();
      var builder = Memory.builder().embedder(embedder);
      if (persisted) {
        builder.persistentIn(store);
      }
      memory = builder.build();
      memory
          .engine()
          .admissionJournal(
              persisted
                  ? AdmissionJournal.toFile(store.resolve(JOURNAL_FILE))
                  : AdmissionJournal.inMemory(Collections.synchronizedList(new ArrayList<>())));
      memory.engine().writePolicies(writePolicies);
      memory.secured().isolation(isolation);
    }
    if (index && !indexed) {
      // Only the caller's segment: admission and recall are segment-local, and the store may hold
      // other users' segments this invocation never reads.
      memory.engine().reindex(List.of(segment()), WindowedEmbedder.over(embedder)::embed);
      indexed = true;
    }
    return memory;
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
