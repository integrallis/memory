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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #339 on the vector index the server opens: {@link MemoryServerConfig#vectorsIndex} over a data
 * directory, the persistent vectors collection, under a {@link MemoryStore}.
 *
 * <p>Every commit with staged work writes a whole new generation of the collection, and on main
 * every touching recall had staged work: the touch re-published each returned record, unchanged, to
 * the vector index. A recall now writes no generation. A write writes none either (#339): it is
 * appended to the index's write log and synced before it returns, so it is as durable as a
 * generation was, and the log is folded into a generation once it reaches a quarter of the
 * generation's size. And a collection whose retained generations are all damaged is discarded and
 * rebuilt from the document store rather than opening silently empty.
 */
class VectorCommitCadenceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** Two-dimensional, declaring no identity: the server opens such a collection by dimension. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, text.length()};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  private static long newestGeneration(Path root) {
    try (var entries = Files.list(root)) {
      return entries
          .map(p -> p.getFileName().toString())
          .filter(name -> name.startsWith("gen-"))
          .mapToLong(name -> Long.parseLong(name.substring("gen-".length())))
          .max()
          .orElse(-1L);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static long generationCount(Path root) {
    try (var entries = Files.list(root)) {
      return entries.filter(p -> p.getFileName().toString().startsWith("gen-")).count();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  @Test
  @DisplayName("a touching recall writes no vector generation; a write appends to the log, durably")
  void recallWritesNoGeneration(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false),
            new Bm25TextIndex())) {
      store.remember(record("a", "jordan lives in berlin"), new float[] {1, 0});
      store.remember(record("b", "jordan works at acme"), new float[] {0, 1});
      var afterWrites = newestGeneration(root);

      for (var i = 1; i <= 5; i++) {
        var now = T0.plusSeconds(i);
        assertThat(store.recall(SCOPE, new float[] {1, 0.1f}, 2, MemoryFilter.any(), now))
            .hasSize(2);
        assertThat(store.recall(SCOPE, "berlin", new float[] {1, 0}, 2, MemoryFilter.any(), now))
            .isNotEmpty();
      }
      assertThat(newestGeneration(root)).isEqualTo(afterWrites);
      // The touches were recorded where reads come from.
      assertThat(store.get(SCOPE, "a").orElseThrow().accessCount()).isEqualTo(10L);

      var logBefore = sizes(root).getOrDefault(root.resolve("memory-writes.log"), 0L);
      store.remember(record("c", "jordan has a dog"), new float[] {1, 1});
      // Appended to the write log, not a new generation (#339).
      assertThat(newestGeneration(root)).isEqualTo(afterWrites);
      assertThat(sizes(root).get(root.resolve("memory-writes.log"))).isGreaterThan(logBefore);
    }
    // Durable: a reopen holds it without a reindex.
    try (var reopened = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false)) {
      assertThat(reopened.contains(SCOPE, "c")).isTrue();
      assertThat(reopened.size()).isEqualTo(3);
    }
  }

  /** Every regular file under {@code root}, by path, with its size. */
  private static Map<Path, Long> sizes(Path root) {
    for (var attempt = 1; ; attempt++) {
      var out = new java.util.HashMap<Path, Long>();
      try (var walk = Files.walk(root)) {
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          out.put(file, Files.size(file));
        }
        return out;
      } catch (IOException | UncheckedIOException vanished) {
        if (attempt == 10) {
          throw new IllegalStateException(vanished);
        }
      }
    }
  }

  /** New files' sizes plus every file's growth: what a step wrote. */
  private static long written(Map<Path, Long> before, Map<Path, Long> after) {
    var bytes = 0L;
    for (var entry : after.entrySet()) {
      var previous = before.getOrDefault(entry.getKey(), 0L);
      bytes += Math.max(0L, entry.getValue() - previous);
    }
    return bytes;
  }

  /** Thirty-two dimensions, declaring no identity, counting its calls. */
  private static final class CountingEmbedder implements Embedder {
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public float[] embed(String text) {
      calls.incrementAndGet();
      var v = new float[32];
      var random = new java.util.Random(text.hashCode());
      for (var i = 0; i < v.length; i++) {
        v[i] = (float) random.nextGaussian();
      }
      return v;
    }

    @Override
    public int dimension() {
      return 32;
    }
  }

  @Test
  @DisplayName("#339: a remembered memory costs bytes in proportion to it, not to the store")
  void aWriteCostsBytesInProportionToTheRecord(@TempDir Path dir) throws IOException {
    var root = dir.resolve("vectors");
    var embedder = new CountingEmbedder();
    var seeded = 500;
    try (var index = MemoryServerConfig.vectorsIndex(embedder, 32, dir.toString(), false)) {
      for (var i = 0; i < seeded; i++) {
        index.upsert(record("seed-" + i, "seeded memory " + i), embedder.embed("seed " + i));
      }
      index.commit();
    }
    var newest = newestGeneration(root);
    Path generation;
    try (var entries = Files.list(root)) {
      generation =
          entries
              .filter(p -> p.getFileName().toString().startsWith("gen-"))
              .filter(
                  p ->
                      Long.parseLong(p.getFileName().toString().substring("gen-".length()))
                          == newest)
              .findFirst()
              .orElseThrow();
    }
    var recordBytes =
        (double) sizes(generation).values().stream().mapToLong(Long::longValue).sum() / seeded;

    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            MemoryServerConfig.vectorsIndex(embedder, 32, dir.toString(), false),
            new Bm25TextIndex())) {
      var total = 0L;
      for (var i = 0; i < 200; i++) {
        var before = sizes(root);
        var text = "jordan remembered thing number " + i;
        store.remember(record("w" + i, text), embedder.embed(text));
        total += written(before, sizes(root));
        assertThat((double) total / (i + 1))
            .as(
                "mean vector-index bytes per remember after %d (one record is %.0f bytes in a"
                    + " generation of %d)",
                i + 1, recordBytes, seeded + i)
            .isLessThanOrEqualTo(8 * recordBytes);
      }
      System.out.printf(
          "[#339] 200 remembers into %d records: %d vector-index bytes, mean %.0f; one record %.0f"
              + " bytes%n",
          seeded, total, total / 200.0, recordBytes);
    }
  }

  @Test
  @DisplayName("#199: reopening after writes embeds nothing; the reindex finds every vector")
  void reopeningAfterWritesEmbedsNothing(@TempDir Path dir) {
    var log = dir.resolve("memories.log");
    var embedder = new CountingEmbedder();
    var query = embedder.embed("jordan remembered thing number 7");
    List<MemoryRecord> before;
    try (var store =
        new MemoryStore(
            new FileDocumentStore(log),
            MemoryServerConfig.vectorsIndex(embedder, 32, dir.toString(), false),
            new Bm25TextIndex())) {
      for (var i = 0; i < 60; i++) {
        var text = "jordan remembered thing number " + i;
        store.remember(record("w" + i, text), embedder.embed(text));
      }
      before = store.recall(SCOPE, "thing number 7", query, 10, MemoryFilter.any(), T0, false);
    }
    var counting = new CountingEmbedder();
    try (var store =
        new MemoryStore(
            new FileDocumentStore(log),
            MemoryServerConfig.vectorsIndex(counting, 32, dir.toString(), false),
            new Bm25TextIndex())) {
      // What the server's boot does with a data directory.
      assertThat(store.reindex(store.segments(), counting::embed)).isZero();
      assertThat(counting.calls).hasValue(0);
      assertThat(store.recall(SCOPE, "thing number 7", query, 10, MemoryFilter.any(), T0, false))
          .extracting(MemoryRecord::id)
          .isEqualTo(before.stream().map(MemoryRecord::id).toList());
    }
  }

  @Test
  @DisplayName("damaged retained generations: discarded, rebuilt from the records, writes go on")
  void damagedGenerationsRebuildFromTheDocumentStore(@TempDir Path dir) throws Exception {
    var root = dir.resolve("vectors");
    var log = dir.resolve("memories.log");
    try (var store =
        new MemoryStore(
            new FileDocumentStore(log),
            MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false),
            new Bm25TextIndex())) {
      for (var i = 0; i < 6; i++) {
        store.remember(record("m" + i, "memory number " + i), EMBEDDER.embed("memory number " + i));
      }
    }
    // Closing after those writes pruned to the retained generations, the state the review
    // reproduced: gen-0
    // gone, so vectors' recovery has nothing to fail on and bootstraps an empty collection.
    try (var reopened = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false)) {
      assertThat(generationCount(root)).isLessThanOrEqualTo(2);
    }
    try (var generations = Files.list(root)) {
      for (var generation : generations.toList()) {
        if (generation.getFileName().toString().startsWith("gen-")) {
          Files.write(generation.resolve("manifest.bin"), new byte[64]);
        }
      }
    }

    var index = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dir.toString(), false);
    try (var store = new MemoryStore(new FileDocumentStore(log), index, new Bm25TextIndex())) {
      assertThat(index.diagnostics()).containsEntry("damageRecoveries", "1");
      assertThat(Path.of(index.diagnostics().get("damageReport"))).isRegularFile();
      // No discarded generation's text is left anywhere but the document store, which erasure
      // reaches (#339 review B2).
      try (var walk = Files.walk(dir)) {
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          if (!file.equals(log)) {
            assertThat(Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1))
                .as(file.toString())
                .doesNotContain("memory number");
          }
        }
      }
      // What the server's boot does (MemoryServerConfig: reindexAll when there is a data
      // directory): every record the document store holds goes back into the rebuilt index.
      assertThat(store.reindex(store.segments(), EMBEDDER::embed)).isEqualTo(6);
      assertThat(index.size()).isEqualTo(6);
      assertThat(store.recall(SCOPE, EMBEDDER.embed("memory number 3"), 6, MemoryFilter.any(), T0))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("m0", "m1", "m2", "m3", "m4", "m5");
      // Past every generation number the damaged collection used.
      for (var i = 0; i < 10; i++) {
        store.remember(record("n" + i, "later " + i), EMBEDDER.embed("later " + i));
      }
      assertThat(index.size()).isEqualTo(16);
    }
  }
}
