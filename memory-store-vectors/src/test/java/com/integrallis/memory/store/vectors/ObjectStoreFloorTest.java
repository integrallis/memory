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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #61: a scope persisted through the object-store floor restores from the bucket alone, byte for
 * byte; a point-in-time read answers from an older generation; an erasure purge leaves the erased
 * subject in no generation; a commit killed part-way still reopens.
 */
class ObjectStoreFloorTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @TempDir Path dir;

  static Stream<String> backends() {
    return Stream.of("local-file", "heap");
  }

  private StorageBackend backend(String kind) throws IOException {
    return switch (kind) {
      case "local-file" -> new LocalFileStorageBackend(dir.resolve("bucket"));
      case "heap" -> new HeapStorageBackend();
      default -> throw new IllegalArgumentException(kind);
    };
  }

  /** A three-dimensional embedder with a declared identity, so the collection records a recipe. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {text.length() % 7 + 1, text.hashCode() % 5, 1};
        }

        @Override
        public int dimension() {
          return 3;
        }

        @Override
        public Optional<EmbedderIdentity> identity() {
          return Optional.of(EmbedderIdentity.ofCoordinate("test:three-d:1.0"));
        }
      };

  private static ObjectStoreFloor.Builder floor(StorageBackend backend, Path local) {
    return ObjectStoreFloor.builder(backend, "scopes/acme-jordan", local)
        .commitInterval(Duration.ZERO);
  }

  private static ErasureCertificate certificate(String requestId) {
    return new ErasureCertificate(
        SCOPE,
        requestId,
        T0,
        1,
        ErasureMethod.PHYSICAL_DELETE,
        "test",
        OptionalInt.empty(),
        PurgeStatus.PENDING,
        T0.plus(Duration.ofHours(24)),
        Optional.empty(),
        1,
        true);
  }

  /** SHA-256 of every file under {@code root}, by relative path, skipping the lock and marker. */
  private static Map<String, String> hashes(Path root) throws Exception {
    var out = new TreeMap<String, String>();
    try (var files = Files.walk(root)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var name = root.relativize(file).toString();
        if (name.equals("writer.lock") || name.equals(ObjectStoreFloor.MARKER)) {
          continue;
        }
        out.put(
            name,
            HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
      }
    }
    return out;
  }

  /** Writes a little of everything a scope holds, then closes it the way a memory does. */
  private static void writeScope(ObjectStoreFloor floor) {
    var index = floor.vectorIndex(EMBEDDER).orElseThrow();
    floor.documentStore().put("memory:acme:jordan:m1", "jordan lives in berlin");
    floor.documentStore().put("memory:acme:jordan:m2", "jordan works at acme\nsecond line");
    floor.sessionStore().put("session:acme:jordan:s1", "turn one");
    floor.attachmentStore().put("attachment:acme:jordan:a1", "bytes of an attachment");
    floor.erasureLedger().record(certificate("req-1"));
    index.upsert(
        MemoryRecord.create(
            "m1", SCOPE, MemoryType.SEMANTIC, "jordan lives in berlin", Map.of(), T0),
        new float[] {1, 0, 0});
    index.commit();
    index.close();
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("backends")
  @DisplayName("a fresh directory restores the scope from the bucket alone, byte for byte")
  void restoresByteIdenticallyFromTheBucketAlone(String kind) throws Exception {
    var backend = backend(kind);
    var first = dir.resolve("first");
    try (var floor = floor(backend, first).open()) {
      assertThat(floor.restored()).isFalse();
      writeScope(floor);
    }
    var written = hashes(first);
    assertThat(written)
        .containsKeys("memories.log", "sessions.log", "attachments.log", "erasures.log");
    assertThat(written.keySet()).anyMatch(name -> name.startsWith("vectors/gen-"));

    var second = dir.resolve("second");
    try (var floor = floor(backend, second).open()) {
      assertThat(floor.restored()).isTrue();
      System.out.println(
          "[ObjectStoreFloorTest] " + kind + " restore took " + floor.restoreMillis() + " ms");
      var index = floor.vectorIndex(EMBEDDER).orElseThrow();
      // Byte for byte: every log, the recipe, and the vectors generation the bucket's CURRENT
      // names.
      var restored = hashes(second);
      for (var log : List.of("memories.log", "sessions.log", "attachments.log", "erasures.log")) {
        assertThat(restored.get(log)).as(log).isEqualTo(written.get(log));
      }
      var currentGeneration =
          written.keySet().stream()
              .filter(name -> name.startsWith("vectors/gen-"))
              .map(name -> name.substring(0, name.indexOf('/', "vectors/".length())))
              .max(String::compareTo)
              .orElseThrow();
      written.entrySet().stream()
          .filter(e -> e.getKey().startsWith(currentGeneration + "/"))
          .forEach(
              e -> assertThat(restored.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue()));
      assertThat(restored.get("vectors/recipe.json")).isEqualTo(written.get("vectors/recipe.json"));

      assertThat(floor.documentStore().get("memory:acme:jordan:m2"))
          .contains("jordan works at acme\nsecond line");
      assertThat(floor.sessionStore().get("session:acme:jordan:s1")).contains("turn one");
      assertThat(floor.attachmentStore().get("attachment:acme:jordan:a1"))
          .contains("bytes of an attachment");
      assertThat(floor.erasureLedger().entries()).extracting("requestId").containsExactly("req-1");
      assertThat(index.search(new float[] {1, 0, 0}, 5, MemoryFilter.any()))
          .extracting("id")
          .containsExactly("m1");
      index.close();
      floor.documentStore().close();
      floor.sessionStore().close();
      floor.attachmentStore().close();
      floor.erasureLedger().close();
    }
  }

  @Test
  @DisplayName("a commit ships only what the log appended since the last one")
  void commitsShipOnlyTheAppendedBytes() throws Exception {
    var backend = new HeapStorageBackend();
    try (var floor = floor(backend, dir.resolve("local")).open()) {
      floor.documentStore().put("k1", "v1");
      floor.commit();
      var firstKeys = floor.referencedKeys();
      floor.documentStore().put("k2", "v2");
      floor.commit();
      var secondKeys = floor.referencedKeys();
      assertThat(secondKeys).containsAll(firstKeys);
      var added = secondKeys.stream().filter(k -> !firstKeys.contains(k)).toList();
      assertThat(added).hasSize(1);
      assertThat(new String(backend.get(added.getFirst()), StandardCharsets.UTF_8))
          .contains("k2")
          .doesNotContain("k1");
      assertThat(floor.commit()).as("nothing changed: no new generation").isEqualTo(1);
      closeStores(floor);
    }
  }

  @Test
  @DisplayName("a point-in-time read answers from an older generation, with today's ledger")
  void pointInTimeReadAnswersFromAnOlderGeneration() throws Exception {
    var backend = new HeapStorageBackend();
    long before;
    try (var floor = floor(backend, dir.resolve("local")).retainGenerations(4).open()) {
      floor.documentStore().put("memory:acme:jordan:m1", "jordan lives in berlin");
      before = floor.commit();
      floor.documentStore().put("memory:acme:jordan:m1", "jordan lives in lisbon");
      floor.erasureLedger().record(certificate("req-later"));
      assertThat(floor.generations()).hasSizeGreaterThan(1).contains(before);
      closeStores(floor);
    }
    var target = dir.resolve("as-of");
    var facts = ObjectStoreFloor.restoreAt(backend, "scopes/acme-jordan", before, target);
    System.out.println("[ObjectStoreFloorTest] point-in-time restore " + facts);
    try (var store =
            new com.integrallis.memory.store.embedded.FileDocumentStore(
                target.resolve("memories.log"));
        var ledger =
            new com.integrallis.memory.store.embedded.FileErasureLedger(
                target.resolve("erasures.log"))) {
      assertThat(store.get("memory:acme:jordan:m1")).contains("jordan lives in berlin");
      assertThat(ledger.entries())
          .as("the ledger is the newest one: the restore guard knows every later erasure")
          .extracting("requestId")
          .containsExactly("req-later");
    }
  }

  @Test
  @DisplayName("after an erasure purge no object in the bucket holds the erased subject")
  void erasurePurgeLeavesTheSubjectInNoGeneration() throws Exception {
    var backend = new HeapStorageBackend();
    var secret = "jordan's passport number is X1234567";
    try (var floor = floor(backend, dir.resolve("local")).retainGenerations(5).open()) {
      var index = floor.vectorIndex(EMBEDDER).orElseThrow();
      floor.documentStore().put("memory:acme:jordan:secret", secret);
      floor.documentStore().put("memory:acme:jordan:keep", "jordan likes tea");
      index.upsert(
          MemoryRecord.create("secret", SCOPE, MemoryType.SEMANTIC, secret, Map.of(), T0),
          new float[] {1, 0, 0});
      index.commit();
      floor.commit();
      floor.sessionStore().put("session:x", "unrelated");
      floor.commit();
      assertThat(anyObjectContains(backend, secret)).as("precondition").isTrue();

      // What an erasure purge pass does: delete, compact every store, then the floor's step.
      floor.documentStore().delete("memory:acme:jordan:secret");
      index.delete(SCOPE, "secret");
      index.commit();
      floor.commit();
      assertThat(anyObjectContains(backend, secret))
          .as("before the purge, retained generations still hold it")
          .isTrue();
      floor.documentStore().compact();
      index.compact();
      floor.purgeHistory();

      assertThat(anyObjectContains(backend, secret)).isFalse();
      assertThat(floor.generations()).hasSize(1);
      index.close();
      closeStores(floor);
    }
    // And the purged floor still restores.
    try (var floor = floor(backend, dir.resolve("again")).open()) {
      assertThat(floor.documentStore().get("memory:acme:jordan:keep")).contains("jordan likes tea");
      assertThat(floor.documentStore().get("memory:acme:jordan:secret")).isEmpty();
      closeStores(floor);
    }
  }

  @Test
  @DisplayName("a restore after a first commit killed before its manifest reopens, empty")
  void killedFirstCommitReopens() throws Exception {
    var heap = new HeapStorageBackend();
    var killing = new KillingBackend(heap, "MANIFEST");
    var floor = floor(killing, dir.resolve("first")).open();
    var index = floor.vectorIndex(EMBEDDER).orElseThrow();
    floor.documentStore().put("memory:acme:jordan:m1", "jordan lives in berlin");
    index.upsert(
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "x", Map.of(), T0),
        new float[] {1, 0, 0});
    index.commit();
    assertThatThrownBy(floor::commit).hasRootCauseMessage("killed at MANIFEST");
    index.close(); // stands for the process stopping: it ships nothing more
    // The process dies here: nothing closes. Its segments and descriptor are in the bucket,
    // unreferenced; its vectors generation may or may not have shipped.

    try (var reopened = floor(heap, dir.resolve("second")).open()) {
      assertThat(reopened.restored()).as("no manifest: nothing to restore").isFalse();
      var reopenedIndex = reopened.vectorIndex(EMBEDDER).orElseThrow();
      assertThat(reopened.documentStore().size()).isZero();
      reopened.documentStore().put("memory:acme:jordan:m2", "jordan works at acme");
      assertThat(reopened.commit()).isZero();
      reopenedIndex.close();
      closeStores(reopened);
    }
    try (var third = floor(heap, dir.resolve("third")).open()) {
      assertThat(third.restored()).isTrue();
      assertThat(third.documentStore().get("memory:acme:jordan:m2"))
          .contains("jordan works at acme");
      assertThat(third.documentStore().get("memory:acme:jordan:m1")).isEmpty();
      closeStores(third);
    }
  }

  @Test
  @DisplayName(
      "background group commits and explicit commits never race each other into a conflict")
  void backgroundAndExplicitCommitsDoNotConflict() throws Exception {
    var backend = new HeapStorageBackend();
    try (var floor =
        ObjectStoreFloor.builder(backend, "scopes/acme-jordan", dir.resolve("local"))
            .commitInterval(Duration.ofMillis(1))
            .open()) {
      for (var i = 0; i < 300; i++) {
        floor.documentStore().put("k" + i, "v" + i);
        if (i % 3 == 0) {
          floor.commit();
        }
      }
      assertThat(floor.describe()).containsEntry("commitFailures", "0");
      closeStores(floor);
    }
  }

  @Test
  @DisplayName("a second writer on the same prefix is refused at its first commit")
  void secondWriterIsRefused() throws Exception {
    var backend = new HeapStorageBackend();
    try (var a = floor(backend, dir.resolve("a")).open()) {
      a.documentStore().put("k", "from a");
      a.commit();
      try (var b = floor(backend, dir.resolve("b")).open()) {
        a.documentStore().put("k2", "from a again");
        a.commit();
        b.documentStore().put("k3", "from b");
        assertThatThrownBy(b::commit).hasMessageContaining("another writer");
        assertThatThrownBy(b::commit).hasMessageContaining("another writer");
        closeStores(b);
      }
      a.documentStore().put("k4", "a keeps committing");
      a.commit();
      closeStores(a);
    }
    // The winner's floor still opens and restores, with none of the loser's writes in it.
    try (var restored = floor(backend, dir.resolve("restored")).open()) {
      assertThat(restored.restored()).isTrue();
      assertThat(restored.documentStore().get("k")).contains("from a");
      assertThat(restored.documentStore().get("k2")).contains("from a again");
      assertThat(restored.documentStore().get("k4")).contains("a keeps committing");
      assertThat(restored.documentStore().get("k3")).isEmpty();
      closeStores(restored);
    }
  }

  @Test
  @DisplayName("a local copy that disagrees with the floor and never committed to it is refused")
  void divergentLocalCopyIsRefused() throws Exception {
    var backend = new HeapStorageBackend();
    try (var a = floor(backend, dir.resolve("a")).open()) {
      a.documentStore().put("k", "from a");
      closeStores(a);
    }
    var other = dir.resolve("other");
    try (var store =
        new com.integrallis.memory.store.embedded.FileDocumentStore(
            other.resolve("memories.log"))) {
      store.put("k", "something else entirely");
    }
    assertThatThrownBy(() -> floor(backend, other).open())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("disagree");
  }

  @Test
  @DisplayName("a local copy whose bucket prefix no longer holds a floor is refused")
  void markerWithoutFloorIsRefused() throws Exception {
    var local = dir.resolve("a");
    try (var a = floor(new HeapStorageBackend(), local).open()) {
      a.documentStore().put("k", "v");
      closeStores(a);
    }
    assertThatThrownBy(() -> floor(new HeapStorageBackend(), local).open())
        .hasMessageContaining("holds no floor");
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
  }

  private static boolean anyObjectContains(StorageBackend backend, String text) throws IOException {
    var needle = text.getBytes(StandardCharsets.UTF_8);
    for (var key : backend.list("")) {
      var bytes = backend.get(key);
      if (bytes != null && indexOf(bytes, needle) >= 0) {
        return true;
      }
    }
    return false;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (var i = 0; i + needle.length <= haystack.length; i++) {
      for (var j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  /** A real backend whose conditional put of keys ending in {@code suffix} fails, once dead. */
  private static final class KillingBackend implements StorageBackend {
    private final StorageBackend delegate;
    private final String suffix;

    KillingBackend(StorageBackend delegate, String suffix) {
      this.delegate = delegate;
      this.suffix = suffix;
    }

    @Override
    public void put(String key, byte[] value) throws IOException {
      delegate.put(key, value);
    }

    @Override
    public byte[] get(String key) throws IOException {
      return delegate.get(key);
    }

    @Override
    public StoredValue getWithEtag(String key) throws IOException {
      return delegate.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
      return delegate.getRange(key, offset, length);
    }

    @Override
    public List<String> list(String prefix) throws IOException {
      return delegate.list(prefix);
    }

    @Override
    public void delete(String key) throws IOException {
      delegate.delete(key);
    }

    @Override
    public ConditionalPutResult conditionalPut(String key, byte[] value, String expectedEtag)
        throws IOException {
      if (key.endsWith(suffix)) {
        throw new IOException("killed at " + suffix);
      }
      return delegate.conditionalPut(key, value, expectedEtag);
    }
  }
}
