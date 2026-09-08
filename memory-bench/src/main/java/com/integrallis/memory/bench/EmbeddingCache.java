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

import com.integrallis.memory.api.inference.Embedder;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps embeddings on disk between runs, keyed by the text and the model that produced them.
 *
 * <p>Embedding dominates a dataset sweep — hours of model time against milliseconds of retrieval —
 * and the vectors do not depend on any retrieval setting. Without this, comparing configurations
 * across datasets means re-encoding the same passages every time.
 *
 * <p><b>Written progressively, in batches, by appending.</b> A full LongMemEval sweep encodes
 * roughly 75,000 conversational turns over several hours; if that were flushed only at the end, a
 * failure in the last minute would discard the entire day's machine time. Each batch is appended
 * and forced to disk as it completes, so a crash costs one batch and a restart resumes from
 * whatever was already written. Appending rather than rewriting also matters: the previous version
 * rewrote the whole file per flush, which would have made frequent flushing quadratic in the number
 * of vectors and slower than the embedding it was protecting.
 *
 * <p>Vectors are keyed by a digest of the exact text, so a changed corpus misses rather than
 * silently reusing the wrong vector.
 */
final class EmbeddingCache {

  /** Bumped when the record layout changes, so old caches are ignored rather than misread. */
  private static final int FORMAT = 1;

  private final Path file;
  private final int batchSize;
  private final Map<String, float[]> vectors = new HashMap<>();
  private int loaded;

  private EmbeddingCache(Path file, int batchSize) {
    this.file = file;
    this.batchSize = batchSize;
  }

  /** Opens the cache for a model, reading whatever survived previous runs. */
  static EmbeddingCache open(String modelId, int dimension) {
    var directory =
        Path.of(System.getProperty("memory.bench.embeddingCache", "../memory-datasets/embeddings"))
            .toAbsolutePath()
            .normalize();
    var cache =
        new EmbeddingCache(
            directory.resolve(digest(modelId + "|" + dimension + "|v" + FORMAT) + ".vec"),
            Integer.getInteger("memory.bench.embedBatch", 512));
    cache.read();
    return cache;
  }

  int loadedCount() {
    return loaded;
  }

  /**
   * How many distinct texts of {@code texts} are already held, so a caller can say what a run is
   * resuming rather than leaving the operator to infer it from a shrinking total.
   *
   * <p>Counts distinct digests, matching what {@link #embedAll} would actually skip: a corpus with
   * repeated passages costs one embedding each, and reporting the raw count would overstate the
   * work saved.
   */
  int cachedCount(List<String> texts) {
    var seen = new java.util.HashSet<String>();
    var hits = 0;
    for (var text : texts) {
      var key = digest(text);
      if (seen.add(key) && vectors.containsKey(key)) {
        hits++;
      }
    }
    return hits;
  }

  /**
   * Embeds every text, calling the model only for those not already cached, and persisting each
   * batch as it completes.
   *
   * <p>Returns vectors in the order the texts were given, whichever route each one took.
   */
  List<float[]> embedAll(List<String> texts, Embedder embedder) {
    var missing = new LinkedHashMap<String, String>(); // digest -> text, deduplicated
    for (var text : texts) {
      var key = digest(text);
      if (!vectors.containsKey(key)) {
        missing.putIfAbsent(key, text);
      }
    }
    if (!missing.isEmpty()) {
      var keys = List.copyOf(missing.keySet());
      var values = List.copyOf(missing.values());
      var started = Instant.now();
      for (var from = 0; from < keys.size(); from += batchSize) {
        var to = Math.min(keys.size(), from + batchSize);
        var computed = embedder.embedAll(values.subList(from, to));
        var batch = new ArrayList<Map.Entry<String, float[]>>(to - from);
        for (var i = 0; i < computed.size(); i++) {
          var key = keys.get(from + i);
          vectors.put(key, computed.get(i));
          batch.add(Map.entry(key, computed.get(i)));
        }
        append(batch);
        report(to, keys.size(), started);
      }
    }
    return texts.stream().map(text -> vectors.get(digest(text))).toList();
  }

  /**
   * Progress on a run measured in hours is worth printing; silence is indistinguishable from a
   * hang.
   */
  private void report(int done, int total, Instant started) {
    var elapsed = Duration.between(started, Instant.now());
    var remaining = done == 0 ? Duration.ZERO : elapsed.multipliedBy(total - done).dividedBy(done);
    System.out.printf(
        "  embedded %d/%d (%.0f%%), %d min elapsed, ~%d min remaining%n",
        done, total, 100.0 * done / total, elapsed.toMinutes(), remaining.toMinutes());
  }

  /**
   * Reads the cache, keeping everything up to the first incomplete record.
   *
   * <p>A run killed mid-append leaves a partial record at the tail. Discarding the whole file for
   * that would throw away exactly the work this class exists to protect, so the good prefix is kept
   * and the file is truncated back to it, leaving it clean to append to.
   */
  private void read() {
    if (!Files.isRegularFile(file)) {
      return;
    }
    var good = 0L;
    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
      while (true) {
        String key;
        try {
          key = in.readUTF();
        } catch (EOFException endOfFile) {
          break; // A clean end; `good` already marks the last complete record.
        }
        var vector = new float[in.readInt()];
        for (var i = 0; i < vector.length; i++) {
          vector[i] = in.readFloat();
        }
        vectors.put(key, vector);
        loaded++;
        // Exactly the bytes writeUTF/writeInt/writeFloat produced for this record. Computed
        // rather than probed: available() on a file stream reports the rest of the file, not
        // what the reader has consumed, so arithmetic from it silently drifts.
        good += sizeOf(key, vector.length);
      }
    } catch (EOFException truncated) {
      System.out.printf("Embedding cache ends mid-record; keeping %d vectors%n", loaded);
    } catch (IOException e) {
      System.out.println("Ignoring unreadable embedding cache at " + file + ": " + e.getMessage());
      vectors.clear();
      loaded = 0;
      good = 0;
    }
    truncateTo(good);
  }

  /** Drops any partial tail so the next append starts on a record boundary. */
  private void truncateTo(long length) {
    try {
      if (Files.isRegularFile(file) && Files.size(file) > length) {
        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE)) {
          channel.truncate(length);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot trim the embedding cache at " + file, e);
    }
  }

  /** Appends one batch and forces it to disk, so a later crash cannot lose it. */
  private void append(List<Map.Entry<String, float[]>> batch) {
    try {
      Files.createDirectories(file.getParent());
      var buffer = new java.io.ByteArrayOutputStream(batch.size() * 1600);
      try (var out = new DataOutputStream(buffer)) {
        for (var entry : batch) {
          out.writeUTF(entry.getKey());
          out.writeInt(entry.getValue().length);
          for (var value : entry.getValue()) {
            out.writeFloat(value);
          }
        }
      }
      // One append, then forced to the platter. Without the force the batch sits in the page
      // cache and a machine failure loses precisely what this is meant to protect.
      try (var channel =
          java.nio.channels.FileChannel.open(
              file,
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              StandardOpenOption.APPEND)) {
        channel.write(java.nio.ByteBuffer.wrap(buffer.toByteArray()));
        channel.force(false);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot append to the embedding cache at " + file, e);
    }
  }

  /** The on-disk size of one record: a UTF key, the dimension, then the floats. */
  private static long sizeOf(String key, int dimension) {
    return 2L + key.getBytes(StandardCharsets.UTF_8).length + 4L + 4L * dimension;
  }

  private static String digest(String text) {
    try {
      var bytes =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
