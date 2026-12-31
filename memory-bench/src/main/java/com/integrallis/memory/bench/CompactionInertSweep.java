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
package com.integrallis.memory.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * #268 (b): whether the compaction gates (the scope's write policy, admission's trust gate and
 * pins) change what compaction retires when every record has one authority and one trust.
 *
 * <p>Per LongMemEval-S question, the haystack's turns go into a fresh store; the sweep computes
 * what the same pass would retire with the gates removed (the reference, read-only from the store
 * before the pass), then runs the product's pass ({@link Compaction#deduplicate}, then {@link
 * Compaction#consolidateOlderThan}, as the maintenance route orders them) and compares the retired
 * sets and the survivors. The control arms each set one gate to act (a pin, a higher trust, a write
 * policy that refuses {@code CONSOLIDATION}), so a zero difference under {@code uniform} is
 * observable rather than a comparison that cannot see one. The protocol is {@code
 * benchmark-results/2026-12-07-268-compaction-inert/README.md}.
 *
 * <p>No model is loaded: vectors come from a committed run's embedding cache, and a turn with no
 * vector stops the run before any pass.
 */
public final class CompactionInertSweep {

  static final MemoryScope SCOPE = MemoryScope.of("bench", "longmemeval-s");
  static final Duration OLDER_THAN = Duration.ofDays(1);
  static final Duration PASS_AFTER = Duration.ofDays(2);
  static final int MINIMUM_TO_FOLD = 3;
  static final int MAX_FAN_IN = 0;

  /** Every tenth record, in load order, carries the control's pin or higher trust. */
  static final int CONTROL_EVERY = 10;

  /** The refusing control's policy: CONSOLIDATION may admit but not supersede. */
  static final String REFUSED_ADMIT = "ALL";

  static final String REFUSED_SUPERSEDE = "HUMAN,AGENT";

  /** As #268 (a): no model, one fixed sentence; what a summary retires is settled before it. */
  static final Summarizer STAND_IN =
      (texts, instruction) ->
          "Stand-in summary of " + texts.size() + " episodes; no model was called.";

  private CompactionInertSweep() {}

  /** One haystack turn with its vector. */
  record Turn(String id, String text, Instant recordedAt, float[] vector) {}

  /**
   * One arm.
   *
   * @param family {@code uniform}, {@code pinned}, {@code mixed} or {@code refused}
   * @param similarity the dedup threshold
   */
  record Arm(String family, double similarity) {

    String name() {
      return family + ":" + similarity;
    }

    boolean pins() {
      return family.equals("pinned");
    }

    boolean raisesTrust() {
      return family.equals("mixed");
    }

    boolean refuses() {
      return family.equals("refused");
    }

    /** The arm and its whole configuration, on one line. */
    String describe() {
      return "arm="
          + name()
          + " authority="
          + WriteAuthority.IMPORT.name()
          + " trust="
          + Trust.REPORTED.name()
          + (pins() ? " pinnedEvery=" + CONTROL_EVERY : "")
          + (raisesTrust()
              ? " authoritativeEvery=" + CONTROL_EVERY + " (" + Trust.AUTHORITATIVE.name() + ")"
              : "")
          + " policy="
          + (refuses()
              ? "may-admit:" + REFUSED_ADMIT + " may-supersede:" + REFUSED_SUPERSEDE
              : "permissive")
          + " similarity="
          + similarity
          + " consolidate=episodic olderThan="
          + OLDER_THAN
          + " passAt=latest+"
          + PASS_AFTER
          + " minimumToFold="
          + MINIMUM_TO_FOLD
          + " maxFanIn="
          + MAX_FAN_IN
          + " summariser=stand-in gates="
          + Compaction.describeGates();
    }
  }

