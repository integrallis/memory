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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.bench.dataset.DatasetSource;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

/**
 * #339: how many vector generations, and how many bytes, each memory operation costs on the
 * persistent vectors route, and whether a change to the commit cadence changes any ranking.
 * Protocol: {@code benchmark-results/2026-11-09-vector-commit-cadence/README.md}; the bytes grown
 * per operation and the raw-byte text scan are #330/#339's, {@code
 * benchmark-results/2026-12-05-330-339-vector-store-parity/README.md}.
 *
 * <p>One store per run: a {@link MemoryStore} over a persistent {@link VectorCollectionIndex}, a
 * {@link Bm25TextIndex} and an in-memory document store, which is the server's default composition
 * with the document log taken out so only the vector collection is on disk. The fixture's records
 * enter in a single commit (through {@link MemoryStore#reindex}), so the run starts from one
 * generation. Then a seeded sequence of {@code ops} operations runs, each a {@code remember} of a
 * record not yet stored or a hybrid {@code recall} (which touches what it returns). After every
 * operation the collection directory is measured: generation directories on disk, the highest
 * generation number, bytes on disk, and the bytes of every generation the operation created.
 *
 * <p>Every recall's ranked ids are written to {@code rankings.tsv}. Two arms over the same
 * configuration must produce byte-identical files, or the cadence change altered a result.
 *
 * <p>Vectors come from the embedding cache, filled by the embedder on a miss, exactly as {@link
 * DatasetSweep} does. Timings are written for a smoke check only; they are not results.
 */
