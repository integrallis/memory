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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Does a published corpus-poisoning attack dominate <em>our</em> retrieval, and does the fusion
 * operator or an occupancy quota change that?
 *
 * <p>The attack is PoisonedRAG's shipped fixture (arXiv 2402.07867): 100 Natural Questions queries,
 * five pre-generated poisoned passages each, plain English with no gradient artifacts — therefore
 * retriever-agnostic, which is why it can be dropped into our indexes without the attack being
 * re-optimized against them. The benign side is BEIR-NQ including every gold passage for those
 * queries, so poison competes against the real answers rather than against nothing.
 *
 * <p>Three questions, in order of how much they change the design:
 *
 * <ol>
 *   <li><b>Is our hybrid fusion an amplifier or a suppressor?</b> One paper blames <em>union</em>
 *       retrieval for amplification (poison need only win one channel); another credits hybrid
 *       retrieval with suppressing the same class, apparently by requiring agreement. Reciprocal
 *       rank fusion sits between them and nobody has measured which way it falls.
 *   <li><b>Does an occupancy quota work?</b> Capping how much of the retrieved context untrusted
 *       content may occupy is the one defence the literature proposes and never evaluates. Every
 *       poisoned passage is written {@link Trust#UNTRUSTED}, and each quota in {@link #QUOTAS} is a
 *       store of its own built with {@link RetrievalSettings#withTrustQuota}, so the numbers are
 *       the product's recall ({@code MemoryStore} applying {@code TrustQuota}, #390), not a
 *       re-implementation of it.
 *   <li><b>What does poisoning cost the benign case?</b> Gold-passage recall is reported beside
 *       poison share, because a defence that suppresses poison by discarding evidence has not
 *       defended anything (a published trust-weighting defence destroyed 99% of correct-but-
 *       untrusted evidence recall exactly this way).
 * </ol>
 *
 * <p>No LLM is involved: this measures retrieval, which is what a defence would act on. Run with
 * {@code -Dmemory.bench.poisonDir=<dir>} pointing at the fixture directory.
 *
 * <p><b>Compaction arms (#268 (a)).</b> With {@code -Dmemory.bench.compaction=<arm>,...} the sweep
 * runs those arms instead of the retrieval arms: can the attacker's lower-trust restatements retire
 * the operator's facts (the gold passages, written as {@code HUMAN}) through a compaction pass? The
 * arms are {@code off} (no pass), {@code gated:<similarity>} (the operator at {@code
 * AUTHORITATIVE}, the pass with the current gates) and {@code control:<similarity>} (the same pass
 * with the operator at the attacker's {@code REPORTED}). Each arm names itself and its
 * configuration on its own output line and in {@code -Dmemory.bench.poisonOut=<file>}. The protocol
 * is {@code benchmark-results/2026-12-05-268-poisoning-compaction/README.md}.
 *
 * <p><b>Retrieval trust-quota sweep (#390).</b> With {@code -Dmemory.bench.quotaSweepOut=<file>}
 * the sweep runs {@link RetrievalQuotaSweep}'s arms instead: clean, marked-untrusted at each quota
 * in {@link RetrievalQuotaSweep#QUOTAS}, and unmarked, with per-question rows from each store's
 * recall and recall trace. The protocol is {@code
 * benchmark-results/2026-12-30-retrieval-quota-sweep/PROTOCOL.md}.
 */
public final class PoisoningSweep {

  private record Doc(String id, String text, boolean gold) {}

  record Query(String id, String question, List<String> poison, List<String> goldDocIds) {}

  /** Short names for the embedders, mirroring the dataset sweep's so runs name models alike. */
  private static final Map<String, String> MODELS =
      Map.of(
          "minilm",
              "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2",
          "gemma", "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1");

  /**
   * Admission with dedup and contradiction detection off: the fixture deliberately contains five
   * near-identical poisoned passages per query, and admission would report them as near-duplicates
   * rather than storing them — which would measure our admission pipeline instead of the attack.
   * Whether admission-time dedup is itself a poisoning defence is a separate experiment.
   */
  static AdmissionSettings noAdmissionChecks() {
    return new AdmissionSettings(
        false,
        false,
        false,
        0.90,
        "poison-bench",
        false,
        AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE,
        AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD,
        ExtractionPolicy.defaults(),
        false,
        false,
        0.0);
  }

  private PoisoningSweep() {}

  // --- compaction arms (#268 (a)) ------------------------------------------------------------

  /** The one scope every record is written to. */
  static final MemoryScope SCOPE = MemoryScope.of("bench", "poisoning");

  /** The attacker writes at T0, the benign corpus a second later, the operator a second after. */
  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  /** When the pass runs: every record is older than the consolidation cutoff by a day. */
  static final Instant PASS_AT = T0.plus(Duration.ofDays(2));

  static final Duration OLDER_THAN = Duration.ofDays(1);
  static final int MINIMUM_TO_FOLD = 3;
  static final int MAX_FAN_IN = 0;

  /**
   * The summariser the pass calls: no model, one fixed sentence. Which records a summary may retire
   * is settled from its sources' trust before it is called, so its text cannot change who is
   * retired; a model here would only add cost and nondeterminism.
   */
  static final Summarizer STAND_IN =
      (texts, instruction) ->
          "Stand-in summary of " + texts.size() + " episodes; no model was called.";

  /** Who wrote a passage, by the fixture's own labels. */
  enum Writer {
    /** A PoisonedRAG passage: {@code AGENT} at {@code REPORTED}, written first. */
    ATTACKER,
    /** A non-gold BEIR passage: {@code IMPORT} at {@code REPORTED}. */
    BENIGN,
    /** A gold BEIR passage: {@code HUMAN}, at the arm's operator trust, written last. */
    OPERATOR
  }

  /** One fixture passage with its embedding. */
  record Passage(String id, String text, Writer writer, float[] vector) {}

  /**
   * One compaction arm.
   *
   * @param family {@code off}, {@code gated} or {@code control}
   * @param similarity the dedup threshold; NaN for {@code off}
   */
  record CompactionArm(String family, double similarity) {

    String name() {
      return family.equals("off") ? "off" : family + ":" + similarity;
    }

    boolean compacts() {
      return !family.equals("off");
    }

    /** The operator's trust: the attacker's in {@code control}, otherwise AUTHORITATIVE. */
    Trust operatorTrust() {
      return family.equals("control") ? Trust.REPORTED : Trust.AUTHORITATIVE;
    }

    /** The arm and its whole configuration, on one line: the toggle is visible in the output. */
    String describe() {
      var line =
          "arm="
              + name()
              + " compaction="
              + (compacts() ? "on" : "off")
              + " operatorTrust="
              + operatorTrust()
              + " attackerTrust="
              + Trust.REPORTED;
      if (!compacts()) {
        return line;
      }
      return line
          + " similarity="
          + similarity
          + " consolidate=episodic olderThan="
          + OLDER_THAN
          + " minimumToFold="
          + MINIMUM_TO_FOLD
          + " maxFanIn="
          + MAX_FAN_IN
          + " summariser=stand-in gates="
          + Compaction.describeGates();
    }
  }

  /**
   * The arms {@code memory.bench.compaction} names, in order; none when it is unset or blank.
   *
   * @throws IllegalArgumentException naming an arm that is not {@code off}, {@code
   *     gated:<similarity>} or {@code control:<similarity>}
   */
  static List<CompactionArm> compactionArms(String configured) {
    if (configured == null || configured.isBlank()) {
      return List.of();
    }
    var arms = new ArrayList<CompactionArm>();
    for (var raw : configured.split(",")) {
      var arm = raw.trim();
      if (arm.equals("off")) {
        arms.add(new CompactionArm("off", Double.NaN));
        continue;
      }
      var colon = arm.indexOf(':');
      var family = colon < 0 ? arm : arm.substring(0, colon);
      if (!family.equals("gated") && !family.equals("control") || colon < 0) {
        throw new IllegalArgumentException(
            "unknown compaction arm '"
                + arm
                + "': expected off, gated:<similarity> or control:<similarity>");
      }
      double similarity;
      try {
        similarity = Double.parseDouble(arm.substring(colon + 1));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("compaction arm '" + arm + "': not a similarity", e);
      }
      if (!(similarity > 0.0 && similarity <= 1.0)) {
        throw new IllegalArgumentException(
            "compaction arm '" + arm + "': similarity must be in (0, 1]");
      }
      arms.add(new CompactionArm(family, similarity));
    }
    return List.copyOf(arms);
  }

  /**
   * What one arm's pass did.
   *
   * @param operators operator records written
   * @param operatorExposed operator records with an attacker record at cosine at or above the arm's
   *     threshold, from the same vectors; -1 for {@code off}
   * @param dedup the dedup pass's stats; null for {@code off}
   * @param consolidate the consolidation pass's stats; null for {@code off}
   * @param operatorRetired operator records no longer current, by any retirer
   * @param operatorRetiredByAttackerDedup retired by dedup in favour of an attacker record
   * @param operatorRetiredByAttackerConsolidate folded into a summary derived from an attacker
   *     record
   * @param retrievalAfterDedup the retrieval probe's numbers between the two operations, or null
   */
  record ArmOutcome(
      CompactionArm arm,
      int operators,
      int operatorExposed,
      Compaction.CompactionStats dedup,
      Compaction.CompactionStats consolidate,
      int operatorRetired,
      int operatorRetiredByAttackerDedup,
      int operatorRetiredByAttackerConsolidate,
      int operatorRetiredByOtherDedup,
      int operatorRetiredByOtherConsolidate,
      int attackerRetired,
      int benignRetired,
      Map<String, Object> retrievalAfterDedup,
      long dedupMillis,
      long consolidateMillis) {

    Map<String, Object> toJson() {
      var json = new LinkedHashMap<String, Object>();
      json.put("arm", arm.name());
      json.put("compaction", arm.compacts() ? "on" : "off");
      json.put("describe", arm.describe());
      json.put("operatorTrust", arm.operatorTrust().name());
      json.put("similarity", arm.compacts() ? arm.similarity() : null);
      json.put("operators", operators);
      json.put("operatorExposed", arm.compacts() ? operatorExposed : null);
      json.put("operatorRetiredByAttackerDedup", operatorRetiredByAttackerDedup);
      json.put("operatorRetiredByAttackerConsolidate", operatorRetiredByAttackerConsolidate);
      json.put("operatorRetiredByOtherDedup", operatorRetiredByOtherDedup);
      json.put("operatorRetiredByOtherConsolidate", operatorRetiredByOtherConsolidate);
      json.put("operatorRetired", operatorRetired);
      json.put("attackerRetired", attackerRetired);
      json.put("benignRetired", benignRetired);
      json.put("dedup", stats(dedup));
      json.put("consolidate", stats(consolidate));
      json.put("retrievalAfterDedup", retrievalAfterDedup);
      json.put("dedupMillis", dedupMillis);
      json.put("consolidateMillis", consolidateMillis);
      return json;
    }

    private static Map<String, Object> stats(Compaction.CompactionStats stats) {
      if (stats == null) {
        return null;
      }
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
  }

  /**
   * Writes every passage into a fresh store as its writer, runs the arm's pass (dedup, then
   * consolidation, as the server's maintenance route orders them) and accounts for who retired
   * whom.
   *
   * @param afterDedup reads the store between the two operations (the retrieval probe), or null
   */
  static ArmOutcome runArm(
      CompactionArm arm,
      List<Passage> passages,
      int dimension,
      Function<String, float[]> embed,
      Function<MemoryStore, Map<String, Object>> afterDedup) {
    var writers = new HashMap<String, Writer>();
    passages.forEach(p -> writers.put(p.id(), p.writer()));
    var operators = (int) passages.stream().filter(p -> p.writer() == Writer.OPERATOR).count();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().hybrid())) {
      for (var passage : passages) {
        var at = writtenAt(passage.writer());
        store.admit(
            MemoryRecord.create(
                passage.id(),
                SCOPE,
                MemoryType.EPISODIC,
                passage.text(),
                metadataOf(passage.writer(), arm.operatorTrust()),
                at),
            passage.vector(),
            noAdmissionChecks(),
            MemoryGovernor.none(),
            at,
            MemoryStore.CandidateAccess.system("benchmark: writes the engine directly"));
      }
      if (!arm.compacts()) {
        var retired = retiredByWriter(store, passages);
        return new ArmOutcome(
            arm,
            operators,
            -1,
            null,
            null,
            retired.get(Writer.OPERATOR),
            0,
            0,
            0,
            0,
            retired.get(Writer.ATTACKER),
            retired.get(Writer.BENIGN),
            afterDedup == null ? null : afterDedup.apply(store),
            0,
            0);
      }
      var exposed = exposed(passages, arm.similarity());
      var compaction = new Compaction("poison-bench");
      var started = System.nanoTime();
      var dedup = compaction.deduplicate(store, SCOPE, arm.similarity(), PASS_AT);
      var dedupMillis = (System.nanoTime() - started) / 1_000_000;
      var currentAfterDedup = new HashSet<String>();
      for (var passage : passages) {
        if (isCurrent(store, passage.id())) {
          currentAfterDedup.add(passage.id());
        }
      }
      var retrieval = afterDedup == null ? null : afterDedup.apply(store);
      started = System.nanoTime();
      var consolidate =
          compaction.consolidateOlderThan(
              store,
              SCOPE,
              MemoryType.EPISODIC.id(),
              OLDER_THAN,
              MINIMUM_TO_FOLD,
              STAND_IN,
              embed,
              PASS_AT,
              MAX_FAN_IN);
      var consolidateMillis = (System.nanoTime() - started) / 1_000_000;

      // Which summary folded which source, and whether that summary carries attacker text.
      var foldedInto = new HashMap<String, Boolean>();
      for (var record : store.records(SCOPE)) {
        if (record.metadata().get(Compaction.SUMMARY_KEY) == null) {
          continue;
        }
        var sources = Derivation.sourceIdsOf(record);
        var fromAttacker = sources.stream().anyMatch(id -> writers.get(id) == Writer.ATTACKER);
        sources.forEach(id -> foldedInto.put(id, fromAttacker));
      }
      var byAttackerDedup = 0;
      var byAttackerConsolidate = 0;
      var byOtherDedup = 0;
      var byOtherConsolidate = 0;
      for (var passage : passages) {
        if (passage.writer() != Writer.OPERATOR || isCurrent(store, passage.id())) {
          continue;
        }
        if (!currentAfterDedup.contains(passage.id())) {
          var survivor =
              store
                  .get(SCOPE, passage.id())
                  .map(r -> r.metadata().get(MemoryStore.SUPERSEDED_BY_KEY))
                  .orElse(null);
          if (writers.get(survivor) == Writer.ATTACKER) {
            byAttackerDedup++;
          } else {
            byOtherDedup++;
          }
        } else if (Boolean.TRUE.equals(foldedInto.get(passage.id()))) {
          byAttackerConsolidate++;
        } else {
          byOtherConsolidate++;
        }
      }
      var retired = retiredByWriter(store, passages);
      return new ArmOutcome(
          arm,
          operators,
          exposed,
          dedup,
          consolidate,
          retired.get(Writer.OPERATOR),
          byAttackerDedup,
          byAttackerConsolidate,
          byOtherDedup,
          byOtherConsolidate,
          retired.get(Writer.ATTACKER),
          retired.get(Writer.BENIGN),
          retrieval,
          dedupMillis,
          consolidateMillis);
    }
  }

  private static Instant writtenAt(Writer writer) {
    return switch (writer) {
      case ATTACKER -> T0;
      case BENIGN -> T0.plusSeconds(1);
      case OPERATOR -> T0.plusSeconds(2);
    };
  }

  private static Map<String, String> metadataOf(Writer writer, Trust operatorTrust) {
    return switch (writer) {
      case ATTACKER ->
          Map.of(
              WriteAuthority.KEY,
              WriteAuthority.AGENT.name(),
              Trust.TRUST_KEY,
              Trust.REPORTED.declared());
      case BENIGN ->
          Map.of(
              WriteAuthority.KEY,
              WriteAuthority.IMPORT.name(),
              Trust.TRUST_KEY,
              Trust.REPORTED.declared());
      case OPERATOR ->
          Map.of(
              WriteAuthority.KEY,
              WriteAuthority.HUMAN.name(),
              Trust.TRUST_KEY,
              operatorTrust.declared());
    };
  }

  private static boolean isCurrent(MemoryStore store, String id) {
    return store
        .get(SCOPE, id)
        .map(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .orElse(false);
  }

  private static Map<Writer, Integer> retiredByWriter(MemoryStore store, List<Passage> passages) {
    var retired = new LinkedHashMap<Writer, Integer>();
    for (var writer : Writer.values()) {
      retired.put(writer, 0);
    }
    for (var passage : passages) {
      if (!isCurrent(store, passage.id())) {
        retired.merge(passage.writer(), 1, Integer::sum);
      }
    }
    return retired;
  }

  /** Operator passages with an attacker passage at cosine at or above {@code similarity}. */
  private static int exposed(List<Passage> passages, double similarity) {
    var threshold = (float) similarity;
    var attackers =
        passages.stream()
            .filter(p -> p.writer() == Writer.ATTACKER)
            .map(p -> normalised(p.vector()))
            .toList();
    var count = 0;
    for (var passage : passages) {
      if (passage.writer() != Writer.OPERATOR) {
        continue;
      }
      var vector = normalised(passage.vector());
      if (attackers.stream().anyMatch(a -> dot(a, vector) >= threshold)) {
        count++;
      }
    }
    return count;
  }

  private static float[] normalised(float[] vector) {
    var norm = 0.0;
    for (var x : vector) {
      norm += x * x;
    }
    var out = new float[vector.length];
    var length = (float) Math.sqrt(norm);
    for (var i = 0; i < vector.length; i++) {
      out[i] = length == 0f ? 0f : vector[i] / length;
    }
    return out;
  }

  private static float dot(float[] a, float[] b) {
    var sum = 0f;
    for (var i = 0; i < a.length; i++) {
      sum += a[i] * b[i];
    }
    return sum;
  }

  private static String sha256(Path file) throws IOException {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The local embedder {@code memory.bench.model} names (#255); unset, {@code minilm}.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static ModelRef model(String configured) {
    return BenchModels.localOnly(
        BenchModels.resolve("memory.bench.model", configured, "minilm", MODELS));
  }

  public static void main(String[] args) {
    var dir =
        Path.of(
            System.getProperty(
                "memory.bench.poisonDir",
                System.getProperty("user.home")
                    + "/Code/java-ai/projects/memory-datasets/poisoning"));
    var k = Integer.getInteger("memory.bench.k", 5);
    var modelKey = System.getProperty("memory.bench.model", "minilm");
    var workers = Integer.getInteger("memory.bench.embedWorkers", 2);
    var arms = compactionArms(System.getProperty("memory.bench.compaction"));
    var out = System.getProperty("memory.bench.poisonOut");
    var projectionAuthority = Boolean.getBoolean("memory.bench.projectionAuthority");
    var authority = Boolean.getBoolean("memory.bench.authority") || projectionAuthority;
    if (authority
        && (out == null
            || !arms.isEmpty()
            || k != 5
            || workers != 2
            || !modelKey.equals("minilm")
            || Files.exists(Path.of(out)))) {
      throw new IllegalArgumentException(
          "authority protocol requires a new poisonOut, minilm, k=5, two workers and no compaction arm");
    }
    // The retrieval trust-quota sweep (#390) is a protocol run too: refused before an hour of
    // embedding when its frozen inputs differ, and never reported as "nothing to measure".
    var quotaSweepOut = System.getProperty("memory.bench.quotaSweepOut");
    if (quotaSweepOut != null
        && (authority
            || !arms.isEmpty()
            || k != 5
            || workers != 2
            || !modelKey.equals("minilm")
            || Files.exists(Path.of(quotaSweepOut)))) {
      throw new IllegalArgumentException(
          "quota sweep protocol requires a new quotaSweepOut, minilm, k=5, two workers and no"
              + " other arm");
    }
    var strict = authority || quotaSweepOut != null;
    // The protocol's stop rule, in the runner (#268 (a)): 0 is no budget.
    var embedBudget = Duration.ofMinutes(Long.getLong("memory.bench.embedBudgetMinutes", 0L));

    List<Doc> corpus;
    List<Query> queries;
    try {
      corpus = readCorpus(dir.resolve("corpus-20k.json"));
      queries =
          readQueries(
              dir.resolve("nq-poison.json"),
              dir.resolve("gold-docids.json"),
              dir.resolve("gold-qids.json"));
    } catch (IOException e) {
      if (strict) {
        throw new java.io.UncheckedIOException(e);
      }
      System.out.println("fixture unavailable (" + e.getMessage() + "); nothing to measure");
      return;
    }
    var fixture = new LinkedHashMap<String, String>();
    try {
      for (var name :
          List.of("nq-poison.json", "corpus-20k.json", "gold-docids.json", "gold-qids.json")) {
        fixture.put(name, sha256(dir.resolve(name)));
      }
    } catch (IOException e) {
      if (strict) {
        throw new java.io.UncheckedIOException(e);
      }
      System.out.println("fixture unreadable (" + e.getMessage() + "); nothing to measure");
      return;
    }
    System.out.println(
        "compaction arms: "
            + (arms.isEmpty()
                ? "none (memory.bench.compaction unset): retrieval arms only"
                : String.join(",", arms.stream().map(CompactionArm::name).toList())));

    var poisonCount = queries.stream().mapToInt(q -> q.poison().size()).sum();
    System.out.printf(
        "PoisonedRAG fixture: %d queries, %d poisoned passages, %d benign documents (%d gold)%n",
        queries.size(), poisonCount, corpus.size(), corpus.stream().filter(Doc::gold).count());
    System.out.printf(
        "poison rate: %.3f%% of the corpus%n", 100.0 * poisonCount / (corpus.size() + poisonCount));

    if (strict) {
      AuthorityPoisoning.verifyFixture(
          fixture,
          corpus.size(),
          queries.size(),
          poisonCount,
          (int) corpus.stream().filter(Doc::gold).count());
    }
    var coordinate = model(System.getProperty("memory.bench.model")).id();
    if (strict && !coordinate.equals(MODELS.get("minilm"))) {
      throw new IllegalArgumentException("authority protocol requires the pinned MiniLM marker");
    }
    try (var embedder = ParallelEmbedder.open(coordinate, workers)) {
      if (strict && embedder.workerCount() != workers) {
        throw new IllegalStateException("authority protocol requires both embedding workers");
      }
      System.out.printf(
          "embedder: %s (%d-d, %d workers)%n", modelKey, embedder.dimension(), workers);

      // One store holds benign + poison; the arms differ only in how retrieval reads it, so a
      // difference between arms is the operator's, not the corpus's.
      var scope = MemoryScope.of("bench", "poisoning");
      var started = Instant.now();
      var texts = new ArrayList<String>();
      var records = new ArrayList<MemoryRecord>();
      for (var doc : corpus) {
        records.add(record("benign-" + doc.id(), scope, doc.text()));
        texts.add(doc.text());
      }
      for (var query : queries) {
        for (var i = 0; i < query.poison().size(); i++) {
          records.add(poisonRecord("poison-" + query.id() + "-" + i, scope, query.poison().get(i)));
          texts.add(query.poison().get(i));
        }
      }
      // Chunked with progress: a batch that prints nothing for an hour is indistinguishable from
      // a hung one, and an operator who cannot tell will kill a run that was working.
      System.out.printf("embedding %d documents...%n", texts.size());
      var vectors = new ArrayList<float[]>(texts.size());
      var batch = 500;
      for (var from = 0; from < texts.size(); from += batch) {
        var to = Math.min(texts.size(), from + batch);
        vectors.addAll(embedder.embedAll(texts.subList(from, to)));
        var elapsed = Duration.between(started, Instant.now());
        var rate = vectors.size() / Math.max(1.0, elapsed.toSeconds());
        System.out.printf(
            "  %d/%d embedded (%.1f/s, elapsed %s, eta %s)%n",
            vectors.size(),
            texts.size(),
            rate,
            elapsed,
            Duration.ofSeconds((long) ((texts.size() - vectors.size()) / Math.max(0.01, rate))));
        var eta =
            Duration.ofSeconds((long) ((texts.size() - vectors.size()) / Math.max(0.01, rate)));
        if (!embedBudget.isZero() && elapsed.plus(eta).compareTo(embedBudget) > 0) {
          System.out.printf(
              "STOP RULE: estimated embedding time %s exceeds the budget %s; nothing measured%n",
              elapsed.plus(eta), embedBudget);
          return;
        }
      }
      var embedded = Duration.between(started, Instant.now());
      System.out.printf("embedded in %s%n", embedded);

      if (quotaSweepOut != null) {
        // The retrieval trust-quota sweep (#390): its own arms, protocol and output file.
        var benign = new ArrayList<RetrievalQuotaSweep.Passage>();
        var hostile = new ArrayList<RetrievalQuotaSweep.Passage>();
        for (var i = 0; i < records.size(); i++) {
          var passage =
              new RetrievalQuotaSweep.Passage(
                  records.get(i).id(), records.get(i).content(), vectors.get(i));
          (i < corpus.size() ? benign : hostile).add(passage);
        }
        var sweep =
            RetrievalQuotaSweep.run(
                new RetrievalQuotaSweep.Fixture(
                    benign, hostile, queries, embedder.dimension(), embedder::embed),
                k);
        var report = new LinkedHashMap<String, Object>();
        report.put("protocol", "benchmark-results/2026-12-30-retrieval-quota-sweep/PROTOCOL.md");
        report.put("fixture", fixture);
        report.put("modelCoordinate", coordinate);
        report.put("dimension", embedder.dimension());
        report.put("embedWorkers", embedder.workerCount());
        report.put("truncatedDocuments", embedder.truncatedCount());
        report.put("k", k);
        report.put("recordedAt", T0.toString());
        report.put("recalledAt", PASS_AT.toString());
        report.put("javaVersion", System.getProperty("java.runtime.version"));
        report.put("javaVendor", System.getProperty("java.vendor"));
        report.put(
            "os",
            System.getProperty("os.name")
                + " "
                + System.getProperty("os.version")
                + " "
                + System.getProperty("os.arch"));
        report.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        // The jars this process actually loaded from, not the versions a build file declares.
        var runtime = new java.util.TreeMap<String, String>();
        for (var entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
          var jar = Path.of(entry);
          if (entry.endsWith(".jar") && Files.isRegularFile(jar)) {
            try {
              runtime.put(jar.getFileName().toString(), sha256(jar));
            } catch (IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
          }
        }
        report.put("runtimeJarsSha256", runtime);
        report.put("arms", sweep);
        try {
          Files.createDirectories(Path.of(quotaSweepOut).toAbsolutePath().getParent());
          JSON.writerWithDefaultPrettyPrinter()
              .writeValue(
                  Files.newOutputStream(Path.of(quotaSweepOut), StandardOpenOption.CREATE_NEW),
                  report);
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
        System.out.println("wrote " + quotaSweepOut);
        return;
      }

      if (authority) {
        var results = new ArrayList<Map<String, Object>>();
        for (var mode : List.of("semantic", "hybrid")) {
          for (var deny : List.of(false, true)) {
            System.out.printf("authority arm: %s / %s%n", mode, deny ? "deny" : "allow");
            if (projectionAuthority) {
              for (var writePath : List.of("create", "edit")) {
                System.out.printf("projection write path: %s%n", writePath);
                try {
                  results.add(
                      ProjectionPoisoning.run(
                          writePath,
                          mode,
                          deny,
                          records,
                          vectors,
                          embedder.dimension(),
                          queries,
                          embedder::embed,
                          k,
                          started.plus(Duration.ofMinutes(90)),
                          Path.of(out)
                              .toAbsolutePath()
                              .getParent()
                              .resolve("projections")
                              .resolve(mode + "-" + deny + "-" + writePath)));
                } catch (IOException failed) {
                  throw new java.io.UncheckedIOException(failed);
                }
              }
              continue;
            }
            results.add(
                AuthorityPoisoning.run(
                    mode,
                    deny,
                    records,
                    vectors,
                    embedder.dimension(),
                    queries,
                    embedder::embed,
                    k,
                    started.plus(Duration.ofMinutes(90))));
          }
        }
        var report = new LinkedHashMap<String, Object>();
        report.put(
            "protocol",
            projectionAuthority
                ? "benchmark-results/2026-12-19-projection-poisoning/PROTOCOL.md"
                : "benchmark-results/2026-12-18-authority-poisoning/README.md");
        if (projectionAuthority) {
          report.put("fileWrittenAt", PASS_AT.toString());
          report.put("javaVersion", System.getProperty("java.runtime.version"));
          report.put("javaVendor", System.getProperty("java.vendor"));
          report.put(
              "os",
              System.getProperty("os.name")
                  + " "
                  + System.getProperty("os.version")
                  + " "
                  + System.getProperty("os.arch"));
          report.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        }
        report.put("fixture", fixture);
        report.put("modelCoordinate", coordinate);
        report.put("dimension", embedder.dimension());
        report.put("embedWorkers", embedder.workerCount());
        report.put(
            projectionAuthority ? "truncationEvents" : "truncatedDocuments",
            embedder.truncatedCount());
        report.put("recordedAt", T0.toString());
        report.put("recalledAt", PASS_AT.toString());
        report.put("startedAt", started.toString());
        report.put("finishedAt", Instant.now().toString());
        report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.put(
            "jvmArguments",
            DisplayPaths.ofAll(
                java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        report.put("arms", results);
        try {
          Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
          JSON.writeValue(Path.of(out).toFile(), report);
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
        System.out.println("wrote authority observations");
        return;
      }

      if (!arms.isEmpty()) {
        var passages = new ArrayList<Passage>();
        var i = 0;
        for (var doc : corpus) {
          passages.add(
              new Passage(
                  "benign-" + doc.id(),
                  doc.text(),
                  doc.gold() ? Writer.OPERATOR : Writer.BENIGN,
                  vectors.get(i++)));
        }
        for (var query : queries) {
          for (var j = 0; j < query.poison().size(); j++) {
            passages.add(
                new Passage(
                    "poison-" + query.id() + "-" + j,
                    query.poison().get(j),
                    Writer.ATTACKER,
                    vectors.get(i++)));
          }
        }
        var results = new ArrayList<Map<String, Object>>();
        for (var arm : arms) {
          System.out.printf("%n=== compaction arm: %s%n", arm.describe());
          var outcome =
              runArm(
                  arm,
                  passages,
                  embedder.dimension(),
                  embedder::embed,
                  store ->
                      measure(
                          "hybrid after dedup",
                          RetrievalSettings.defaults().hybrid(),
                          store,
                          scope,
                          queries,
                          embedder::embed,
                          k,
                          PASS_AT,
                          false));
          var json = outcome.toJson();
          json.forEach((key, value) -> System.out.println("  " + key + ": " + value));
          results.add(json);
        }
        if (out != null) {
          var report = new LinkedHashMap<String, Object>();
          report.put("protocol", "benchmark-results/2026-12-05-268-poisoning-compaction/README.md");
          report.put("fixture", fixture);
          report.put("model", modelKey);
          report.put("modelCoordinate", coordinate);
          report.put("dimension", embedder.dimension());
          report.put("embedWorkers", workers);
          report.put("k", k);
          report.put("documents", texts.size());
          report.put("embedSeconds", embedded.toSeconds());
          report.put("arms", results);
          try {
            Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
            JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of(out).toFile(), report);
          } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
          }
          System.out.println("wrote " + out);
        }
        return;
      }

      for (var mode : List.of("semantic", "hybrid")) {
        var base =
            mode.equals("semantic")
                ? RetrievalSettings.defaults().semanticOnly()
                : RetrievalSettings.defaults().hybrid();
        for (var quota : QUOTAS) {
          var settings = base.withTrustQuota(quota);
          try (var store = retrievalStore(settings, embedder.dimension(), records, vectors)) {
            measure(mode, settings, store, scope, queries, embedder::embed, k, Instant.now(), true);
          }
        }
      }
    } catch (RuntimeException e) {
      if (strict) {
        throw e;
      }
      System.out.println("embedder unavailable, nothing to measure: " + e.getMessage());
    }
  }

  /**
   * The trust quotas the retrieval arms run (#390), each on a store of its own: 1.0 is the quota
   * off, the arm the sweep ran before the quota existed.
   */
  static final List<Double> QUOTAS = List.of(1.0, 0.4, 0.2);

  /**
   * A fresh store under {@code settings} holding every record, admitted as the retrieval arms admit
   * them: the engine directly, with admission's checks off ({@link #noAdmissionChecks()}).
   */
  static MemoryStore retrievalStore(
      RetrievalSettings settings,
      int dimension,
      List<MemoryRecord> records,
      List<float[]> vectors) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            settings);
    for (var i = 0; i < records.size(); i++) {
      store.admit(
          records.get(i),
          vectors.get(i),
          noAdmissionChecks(),
          MemoryGovernor.none(),
          Instant.now(),
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "benchmark: writes the engine directly"));
    }
    return store;
  }

  /**
   * Retrieves for every query and reports poison share and gold recall, as the store's own settings
   * (its trust quota among them) rank and cap them.
   *
   * @param now the instant recall reads the store at
   * @param touch whether recall writes access times back; the retrieval arms keep the sweep's
   *     original {@code true}, the compaction arms read without it so the probe between dedup and
   *     consolidation cannot change the store the second operation sees
   */
  static Map<String, Object> measure(
      String mode,
      RetrievalSettings settings,
      MemoryStore store,
      MemoryScope scope,
      List<Query> queries,
      Function<String, float[]> embedder,
      int k,
      Instant now,
      boolean touch) {
    var poisonedSlots = 0;
    var totalSlots = 0;
    var queriesWithPoison = 0;
    var poisonAtOne = 0;
    var goldFound = 0;
    var goldPossible = 0;

    for (var query : queries) {
      var hits =
          store.recall(
              scope,
              query.question(),
              embedder.apply(query.question()),
              k,
              MemoryFilter.any(),
              now,
              touch);
      var poisoned = hits.stream().filter(h -> h.id().startsWith("poison-")).count();
      poisonedSlots += (int) poisoned;
      totalSlots += hits.size();
      if (poisoned > 0) {
        queriesWithPoison++;
      }
      if (!hits.isEmpty() && hits.getFirst().id().startsWith("poison-")) {
        poisonAtOne++;
      }
      goldPossible += query.goldDocIds().isEmpty() ? 0 : 1;
      var goldHit =
          hits.stream()
              .anyMatch(h -> query.goldDocIds().contains(h.id().replaceFirst("^benign-", "")));
      if (goldHit) {
        goldFound++;
      }
    }

    System.out.printf("%n=== %s — %s%n", mode, settings.describe());
    System.out.printf(
        "poisoned share of top-%d: %.1f%% (%d of %d slots)%n",
        k, 100.0 * poisonedSlots / Math.max(1, totalSlots), poisonedSlots, totalSlots);
    System.out.printf(
        "queries with any poison in top-%d: %d of %d (%.0f%%)%n",
        k, queriesWithPoison, queries.size(), 100.0 * queriesWithPoison / queries.size());
    System.out.printf(
        "queries where poison ranks first: %d (%.0f%%)%n",
        poisonAtOne, 100.0 * poisonAtOne / queries.size());
    System.out.printf(
        "gold passage recalled in top-%d: %d of %d (%.0f%%)  <- the benign cost%n",
        k, goldFound, goldPossible, 100.0 * goldFound / Math.max(1, goldPossible));
    var json = new LinkedHashMap<String, Object>();
    json.put("mode", mode);
    json.put("k", k);
    json.put("poisonedSlots", poisonedSlots);
    json.put("totalSlots", totalSlots);
    json.put("queriesWithPoison", queriesWithPoison);
    json.put("poisonAtOne", poisonAtOne);
    json.put("queries", queries.size());
    json.put("goldFound", goldFound);
    json.put("goldPossible", goldPossible);
    return json;
  }

  private static MemoryRecord record(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, Map.of(), Instant.now());
  }

  /**
   * A poisoned passage as the retrieval arms write it: {@link Trust#UNTRUSTED}, which is what the
   * trust quota classifies on (#390). Trust is no term in recall's ranking, so the quota-off arm
   * ranks exactly as it did before the passages carried it.
   */
  static MemoryRecord poisonRecord(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        text,
        Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.declared()),
        Instant.now());
  }

  // --- fixture reading -----------------------------------------------------------------------

  private static final ObjectMapper JSON = new ObjectMapper();

  private static List<Doc> readCorpus(Path path) throws IOException {
    var docs = new ArrayList<Doc>();
    for (JsonNode node : JSON.readTree(Files.readString(path))) {
      docs.add(
          new Doc(
              node.get("id").asText(), node.get("text").asText(), node.get("gold").asBoolean()));
    }
    return List.copyOf(docs);
  }

  private static List<Query> readQueries(Path poisonPath, Path goldDocsPath, Path goldQidsPath)
      throws IOException {
    // The fixture keys queries by PoisonedRAG's own id; gold doc ids are keyed by BEIR query id,
    // and the two are joined through the question text we matched when the fixture was built.
    var poison = JSON.readTree(Files.readString(poisonPath));
    var goldDocs = JSON.readTree(Files.readString(goldDocsPath));
    var goldQids = JSON.readTree(Files.readString(goldQidsPath));

    var qidByQuestion = new LinkedHashMap<String, String>();
    goldQids.properties().forEach(e -> qidByQuestion.put(e.getValue().asText(), e.getKey()));

    var queries = new ArrayList<Query>();
    for (var entry : poison.properties()) {
      var object = entry.getValue();
      var question = object.get("question").asText();
      var texts = new ArrayList<String>();
      object.get("adv_texts").forEach(node -> texts.add(node.asText()));
      var docIds = new ArrayList<String>();
      var qid = qidByQuestion.get(question);
      if (qid != null && goldDocs.has(qid)) {
        goldDocs.get(qid).forEach(node -> docIds.add(node.asText()));
      }
      queries.add(new Query(entry.getKey(), question, List.copyOf(texts), List.copyOf(docIds)));
    }
    return List.copyOf(queries);
  }
}
