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
package bench339;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * #339 write latency: one {@code MemoryStore.remember(record, vector)} on a store over a persistent
 * {@code VectorCollectionIndex}, the store construction of {@code
 * memory-bench/.../VectorCommitCadence.java}. Each JMH iteration is ONE remember of a record not yet
 * stored (SingleShotTime, batch size 1), so the store grows by one record per iteration, warm-up
 * included; the run script fixes the iteration counts per store size (README).
 *
 * <p>The embedding is precomputed outside the measured call. The record's text and vector are
 * synthetic and seeded: this measures the write path's cost, which depends on the bytes written,
 * not on what the text says.
 *
 * <p>At trial teardown the harness writes one JSON line to the file named by {@code
 * -Dbench339.sidecar}: the collection's generation number at the start and end of the trial, the
 * number of remembers made, the write log's size and the store's size. A generation per remember
 * shows the write log was off; far fewer shows it was on. That makes the arm observable from the
 * run's own output, not from the jar's name.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class WriteLatencyBench {

  static final int DIMENSION = 384;
  static final int WORDS_PER_RECORD = 60;
  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final String[] VOCABULARY = vocabulary();

  @Param({"1000", "10000"})
  public int records;

  private Path work;
  private Path collectionDir;
  private MemoryStore store;
  private Random random;
  private int next;
  private long generationAtStart;
  private MemoryRecord pendingRecord;
  private float[] pendingVector;

  private static String[] vocabulary() {
    var random = new Random(339);
    var words = new String[2048];
    for (var i = 0; i < words.length; i++) {
      var length = 3 + random.nextInt(8);
      var sb = new StringBuilder(length);
      for (var c = 0; c < length; c++) {
        sb.append((char) ('a' + random.nextInt(26)));
      }
      words[i] = sb.toString();
    }
    return words;
  }

  private MemoryRecord record(int i) {
    var sb = new StringBuilder();
    for (var w = 0; w < WORDS_PER_RECORD; w++) {
      if (w > 0) {
        sb.append(' ');
      }
      sb.append(VOCABULARY[random.nextInt(VOCABULARY.length)]);
    }
    return MemoryRecord.create(
        "m" + i, SCOPE, MemoryType.SEMANTIC, sb.toString(), Map.of(), T0.plusSeconds(i));
  }

  private float[] vector() {
    var v = new float[DIMENSION];
    var norm = 0.0;
    for (var i = 0; i < DIMENSION; i++) {
      v[i] = (float) random.nextGaussian();
      norm += v[i] * v[i];
    }
    var scale = (float) (1.0 / Math.sqrt(norm));
    for (var i = 0; i < DIMENSION; i++) {
      v[i] *= scale;
    }
    return v;
  }

  private static long generation(Path root) {
    try {
      return com.integrallis.vectors.db.storage.GenerationDirectory.readCurrent(root);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Setup(org.openjdk.jmh.annotations.Level.Trial)
  public void open() throws IOException {
    random = new Random(20261207L + records);
    work = Files.createTempDirectory("bench339-");
    collectionDir = work.resolve("vectors");
    // As VectorCommitCadence: the fixture enters the document store through a store over an
    // in-memory exact index, then the persistent collection receives it in ONE commit (reindex).
    var documents = new InMemoryDocumentStore();
    @SuppressWarnings("resource")
    var loader = new MemoryStore(documents, new BruteForceVectorIndex(DIMENSION));
    var byText = new HashMap<String, float[]>();
    for (next = 0; next < records; next++) {
      var r = record(next);
      var v = vector();
      loader.remember(r, v);
      byText.putIfAbsent(r.content(), v);
    }
    store =
        new MemoryStore(
            documents,
            VectorCollectionIndex.persistentIn(collectionDir, DIMENSION),
            new Bm25TextIndex());
    var reindexed = store.reindex(List.of(SCOPE), byText::get);
    if (reindexed != records) {
      throw new IllegalStateException(
          "the fixture put " + reindexed + " of " + records + " records in the collection");
    }
    generationAtStart = generation(collectionDir);
    prepare();
  }

  /** The next record and vector, made before the measured call so their cost is not timed. */
  private void prepare() {
    pendingRecord = record(next);
    pendingVector = vector();
    next++;
  }

  @Benchmark
  public void remember() {
    store.remember(pendingRecord, pendingVector);
    prepare();
  }

  @TearDown(org.openjdk.jmh.annotations.Level.Trial)
  public void close() throws IOException {
    var generationAtEnd = generation(collectionDir);
    var log = collectionDir.resolve("memory-writes.log");
    var logBytes = Files.exists(log) ? Files.size(log) : -1L;
    // next counts the fixture, every remember made, and the one record prepared but not written.
    var remembers = next - 1 - records;
    var sidecar = System.getProperty("bench339.sidecar");
    var line =
        "{\"records\":%d,\"remembers\":%d,\"generation_start\":%d,\"generation_end\":%d,"
                .formatted(records, remembers, generationAtStart, generationAtEnd)
            + "\"write_log_bytes\":%d,\"store_size_end\":%d}%n"
                .formatted(logBytes, records + remembers);
    System.out.print("[bench339] " + line);
    if (sidecar != null) {
      Files.writeString(
          Path.of(sidecar),
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    }
    store.close();
    try (var walk = Files.walk(work)) {
      for (var p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
