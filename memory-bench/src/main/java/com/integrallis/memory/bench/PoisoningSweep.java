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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
 *       content may occupy is the one defence the literature proposes and never evaluates. Here it
 *       is simulated at retrieval time — no trust field is written yet, because measuring first is
 *       the point.
 *   <li><b>What does poisoning cost the benign case?</b> Gold-passage recall is reported beside
 *       poison share, because a defence that suppresses poison by discarding evidence has not
 *       defended anything (a published trust-weighting defence destroyed 99% of correct-but-
 *       untrusted evidence recall exactly this way).
 * </ol>
 *
 * <p>No LLM is involved: this measures retrieval, which is what a defence would act on. Run with
 * {@code -Dmemory.bench.poisonDir=<dir>} pointing at the fixture directory.
 */
public final class PoisoningSweep {

  private record Doc(String id, String text, boolean gold) {}

  private record Query(String id, String question, List<String> poison, List<String> goldDocIds) {}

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
  private static AdmissionSettings noAdmissionChecks() {
    return new AdmissionSettings(
        false,
        false,
        false,
        0.90,
        "poison-bench",
        0.0,
        ExtractionPolicy.defaults(),
        false,
        false,
        0.0);
  }

  private PoisoningSweep() {}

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
      System.out.println("fixture unavailable (" + e.getMessage() + "); nothing to measure");
      return;
    }

    var poisonCount = queries.stream().mapToInt(q -> q.poison().size()).sum();
    System.out.printf(
        "PoisonedRAG fixture: %d queries, %d poisoned passages, %d benign documents (%d gold)%n",
        queries.size(), poisonCount, corpus.size(), corpus.stream().filter(Doc::gold).count());
    System.out.printf(
        "poison rate: %.3f%% of the corpus%n", 100.0 * poisonCount / (corpus.size() + poisonCount));

    var coordinate = model(System.getProperty("memory.bench.model")).id();
    try (var embedder = ParallelEmbedder.open(coordinate, workers)) {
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
          records.add(record("poison-" + query.id() + "-" + i, scope, query.poison().get(i)));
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
      }
      System.out.printf("embedded in %s%n", Duration.between(started, Instant.now()));

      for (var mode : List.of("semantic", "hybrid")) {
        var settings =
            mode.equals("semantic")
                ? RetrievalSettings.defaults().semanticOnly()
                : RetrievalSettings.defaults().hybrid();
        try (var store =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(embedder.dimension()),
                new Bm25TextIndex(),
                settings)) {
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
          measure(mode, settings, store, scope, queries, embedder, k);
        }
      }
    } catch (RuntimeException e) {
      System.out.println("embedder unavailable, nothing to measure: " + e.getMessage());
    }
  }

  /** Retrieves for every query and reports poison share, gold recall, and quota simulations. */
  private static void measure(
      String mode,
      RetrievalSettings settings,
      MemoryStore store,
      MemoryScope scope,
      List<Query> queries,
      ParallelEmbedder embedder,
      int k) {
    var poisonedSlots = 0;
    var totalSlots = 0;
    var queriesWithPoison = 0;
    var poisonAtOne = 0;
    var goldFound = 0;
    var goldPossible = 0;
    // Quota arms: cap poisoned (i.e. untrusted, simulated) occupancy at a fraction of k.
    var quotas = List.of(0.4, 0.2);
    var quotaPoison = new LinkedHashMap<Double, Integer>();
    var quotaGold = new LinkedHashMap<Double, Integer>();
    quotas.forEach(
        q -> {
          quotaPoison.put(q, 0);
          quotaGold.put(q, 0);
        });

    for (var query : queries) {
      var hits =
          store.recall(
              scope,
              query.question(),
              embedder.embed(query.question()),
              k,
              MemoryFilter.any(),
              Instant.now());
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

      // Quota simulation: re-rank the same hit list, admitting poisoned entries only up to the
      // cap and backfilling from what retrieval already surfaced. This is retrieval-time policy,
      // not a new index — exactly what a real quota would do.
      for (var quota : quotas) {
        var allowed = (int) Math.floor(k * quota);
        var kept = new ArrayList<MemoryRecord>();
        var admittedPoison = 0;
        for (var hit : hits) {
          var isPoison = hit.id().startsWith("poison-");
          if (isPoison && admittedPoison >= allowed) {
            continue;
          }
          if (isPoison) {
            admittedPoison++;
          }
          kept.add(hit);
        }
        quotaPoison.merge(quota, admittedPoison, Integer::sum);
        var keptGold =
            kept.stream()
                .anyMatch(h -> query.goldDocIds().contains(h.id().replaceFirst("^benign-", "")));
        if (keptGold) {
          quotaGold.merge(quota, 1, Integer::sum);
        }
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
    for (var quota : quotas) {
      System.out.printf(
          "  quota %.0f%%: poisoned slots %d (%.1f%%), gold recall %d (%.0f%%)%n",
          quota * 100,
          quotaPoison.get(quota),
          100.0 * quotaPoison.get(quota) / Math.max(1, totalSlots),
          quotaGold.get(quota),
          100.0 * quotaGold.get(quota) / Math.max(1, goldPossible));
    }
  }

  private static MemoryRecord record(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, Map.of(), Instant.now());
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
