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
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps embeddings on disk between runs, keyed by the text and the model that produced them.
 *
 * <p>Embedding dominates a dataset sweep — minutes of model time against milliseconds of retrieval
 * — and the vectors do not depend on any retrieval setting. Without this, comparing configurations
 * across three datasets means re-encoding the same passages every time, which is slow enough that
 * the comparison stops being run at all. Vectors are keyed by a digest of the exact text, so a
 * changed corpus misses rather than silently reusing the wrong vector.
 */
final class EmbeddingCache {

  /** Bumped when the file layout changes, so old caches are ignored rather than misread. */
  private static final int FORMAT = 1;

  private final Path file;
  private final Map<String, float[]> vectors = new HashMap<>();
  private int loaded;

  private EmbeddingCache(Path file) {
    this.file = file;
  }

  /** Opens the cache for a model, reading whatever is already there. */
  static EmbeddingCache open(String modelId, int dimension) {
    var directory =
        Path.of(System.getProperty("memory.bench.embeddingCache", "../memory-datasets/embeddings"))
            .toAbsolutePath()
            .normalize();
    var cache =
        new EmbeddingCache(
            directory.resolve(digest(modelId + "|" + dimension + "|v" + FORMAT) + ".vec"));
    cache.read();
    return cache;
  }

  int loadedCount() {
    return loaded;
  }

  /**
   * Embeds every text, calling the model only for those not already cached.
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
      var computed = embedder.embedAll(List.copyOf(missing.values()));
      var keys = List.copyOf(missing.keySet());
      for (var i = 0; i < keys.size(); i++) {
        vectors.put(keys.get(i), computed.get(i));
      }
      write();
    }
    return texts.stream().map(text -> vectors.get(digest(text))).toList();
  }

  private void read() {
    if (!Files.isRegularFile(file)) {
      return;
    }
    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
      while (true) {
        String key;
        try {
          key = in.readUTF();
        } catch (EOFException end) {
          return; // A clean end of file; anything else is a truncated cache, handled below.
        }
        var vector = new float[in.readInt()];
        for (var i = 0; i < vector.length; i++) {
          vector[i] = in.readFloat();
        }
        vectors.put(key, vector);
        loaded++;
      }
    } catch (IOException e) {
      // A half-written cache is not worth failing a benchmark over; drop it and re-embed.
      System.out.println("Ignoring unreadable embedding cache at " + file + ": " + e.getMessage());
      vectors.clear();
      loaded = 0;
    }
  }

  private void write() {
    try {
      Files.createDirectories(file.getParent());
      var partial = file.resolveSibling(file.getFileName() + ".partial");
      try (var out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(partial)))) {
        for (var entry : vectors.entrySet()) {
          out.writeUTF(entry.getKey());
          out.writeInt(entry.getValue().length);
          for (var value : entry.getValue()) {
            out.writeFloat(value);
          }
        }
      }
      // Renamed only once complete, so an interrupted run cannot leave a cache that reads as valid.
      Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write embedding cache at " + file, e);
    }
  }

  private static String digest(String text) {
    try {
      var bytes =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(bytes, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
