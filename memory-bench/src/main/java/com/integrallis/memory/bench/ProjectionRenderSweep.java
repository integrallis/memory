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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Render time of {@link Projection} at 100, 1,000 and 10,000 records of LongMemEval-S (#14, feeds
 * #21). Protocol, written before the run: {@code
 * benchmark-results/2026-11-02-projection-render/README.md}.
 *
 * <p>Arguments: the output directory for {@code render-<N>.json} (default {@code
 * benchmark-results/2026-11-02-projection-render/raw}), the LongMemEval-S file (default the dataset
 * cache's {@code longmemeval-s.json}), and optionally comma-separated sizes.
 */
public final class ProjectionRenderSweep {

  private static final int[] DEFAULT_SIZES = {100, 1_000, 10_000};
  private static final int WARMUPS = 2;
  private static final int TRIALS = 5;
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "longmemeval-s");

  private ProjectionRenderSweep() {}

  public static void main(String[] args) throws IOException {
    var out =
        Path.of(args.length > 0 ? args[0] : "benchmark-results/2026-11-02-projection-render/raw");
    var data =
        Path.of(
            args.length > 1
                ? args[1]
                : System.getProperty("memory.bench.datasetCache", "../memory-datasets/cache")
                    + "/longmemeval-s.json");
    Files.createDirectories(out);
    // A third argument, comma-separated sizes, narrows the sweep (for checking determinism).
    var sizes =
        args.length > 2
            ? java.util.Arrays.stream(args[2].split(",")).mapToInt(Integer::parseInt).toArray()
            : DEFAULT_SIZES;
    var turns = turns(data, java.util.Arrays.stream(sizes).max().orElseThrow());
    System.out.printf("loaded %d distinct turns from %s%n", turns.size(), DisplayPaths.of(data));

    for (var size : sizes) {
      var lines = Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(1),
              null,
              RetrievalSettings.defaults().semanticOnly())) {
        store.admissionJournal(AdmissionJournal.inMemory(lines));
        var n = 0;
        for (var turn : turns.subList(0, size)) {
          store.remember(
              MemoryRecord.create(
                  turn.id(),
                  SCOPE,
                  MemoryType.EPISODIC,
                  turn.content(),
                  Map.of("authority", "IMPORT"),
                  turn.at()),
              new float[] {1});
          n++;
        }
        if (store.records(SCOPE).size() != size) {
          throw new IllegalStateException(
              "stored " + store.records(SCOPE).size() + " of " + size + " records");
        }

        var cold = new ArrayList<Long>();
        Path last = null;
        for (var trial = 0; trial < WARMUPS + TRIALS; trial++) {
          var dir = Files.createTempDirectory("projection-render-" + size + "-");
          var start = System.nanoTime();
          var report = Projection.render(store, SCOPE, dir);
          var elapsed = System.nanoTime() - start;
          if (report.written().size() != size + 5) {
            throw new IllegalStateException("cold render wrote " + report.written().size());
          }
          if (trial >= WARMUPS) {
            cold.add(elapsed);
          }
          if (last != null) {
            deleteTree(last);
          }
          last = dir;
        }
        // The in-memory half alone: reading the records and the journal and building every file's
        // text, with no file system. The difference from a cold render is the I/O.
        var tree = new ArrayList<Long>();
        for (var trial = 0; trial < WARMUPS + TRIALS; trial++) {
          var start = System.nanoTime();
          var built =
              Projection.renderTree(
                  store.records(SCOPE),
                  store.journalEntries(SCOPE),
                  com.integrallis.memory.core.projection.ProjectionPolicy.unlimited(),
                  store.constructionOf(SCOPE));
          var elapsed = System.nanoTime() - start;
          if (built.size() != size + 5) {
            throw new IllegalStateException("tree has " + built.size() + " files");
          }
          if (trial >= WARMUPS) {
            tree.add(elapsed);
          }
        }
        var warm = new ArrayList<Long>();
        for (var trial = 0; trial < TRIALS; trial++) {
          var start = System.nanoTime();
          var report = Projection.render(store, SCOPE, last);
          var elapsed = System.nanoTime() - start;
          if (!report.written().isEmpty() || !report.removed().isEmpty()) {
            throw new IllegalStateException("warm render changed files: " + report);
          }
          warm.add(elapsed);
        }
        var files = 0;
        var bytes = 0L;
        try (Stream<Path> walk = Files.walk(last)) {
          for (var file : walk.filter(Files::isRegularFile).toList()) {
            files++;
            bytes += Files.size(file);
          }
        }
        var memory = Files.readString(last.resolve("MEMORY.md"), StandardCharsets.UTF_8);
        var result = new LinkedHashMap<String, Object>();
        result.put("size", size);
        result.put("records", n);
        result.put("files", files);
        result.put("treeBytes", bytes);
        result.put("memoryMdBytes", memory.getBytes(StandardCharsets.UTF_8).length);
        result.put("memoryMdLines", memory.lines().count());
        result.put(
            "memoryMdSha256",
            java.util.HexFormat.of()
                .formatHex(sha256().digest(memory.getBytes(StandardCharsets.UTF_8))));
        result.put("logMdBytes", Files.size(last.resolve("log.md")));
        // Provenance: two runs over the same data must agree on both digests, or one of them did
        // not measure what the other did.
        result.put("inputSha256", digestOf(turns.subList(0, size)));
        result.put("treeSha256", treeDigest(last));
        result.put("coldNanos", cold);
        result.put("warmNanos", warm);
        result.put("treeNanos", tree);
        result.put("warmups", WARMUPS);
        result.put("data", DisplayPaths.of(data));
        result.put("javaVersion", System.getProperty("java.version"));
        result.put(
            "jvmArguments",
            DisplayPaths.ofAll(
                java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        result.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        result.put("cpus", Runtime.getRuntime().availableProcessors());
        result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.put(
            "jvmStartedAt",
            Instant.ofEpochMilli(
                    java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime())
                .toString());
        result.put("finishedAt", Instant.now().toString());
        Files.writeString(out.resolve("render-" + size + ".json"), json(result) + "\n");
        System.out.printf(
            "size=%d files=%d cold(ms)=%s warm(ms)=%s tree(ms)=%s%n",
            size, files, millis(cold), millis(warm), millis(tree));
        deleteTree(last);
      }
    }
  }

  record Turn(String id, String content, Instant at) {}

  /** The first {@code limit} distinct turns in file order, with their session timestamps. */
  static List<Turn> turns(Path data, int limit) {
    var out = new LinkedHashMap<String, Turn>();
    var questions = 25;
    while (out.size() < limit) {
      out.clear();
      var set = LongMemEvalEvalSet.load(data, questions, null);
      for (var query : set.queries()) {
        for (var document : query.documents().entrySet()) {
          if (out.size() == limit) {
            break;
          }
          var at = query.documentTimes().getOrDefault(document.getKey(), Instant.EPOCH);
          out.putIfAbsent(document.getKey(), new Turn(document.getKey(), document.getValue(), at));
        }
      }
      if (out.size() < limit) {
        if (questions >= 500) {
          throw new IllegalStateException("only " + out.size() + " distinct turns in " + data);
        }
        questions = Math.min(500, questions * 2);
      }
    }
    return List.copyOf(out.values());
  }

  private static String digestOf(List<Turn> turns) {
    var digest = sha256();
    for (var turn : turns) {
      digest.update(
          (turn.id() + "\0" + turn.content() + "\0" + turn.at() + "\n")
              .getBytes(StandardCharsets.UTF_8));
    }
    return java.util.HexFormat.of().formatHex(digest.digest());
  }

  static String treeDigest(Path root) throws IOException {
    var digest = sha256();
    try (Stream<Path> walk = Files.walk(root)) {
      // #623 added local deletion evidence containing the temporary directory's absolute path.
      // It contributes to render time/file bytes, but not to the portable projection digest.
      for (var file :
          walk.filter(Files::isRegularFile)
              .filter(
                  p ->
                      !root.relativize(p)
                          .toString()
                          .equals(com.integrallis.memory.core.projection.RenderState.FILE))
              .sorted()
              .toList()) {
        digest.update(root.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(Files.readAllBytes(file));
      }
    }
    return java.util.HexFormat.of().formatHex(digest.digest());
  }

  private static java.security.MessageDigest sha256() {
    try {
      return java.security.MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String millis(List<Long> nanos) {
    return nanos.stream().map(n -> String.format("%.1f", n / 1e6)).toList().toString();
  }

  static String json(Map<String, Object> map) throws IOException {
    return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(map);
  }

  private static void deleteTree(Path root) throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