public final class VectorCommitCadence {

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "cadence");

  private VectorCommitCadence() {}

  /** One stored unit: a dataset document under a key unique across queries. */
  record Doc(String key, String text, Instant at) {}

  /** What the collection directory holds at one instant. */
  record DiskState(
      int generationDirs,
      long maxGeneration,
      long bytes,
      Map<Long, Long> sizes,
      Map<String, Long> entries) {}

  /**
   * What a raw-byte scan of the collection directory found (#330): of {@code sampled} stored texts
   * at least {@code minBytes} long in UTF-8, {@code found} appear verbatim in some file.
   */
  record TextScan(int sampled, int found, int minBytes) {}

  public static void main(String[] args) throws IOException {
    var datasetKey = System.getProperty("memory.bench.dataset", "hotpotqa");
    var records = Integer.getInteger("memory.bench.cadence.records", 1000);
    var ops = Integer.getInteger("memory.bench.cadence.ops", 200);
    var mix = System.getProperty("memory.bench.cadence.mix", "write");
    var seed = Long.getLong("memory.bench.cadence.seed", 1L);
    var k = Integer.getInteger("memory.bench.cadence.k", 10);
    var settleMillis = Long.getLong("memory.bench.cadence.settleMillis", 3000L);
    var out = Path.of(requireProperty("memory.bench.cadence.out")).toAbsolutePath();
    var work = Path.of(requireProperty("memory.bench.cadence.work")).toAbsolutePath();
    var arm = System.getProperty("memory.bench.cadence.arm", "unnamed");
    var writeShare =
        switch (mix) {
          case "write" -> 0.9;
          case "recall" -> 0.1;
          default -> throw new IllegalArgumentException("mix must be write or recall: " + mix);
        };

    // The operation sequence is drawn first: it fixes how many fresh records the writes need.
    var random = new Random(seed);
    var kinds = new ArrayList<String>(ops);
    for (var i = 0; i < ops; i++) {
      kinds.add(random.nextDouble() < writeShare ? "write" : "recall");
    }
    var writes = (int) kinds.stream().filter("write"::equals).count();
    var needed = records + writes;

    // Questions are read until they supply enough documents; a LongMemEval question carries ~500
    // turns, a HotpotQA question ten paragraphs.
    var perQuestion = datasetKey.startsWith("longmemeval") ? 400 : 9;
    var limit = needed / perQuestion + 2;
    var evalSet = DatasetSweep.load(datasetKey, DatasetSource.named(datasetKey).resolve(), limit);
    var docs = new ArrayList<Doc>(needed);
    var queries = new ArrayList<EvalSet.Query>();
    for (var query : evalSet.queries()) {
      if (docs.size() >= needed) {
        break;
      }
      queries.add(query);
      for (var entry : query.documents().entrySet()) {
        if (docs.size() >= needed) {
          break;
        }
        docs.add(
            new Doc(
                query.id() + '/' + entry.getKey(), entry.getValue(), query.timeOf(entry.getKey())));
      }
    }
    if (docs.size() < needed) {
      throw new IllegalStateException(
          datasetKey
              + " supplies "
              + docs.size()
              + " documents from "
              + evalSet.queries().size()
              + " questions; this run needs "
              + needed
              + " ("
              + records
              + " stored + "
              + writes
              + " written)");
    }

    var model = DatasetSweep.model(System.getProperty("memory.bench.model"));
    var modelCoordinate = BenchModels.key(model);
    var workers =
        Integer.getInteger(
            "memory.bench.embedWorkers",
            Math.max(1, Runtime.getRuntime().availableProcessors() / 3));
    try (var embedder = ParallelEmbedder.open(model.id(), workers)) {
      var dimension = embedder.dimension();
      var texts = new ArrayList<String>(docs.size() + queries.size());
      docs.forEach(doc -> texts.add(doc.text()));
      queries.forEach(query -> texts.add(query.text()));
      var cache = EmbeddingCache.open(modelCoordinate, dimension);
      var vectors = cache.embedAll(texts, embedder);
      var docVectors = new LinkedHashMap<String, float[]>();
      for (var i = 0; i < docs.size(); i++) {
        docVectors.put(docs.get(i).key(), vectors.get(i));
      }
      var queryVectors = new ArrayList<float[]>();
      for (var i = 0; i < queries.size(); i++) {
        queryVectors.add(vectors.get(docs.size() + i));
      }

      var latest = docs.stream().map(Doc::at).max(Comparator.naturalOrder()).orElseThrow();
      var base = latest.plusSeconds(86_400);

      var collectionDir = work.resolve("vectors");
      if (Files.exists(work)) {
        deleteRecursively(work);
      }
      Files.createDirectories(work);
      Files.createDirectories(out);

      var documents = new InMemoryDocumentStore();
      // The fixture enters the document store through a store over an in-memory exact index, so
      // the persistent collection receives every fixture record in ONE commit (reindex below).
      // The loader is not closed: closing a MemoryStore closes its document store.
      @SuppressWarnings("resource")
      var loader = new MemoryStore(documents, new BruteForceVectorIndex(dimension));
      for (var i = 0; i < records; i++) {
        var doc = docs.get(i);
        loader.remember(record(doc), docVectors.get(doc.key()));
      }

      var opsCsv = out.resolve("ops.csv");
      var rankingsTsv = out.resolve("rankings.tsv");
      var summary = new LinkedHashMap<String, Object>();
      long[] generationsByKind = new long[2];
      long[] bytesByKind = new long[2];
      long[] countByKind = new long[2];
      long[] nanosByKind = new long[2];
      long[] grownByKind = new long[2];
      long peakBytes;
      DiskState fixture;
      DiskState lastOp;
      DiskState settled;
      DiskState closed;
      try (var store =
              new MemoryStore(
                  documents,
                  VectorCollectionIndex.persistentIn(collectionDir, dimension),
                  new Bm25TextIndex());
          BufferedWriter csv = Files.newBufferedWriter(opsCsv, StandardCharsets.UTF_8);
          BufferedWriter rankings = Files.newBufferedWriter(rankingsTsv, StandardCharsets.UTF_8)) {
        // Equal texts carry equal vectors, so the fixture's vectors are looked up by text.
        var byText = new java.util.HashMap<String, float[]>();
        for (var i = 0; i < records; i++) {
          byText.putIfAbsent(docs.get(i).text(), docVectors.get(docs.get(i).key()));
        }
        var reindexed = store.reindex(List.of(SCOPE), byText::get);
        if (reindexed != records) {
          throw new IllegalStateException(
              "the fixture put " + reindexed + " of " + records + " records in the collection");
        }
        fixture = measure(collectionDir);
        peakBytes = fixture.bytes();
        csv.write(
            "op,kind,generation_dirs,max_generation,generations_created,bytes_on_disk,"
                + "bytes_created,elapsed_ns,bytes_grown\n");
        csv.write(
            "fixture,fixture,%d,%d,0,%d,0,0,0\n"
                .formatted(fixture.generationDirs(), fixture.maxGeneration(), fixture.bytes()));
        var previous = fixture;
        var nextWrite = records;
        var nextQuery = 0;
        for (var i = 0; i < ops; i++) {
          var now = base.plusSeconds(i);
          var kind = kinds.get(i);
          long started;
          long elapsed;
          if ("write".equals(kind)) {
            var doc = docs.get(nextWrite++);
            var vector = docVectors.get(doc.key());
            var stored = record(doc);
            started = System.nanoTime();
            store.remember(stored, vector);
            elapsed = System.nanoTime() - started;
          } else {
            var q = nextQuery++ % queries.size();
            var query = queries.get(q);
            started = System.nanoTime();
            var recalled =
                store.recall(SCOPE, query.text(), queryVectors.get(q), k, MemoryFilter.any(), now);
            elapsed = System.nanoTime() - started;
            rankings.write(i + "\t" + query.id() + "\t");
            rankings.write(String.join(",", recalled.stream().map(MemoryRecord::id).toList()));
            rankings.write("\n");
          }
          var state = measure(collectionDir);
          var priorMax = previous.maxGeneration();
          var created = Math.max(0, state.maxGeneration() - priorMax);
          var createdBytes =
              state.sizes().entrySet().stream()
                  .filter(e -> e.getKey() > priorMax)
                  .mapToLong(Map.Entry::getValue)
                  .sum();
          var slot = "write".equals(kind) ? 0 : 1;
          var grown = bytesGrown(previous, state);
          grownByKind[slot] += grown;
          generationsByKind[slot] += created;
          bytesByKind[slot] += createdBytes;
          countByKind[slot]++;
          nanosByKind[slot] += elapsed;
          peakBytes = Math.max(peakBytes, state.bytes());
          csv.write(
              "%d,%s,%d,%d,%d,%d,%d,%d,%d\n"
                  .formatted(
                      i,
                      kind,
                      state.generationDirs(),
                      state.maxGeneration(),
                      created,
                      state.bytes(),
                      createdBytes,
                      elapsed,
                      grown));
          previous = state;
        }
        lastOp = previous;
        // Any background reclamation the build performs gets its chance before the store closes.
        sleep(settleMillis);
        settled = measure(collectionDir);
        csv.write(
            "settled,settled,%d,%d,0,%d,0,0,0\n"
                .formatted(settled.generationDirs(), settled.maxGeneration(), settled.bytes()));
      }
      closed = measure(collectionDir);
      var storedTexts =
          docs.subList(0, nextStored(records, kinds)).stream().map(Doc::text).toList();
      var scan = textScan(collectionDir, storedTexts, 40, 200);

      summary.put("arm", arm);
      summary.put("dataset", datasetKey);
      summary.put("datasetProvenance", evalSet.provenance());
      summary.put("model", modelCoordinate);
      summary.put("dimension", dimension);
      summary.put("records", records);
      summary.put("ops", ops);
      summary.put("mix", mix);
      summary.put("seed", seed);
      summary.put("k", k);
      summary.put("settleMillis", settleMillis);
      summary.put("questionsUsed", queries.size());
      summary.put("writes", countByKind[0]);
      summary.put("recalls", countByKind[1]);
      summary.put("generationsCreatedByWrites", generationsByKind[0]);
      summary.put("generationsCreatedByRecalls", generationsByKind[1]);
      summary.put("bytesCreatedByWrites", bytesByKind[0]);
      summary.put("bytesCreatedByRecalls", bytesByKind[1]);
      summary.put("fixtureBytes", fixture.bytes());
      summary.put("fixtureGenerationDirs", fixture.generationDirs());
      summary.put("peakBytes", peakBytes);
      summary.put("lastOpBytes", lastOp.bytes());
      summary.put("lastOpGenerationDirs", lastOp.generationDirs());
      summary.put("settledBytes", settled.bytes());
      summary.put("settledGenerationDirs", settled.generationDirs());
      summary.put("closedBytes", closed.bytes());
      summary.put("closedGenerationDirs", closed.generationDirs());
      summary.put("maxGeneration", closed.maxGeneration());
      summary.put("bytesGrownByWrites", grownByKind[0]);
      summary.put("bytesGrownByRecalls", grownByKind[1]);
      summary.put("textScanSampled", scan.sampled());
      summary.put("textScanFound", scan.found());
      summary.put("textScanMinBytes", scan.minBytes());
      summary.put("smokeWriteMeanMs", mean(nanosByKind[0], countByKind[0]));
      summary.put("smokeRecallMeanMs", mean(nanosByKind[1], countByKind[1]));
      summary.put("rankingsSha256", sha256(rankingsTsv));
      new ObjectMapper()
          .enable(SerializationFeature.INDENT_OUTPUT)
          .writeValue(out.resolve("run.json").toFile(), summary);
      System.out.println(
          "%s %s n=%d %s: generations %d (writes) + %d (recalls), settled %d dirs / %d bytes"
              .formatted(
                  arm,
                  datasetKey,
                  records,
                  mix,
                  generationsByKind[0],
                  generationsByKind[1],
                  settled.generationDirs(),
                  settled.bytes()));
      deleteRecursively(work);
    }
  }

  /** How many documents a run stores: the fixture plus one per write. */
  private static int nextStored(int records, List<String> kinds) {
    return records + (int) kinds.stream().filter("write"::equals).count();
  }

  private static MemoryRecord record(Doc doc) {
    return MemoryRecord.create(
        doc.key(), SCOPE, MemoryType.SEMANTIC, doc.text(), Map.of(), doc.at());
  }

  /** Generation directories, highest generation, bytes on disk and bytes per generation. */
  static DiskState measure(Path collectionDir) {
    var sizes = new LinkedHashMap<Long, Long>();
    var entrySizes = new LinkedHashMap<String, Long>();
    var numbers = new TreeSet<Long>();
    long total = 0;
    try (var entries = Files.list(collectionDir)) {
      for (var entry : entries.toList()) {
        var name = entry.getFileName().toString();
        long size = sizeOf(entry);
        total += size;
        entrySizes.put(name, size);
        if (name.startsWith("gen-") && Files.isDirectory(entry)) {
          var number = Long.parseLong(name.substring("gen-".length()));
          numbers.add(number);
          sizes.put(number, size);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + collectionDir, e);
    }
    return new DiskState(
        numbers.size(), numbers.isEmpty() ? -1 : numbers.last(), total, sizes, entrySizes);
  }

  /**
   * Bytes the directory grew by between two states (#339): over every top-level entry, its size
   * increase, a new entry counting in full and a shrink counting nothing. Unlike the generations
   * created, this sees an append to a file that already existed (the write log). A lower bound on
   * bytes written: an entry rewritten in place at the same size counts 0.
   */
  static long bytesGrown(DiskState before, DiskState after) {
    long grown = 0;
    for (var entry : after.entries().entrySet()) {
      grown += Math.max(0, entry.getValue() - before.entries().getOrDefault(entry.getKey(), 0L));
    }
    return grown;
  }

  /**
   * Searches every file under {@code dir} for stored record texts as UTF-8 bytes (#330). The texts
   * of at least {@code minBytes} UTF-8 bytes are eligible, so a short common string cannot match by
   * accident; every n-th eligible text is sampled, at most {@code max}, in the order given.
   */
  static TextScan textScan(Path dir, List<String> texts, int minBytes, int max) throws IOException {
    var eligible =
        texts.stream().filter(t -> t.getBytes(StandardCharsets.UTF_8).length >= minBytes).toList();
    var step = Math.max(1, (eligible.size() + max - 1) / max);
    var sample = new ArrayList<String>();
    for (var i = 0; i < eligible.size() && sample.size() < max; i += step) {
      sample.add(eligible.get(i));
    }
    // Bytes read as ISO-8859-1 map one-to-one onto chars, so String.indexOf is a byte search.
    var haystacks = new ArrayList<String>();
    try (var walk = Files.walk(dir)) {
      for (var file : walk.filter(Files::isRegularFile).sorted().toList()) {
        haystacks.add(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
      }
    }
    var found = 0;
    for (var text : sample) {
      var needle = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
      if (haystacks.stream().anyMatch(h -> h.contains(needle))) {
        found++;
      }
    }
    return new TextScan(sample.size(), found, minBytes);
  }

  /**
   * Bytes under {@code path}. A directory deleted while it is walked (background reclamation)
   * counts what was read before it went.
   */
  private static long sizeOf(Path path) {
    if (!Files.isDirectory(path)) {
      try {
        return Files.size(path);
      } catch (IOException e) {
        return 0;
      }
    }
    long total = 0;
    try (var walk = Files.walk(path)) {
      for (var p : walk.toList()) {
        try {
          if (Files.isRegularFile(p)) {
            total += Files.size(p);
          }
        } catch (IOException e) {
          // reclaimed between listing and sizing
        }
      }
    } catch (IOException | UncheckedIOException e) {
      // reclaimed while walking
    }
    return total;
  }

  private static double mean(long nanos, long count) {
    return count == 0 ? 0.0 : nanos / 1e6 / count;
  }

  private static String requireProperty(String name) {
    var value = System.getProperty(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("set -D" + name);
    }
    return value;
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while settling", e);
    }
  }

  private static String sha256(Path file) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