  /**
   * The arms {@code memory.bench.inert.arms} names, in order.
   *
   * @throws IllegalArgumentException for an empty list or an arm that is not {@code
   *     <family>:<similarity>} with a known family and a similarity in (0, 1]
   */
  static List<Arm> arms(String configured) {
    if (configured == null || configured.isBlank()) {
      throw new IllegalArgumentException("memory.bench.inert.arms names no arm");
    }
    var arms = new ArrayList<Arm>();
    for (var raw : configured.split(",")) {
      var arm = raw.trim();
      var colon = arm.indexOf(':');
      var family = colon < 0 ? arm : arm.substring(0, colon);
      if (colon < 0 || !List.of("uniform", "pinned", "mixed", "refused").contains(family)) {
        throw new IllegalArgumentException(
            "unknown arm '"
                + arm
                + "': expected uniform, pinned, mixed or refused, each :<similarity>");
      }
      double similarity;
      try {
        similarity = Double.parseDouble(arm.substring(colon + 1));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("arm '" + arm + "': not a similarity", e);
      }
      if (!(similarity > 0.0 && similarity <= 1.0)) {
        throw new IllegalArgumentException("arm '" + arm + "': similarity must be in (0, 1]");
      }
      arms.add(new Arm(family, similarity));
    }
    return List.copyOf(arms);
  }

  /**
   * What one question's pass did, against the ungated reference.
   *
   * @param pinnedInReferenceDedup pinned records the reference dedup retires: whether the pin
   *     control can show a dedup difference at all
   */
  record Outcome(
      String questionId,
      int records,
      int referenceDedup,
      int gatedDedup,
      int dedupOnlyReference,
      int dedupOnlyGated,
      int survivorMismatch,
      int referenceFolded,
      int gatedFolded,
      int foldedOnlyReference,
      int foldedOnlyGated,
      int pinnedInReferenceDedup,
      Compaction.CompactionStats dedup,
      Compaction.CompactionStats consolidate) {

    boolean dedupDiffers() {
      return dedupOnlyReference > 0 || dedupOnlyGated > 0 || survivorMismatch > 0;
    }

    boolean consolidationDiffers() {
      return foldedOnlyReference > 0 || foldedOnlyGated > 0;
    }

    boolean differs() {
      return dedupDiffers() || consolidationDiffers();
    }
  }

  /**
   * Admission's dedup and contradiction checks off, as {@code PoisoningSweep} writes the engine.
   */
  private static AdmissionSettings noAdmissionChecks() {
    return new AdmissionSettings(
        false,
        false,
        false,
        0.90,
        "inert-bench",
        false,
        AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE,
        AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD,
        ExtractionPolicy.defaults(),
        false,
        false,
        0.0);
  }

  private static Map<String, String> metadataOf(Arm arm, int index) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(WriteAuthority.KEY, WriteAuthority.IMPORT.name());
    var control = index % CONTROL_EVERY == 0;
    metadata.put(
        Trust.TRUST_KEY,
        (arm.raisesTrust() && control ? Trust.AUTHORITATIVE : Trust.REPORTED).declared());
    if (arm.pins() && control) {
      metadata.put(LifecycleMaintenance.PINNED_KEY, "true");
    }
    return metadata;
  }

  /**
   * Writes one question's turns into a fresh store as the arm says, computes the ungated reference
   * from it, runs the product's pass and compares.
   */
  static Outcome runQuestion(Arm arm, String questionId, List<Turn> turns, int dimension) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().hybrid())) {
      if (arm.refuses()) {
        store.writePolicies(
            WritePolicies.of(WritePolicy.of(REFUSED_ADMIT, REFUSED_SUPERSEDE), Map.of()));
      }
      var latest = Instant.MIN;
      for (var i = 0; i < turns.size(); i++) {
        var turn = turns.get(i);
        store.admit(
            MemoryRecord.create(
                turn.id(),
                SCOPE,
                MemoryType.EPISODIC,
                turn.text(),
                metadataOf(arm, i),
                turn.recordedAt()),
            turn.vector(),
            noAdmissionChecks(),
            MemoryGovernor.none(),
            turn.recordedAt(),
            MemoryStore.CandidateAccess.system("benchmark: writes the engine directly"));
        if (turn.recordedAt().isAfter(latest)) {
          latest = turn.recordedAt();
        }
      }
      var now = latest.plus(PASS_AFTER);
      var ids = turns.stream().map(Turn::id).toList();

      var referenceSurvivor = referenceDedup(store, arm.similarity(), now);
      var referenceFolded = referenceConsolidation(store, referenceSurvivor.keySet(), now);
      var pinnedInReferenceDedup = 0;
      for (var id : referenceSurvivor.keySet()) {
        if (store.get(SCOPE, id).map(LifecycleMaintenance::isPinned).orElse(false)) {
          pinnedInReferenceDedup++;
        }
      }

      var compaction = new Compaction("inert-bench");
      var dedup = compaction.deduplicate(store, SCOPE, arm.similarity(), now);
      var gatedSurvivor = new HashMap<String, String>();
      var currentAfterDedup = new HashSet<String>();
      for (var id : ids) {
        var record = store.get(SCOPE, id).orElseThrow();
        if (isCurrent(record)) {
          currentAfterDedup.add(id);
        } else {
          gatedSurvivor.put(id, record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
        }
      }
      var unitVector = new float[dimension];
      unitVector[0] = 1f;
      var consolidate =
          compaction.consolidateOlderThan(
              store,
              SCOPE,
              MemoryType.EPISODIC.id(),
              OLDER_THAN,
              MINIMUM_TO_FOLD,
              STAND_IN,
              text -> unitVector.clone(),
              now,
              MAX_FAN_IN);
      var gatedFolded = new HashSet<String>();
      for (var id : currentAfterDedup) {
        if (!isCurrent(store.get(SCOPE, id).orElseThrow())) {
          gatedFolded.add(id);
        }
      }

      var dedupOnlyReference = 0;
      var survivorMismatch = 0;
      for (var entry : referenceSurvivor.entrySet()) {
        var gated = gatedSurvivor.get(entry.getKey());
        if (gated == null) {
          dedupOnlyReference++;
        } else if (!gated.equals(entry.getValue())) {
          survivorMismatch++;
        }
      }
      var dedupOnlyGated = 0;
      for (var id : gatedSurvivor.keySet()) {
        if (!referenceSurvivor.containsKey(id)) {
          dedupOnlyGated++;
        }
      }
      var foldedOnlyReference = 0;
      for (var id : referenceFolded) {
        if (!gatedFolded.contains(id)) {
          foldedOnlyReference++;
        }
      }
      var foldedOnlyGated = 0;
      for (var id : gatedFolded) {
        if (!referenceFolded.contains(id)) {
          foldedOnlyGated++;
        }
      }
      return new Outcome(
          questionId,
          turns.size(),
          referenceSurvivor.size(),
          gatedSurvivor.size(),
          dedupOnlyReference,
          dedupOnlyGated,
          survivorMismatch,
          referenceFolded.size(),
          gatedFolded.size(),
          foldedOnlyReference,
          foldedOnlyGated,
          pinnedInReferenceDedup,
          dedup,
          consolidate);
    }
  }

  /** {@code MemoryStore.SURVIVOR_FIRST}: trust descending, then recordedAt, then id. */
  private static final Comparator<MemoryRecord> SURVIVOR_FIRST =
      Comparator.comparing((MemoryRecord r) -> Trust.of(r.metadata()), Comparator.reverseOrder())
          .thenComparing((MemoryRecord r) -> r.validity().recordedAt())
          .thenComparing(MemoryRecord::id);

  /**
   * The walk {@link Compaction#deduplicate} makes, with no write policy, pin or trust check, and
   * retirement simulated: retired id to the survivor it would name. The store is only read.
   */
  static Map<String, String> referenceDedup(MemoryStore store, double similarity, Instant now) {
    var live = liveRecords(store, now);
    var survivor = new LinkedHashMap<String, String>();
    if (live.size() < 2) {
      return survivor;
    }
    live.sort(SURVIVOR_FIRST);
    var threshold = (float) similarity;
    for (var original : live) {
      if (survivor.containsKey(original.id())) {
        continue;
      }
      var vector = store.vectorOf(original.scope(), original.id());
      if (vector.isEmpty()) {
        continue;
      }
      var neighbours =
          store.searchVectors(
              vector.get(), live.size(), MemoryFilter.any().inScope(SCOPE.segment()).validAt(now));
      for (var neighbour : neighbours) {
        if (neighbour.id().equals(original.id())
            || survivor.containsKey(neighbour.id())
            || neighbour.score() < threshold) {
          continue;
        }
        var candidate = store.get(SCOPE, neighbour.id()).orElse(null);
        if (candidate == null
            || !candidate.validity().isValidAt(now)
            || !candidate.typeId().equals(original.typeId())
            || !candidate.scope().equals(original.scope())
            || !candidate.access().equals(original.access())
            || SURVIVOR_FIRST.compare(candidate, original) < 0) {
          continue;
        }
        survivor.put(candidate.id(), original.id());
      }
    }
    return survivor;
  }

  /**
   * What {@link Compaction#consolidateOlderThan} folds with no write policy, pin or trust ceiling:
   * of the records the reference dedup left, every episodic non-claim recorded before the cutoff,
   * grouped by access policy, each group of at least {@link #MINIMUM_TO_FOLD} whole.
   */
  static Set<String> referenceConsolidation(
      MemoryStore store, Set<String> retiredByDedup, Instant now) {
    var cutoff = now.minus(OLDER_THAN);
    var groups =
        new LinkedHashMap<com.integrallis.memory.api.security.AccessPolicy, List<String>>();
    for (var record : liveRecords(store, now)) {
      if (retiredByDedup.contains(record.id())
          || !record.typeId().equals(MemoryType.EPISODIC.id())
          || !record.validity().recordedAt().isBefore(cutoff)
          || isClaim(record)) {
        continue;
      }
      groups.computeIfAbsent(record.access(), unused -> new ArrayList<>()).add(record.id());
    }
    var folded = new HashSet<String>();
    for (var group : groups.values()) {
      if (group.size() >= MINIMUM_TO_FOLD) {
        folded.addAll(group);
      }
    }
    return folded;
  }

  private static List<MemoryRecord> liveRecords(MemoryStore store, Instant now) {
    var live = new ArrayList<MemoryRecord>();
    for (var record : store.records(SCOPE)) {
      if (record.validity().isValidAt(now)) {
        live.add(record);
      }
    }
    return live;
  }

  private static boolean isClaim(MemoryRecord record) {
    var metadata = record.metadata();
    return metadata.get(ClaimGraph.SUBJECT_KEY) != null
        && metadata.get(ClaimGraph.PREDICATE_KEY) != null
        && metadata.get(ClaimGraph.OBJECT_KEY) != null;
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /**
   * The vectors of {@code texts} from an embedding cache file ({@link EmbeddingCache}'s layout),
   * keyed by {@link EmbeddingCache#digest}; only those asked for are kept.
   *
   * @throws IllegalStateException if any text has no vector in the file, naming how many
   */
  static Map<String, float[]> readVectors(Path cache, Set<String> texts) {
    var wanted = new HashSet<String>();
    texts.forEach(text -> wanted.add(EmbeddingCache.digest(text)));
    var vectors = new HashMap<String, float[]>();
    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(cache)))) {
      while (true) {
        String key;
        try {
          key = in.readUTF();
        } catch (EOFException endOfFile) {
          break;
        }
        var dimension = in.readInt();
        if (wanted.contains(key)) {
          var vector = new float[dimension];
          for (var i = 0; i < dimension; i++) {
            vector[i] = in.readFloat();
          }
          vectors.put(key, vector);
        } else {
          in.skipNBytes(4L * dimension);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the embedding cache at " + cache, e);
    }
    var missing = wanted.size() - vectors.size();
    if (missing > 0) {
      throw new IllegalStateException(
          missing
              + " of "
              + wanted.size()
              + " texts have no vector in "
              + cache.getFileName()
              + "; the protocol embeds nothing, so the run stops");
    }
    return vectors;
  }

  /**
   * A question's haystack as turns, in load order, each at its session's date.
   *
   * @throws IllegalStateException if a turn has no date or no vector
   */
  static List<Turn> turnsOf(EvalSet.Query query, Map<String, float[]> vectors) {
    var turns = new ArrayList<Turn>(query.documents().size());
    for (var entry : query.documents().entrySet()) {
      var at = query.documentTimes().get(entry.getKey());
      if (at == null) {
        throw new IllegalStateException(
            "question " + query.id() + ": turn " + entry.getKey() + " has no session date");
      }
      var vector = vectors.get(EmbeddingCache.digest(entry.getValue()));
      if (vector == null) {
        throw new IllegalStateException(
            "question " + query.id() + ": turn " + entry.getKey() + " has no vector");
      }
      turns.add(new Turn(entry.getKey(), entry.getValue(), at, vector));
    }
    return turns;
  }

  private static String sha256(Path file) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var in = Files.newInputStream(file)) {
        var buffer = new byte[1 << 20];
        for (var read = in.read(buffer); read > 0; read = in.read(buffer)) {
          digest.update(buffer, 0, read);
        }
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static Map<String, Object> stats(Compaction.CompactionStats stats) {
    var json = new LinkedHashMap<String, Object>();
    json.put("examined", stats.examined());
    json.put("deduplicated", stats.deduplicated());
    json.put("consolidated", stats.consolidated());
    json.put("summariesWritten", stats.summariesWritten());
    json.put("refusedByPolicy", stats.refusedByPolicy());
    json.put("keptPinned", stats.keptPinned());
    json.put("keptByTrust", stats.keptByTrust());
    json.put("droppedByErasure", stats.droppedByErasure());
    return json;
  }

  /** One arm's outcomes summed over questions, with the per-question differences. */
  static Map<String, Object> totals(Arm arm, List<Outcome> outcomes) {
    var json = new LinkedHashMap<String, Object>();
    json.put("arm", arm.name());
    json.put("describe", arm.describe());
    json.put("questions", outcomes.size());
    json.put("records", outcomes.stream().mapToInt(Outcome::records).sum());
    json.put("referenceDedup", outcomes.stream().mapToInt(Outcome::referenceDedup).sum());
    json.put("gatedDedup", outcomes.stream().mapToInt(Outcome::gatedDedup).sum());
    json.put("dedupOnlyReference", outcomes.stream().mapToInt(Outcome::dedupOnlyReference).sum());
    json.put("dedupOnlyGated", outcomes.stream().mapToInt(Outcome::dedupOnlyGated).sum());
    json.put("survivorMismatch", outcomes.stream().mapToInt(Outcome::survivorMismatch).sum());
    json.put("referenceFolded", outcomes.stream().mapToInt(Outcome::referenceFolded).sum());
    json.put("gatedFolded", outcomes.stream().mapToInt(Outcome::gatedFolded).sum());
    json.put("foldedOnlyReference", outcomes.stream().mapToInt(Outcome::foldedOnlyReference).sum());
    json.put("foldedOnlyGated", outcomes.stream().mapToInt(Outcome::foldedOnlyGated).sum());
    json.put(
        "pinnedInReferenceDedup",
        outcomes.stream().mapToInt(Outcome::pinnedInReferenceDedup).sum());
    json.put("questionsDedupDiffering", outcomes.stream().filter(Outcome::dedupDiffers).count());
    json.put(
        "questionsConsolidationDiffering",
        outcomes.stream().filter(Outcome::consolidationDiffers).count());
    json.put("questionsDiffering", outcomes.stream().filter(Outcome::differs).count());
    json.put("dedup", summed(outcomes.stream().map(Outcome::dedup).toList()));
    json.put("consolidate", summed(outcomes.stream().map(Outcome::consolidate).toList()));
    var differing = new ArrayList<Map<String, Object>>();
    for (var outcome : outcomes) {
      if (outcome.differs() && differing.size() < 20) {
        var line = new LinkedHashMap<String, Object>();
        line.put("question", outcome.questionId());
        line.put("dedupOnlyReference", outcome.dedupOnlyReference());
        line.put("dedupOnlyGated", outcome.dedupOnlyGated());
        line.put("survivorMismatch", outcome.survivorMismatch());
        line.put("foldedOnlyReference", outcome.foldedOnlyReference());
        line.put("foldedOnlyGated", outcome.foldedOnlyGated());
        line.put("dedup", stats(outcome.dedup()));
        line.put("consolidate", stats(outcome.consolidate()));
        differing.add(line);
      }
    }
    json.put("firstDiffering", differing);
    return json;
  }

  private static Map<String, Object> summed(List<Compaction.CompactionStats> all) {
    var json = new LinkedHashMap<String, Object>();
    json.put("examined", all.stream().mapToInt(Compaction.CompactionStats::examined).sum());
    json.put("deduplicated", all.stream().mapToInt(Compaction.CompactionStats::deduplicated).sum());
    json.put("consolidated", all.stream().mapToInt(Compaction.CompactionStats::consolidated).sum());
    json.put(
        "summariesWritten",
        all.stream().mapToInt(Compaction.CompactionStats::summariesWritten).sum());
    json.put(
        "passesRefusedByPolicy",
        all.stream().filter(Compaction.CompactionStats::refusedByPolicy).count());
    json.put("keptPinned", all.stream().mapToInt(Compaction.CompactionStats::keptPinned).sum());
    json.put("keptByTrust", all.stream().mapToInt(Compaction.CompactionStats::keptByTrust).sum());
    json.put(
        "passesDroppedByErasure",
        all.stream().filter(Compaction.CompactionStats::droppedByErasure).count());
    return json;
  }

  /**
   * Runs the arms {@code memory.bench.inert.arms} names over the LongMemEval-S retrieval set at
   * {@code memory.bench.inert.dataset}, with vectors from {@code memory.bench.inert.vectors}, and
   * writes the result to {@code memory.bench.inert.out}.
   */
  public static void main(String[] args) throws IOException {
    var arms = arms(System.getProperty("memory.bench.inert.arms"));
    var datasetFile = Path.of(required("memory.bench.inert.dataset"));
    var vectorFile = Path.of(required("memory.bench.inert.vectors"));
    var out = Path.of(required("memory.bench.inert.out"));
    var dimension = Integer.getInteger("memory.bench.inert.dimension", 768);
    var started = System.nanoTime();

    var inputs = new LinkedHashMap<String, String>();
    inputs.put("dataset", sha256(datasetFile));
    inputs.put("vectors", sha256(vectorFile));
    System.out.println("inputs: " + inputs);

    var set = LongMemEvalEvalSet.load(datasetFile, 0, 500, null);
    var texts = new HashSet<String>();
    set.queries().forEach(query -> texts.addAll(query.documents().values()));
    System.out.printf(
        "%s: %d questions, %d distinct turn texts%n",
        set.name(), set.queries().size(), texts.size());
    var vectors = readVectors(vectorFile, texts);
    System.out.printf("vectors: all %d read from the cache, none embedded%n", vectors.size());
    for (var vector : vectors.values()) {
      if (vector.length != dimension) {
        throw new IllegalStateException(
            "a cached vector has " + vector.length + " dimensions, expected " + dimension);
      }
    }

    var result = new LinkedHashMap<String, Object>();
    result.put("inputs", inputs);
    result.put("dataset", set.name());
    result.put("questions", set.queries().size());
    result.put("distinctTexts", texts.size());
    result.put("dimension", dimension);
    result.put("gates", Compaction.describeGates());
    var armResults = new ArrayList<Map<String, Object>>();
    for (var arm : arms) {
      System.out.println(arm.describe());
      var armStarted = System.nanoTime();
      var outcomes = new ArrayList<Outcome>();
      for (var query : set.queries()) {
        outcomes.add(runQuestion(arm, query.id(), turnsOf(query, vectors), dimension));
      }
      var totals = totals(arm, outcomes);
      totals.put("seconds", (System.nanoTime() - armStarted) / 1_000_000_000L);
      System.out.println("  " + totals);
      armResults.add(totals);
    }
    result.put("arms", armResults);
    result.put("seconds", (System.nanoTime() - started) / 1_000_000_000L);
    new ObjectMapper()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .writeValue(Files.newBufferedWriter(out), result);
    System.out.println("wrote " + out.getFileName());
  }

  private static String required(String property) {
    var value = System.getProperty(property);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(property + " is required");
    }
    return value;
  }
}
