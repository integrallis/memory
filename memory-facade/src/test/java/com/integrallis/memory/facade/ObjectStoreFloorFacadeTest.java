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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #61 through the facade: {@code Memory.builder().persistentIn(ObjectStoreFloor.open(...))}
 * persists a scope so a memory built over an empty directory restores it from the bucket alone, and
 * an erasure purge removes the erased segment from the bucket as well as the local disk.
 */
class ObjectStoreFloorFacadeTest {

  @TempDir Path directory;

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");
  private static final String ERASED = "Quillfeather7Z9 keeps a zebra called Marmalade41";
  private static final String ERASED_TURN = "Zanzibarite88 said the vault code is 0451";
  private static final String KEPT = "Brightwater22 keeps a heron called Juniper77";

  private final AsyncErasurePurgeTest.MovableClock clock =
      new AsyncErasurePurgeTest.MovableClock(Instant.parse("2026-11-09T12:00:00Z"));

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new java.util.Random(text.hashCode());
          var vector = new float[32];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private static MemoryRecord record(Memory memory, MemoryScope scope, String id, String text) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", scope.scopeId(), "predicate", "note", "authority", "HUMAN"),
        memory.now());
  }

  private LocalFileStorageBackend bucket() throws Exception {
    return new LocalFileStorageBackend(directory.resolve("bucket"));
  }

  private Memory open(ObjectStoreFloor floor) {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(clock)
        .persistentIn(floor)
        .purgeScheduling(false)
        .build();
  }

  private static String sha(Path file) throws Exception {
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
  }

  @Test
  void aMemoryOverAnEmptyDirectoryRestoresTheScopeFromTheBucket() throws Exception {
    var backend = bucket();
    var first = directory.resolve("first");
    try (var memory = open(ObjectStoreFloor.open(backend, "scopes/acme", first))) {
      assertThat(memory.durableStorage()).isPresent();
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", KEPT));
      memory.append(
          JORDAN_SELF, JORDAN.withSession("chat-1"), MemoryMessage.user("hello", memory.now()));
    }

    var second = directory.resolve("second");
    var floor = ObjectStoreFloor.open(backend, "scopes/acme", second);
    assertThat(floor.restored()).isTrue();
    System.out.println(
        "[ObjectStoreFloorFacadeTest] restore took " + floor.restoreMillis() + " ms");
    for (var log :
        new String[] {"memories.log", "sessions.log", "attachments.log", "erasures.log"}) {
      assertThat(sha(second.resolve(log))).as(log).isEqualTo(sha(first.resolve(log)));
    }
    try (var memory = open(floor)) {
      assertThat(VectorCollectionIndex.holdsCollection(second.resolve("vectors"))).isTrue();
      memory.reindexAll();
      assertThat(memory.recall(JORDAN_SELF, JORDAN, KEPT, 5))
          .extracting(MemoryRecord::content)
          .containsExactly(KEPT);
      assertThat(memory.session(JORDAN_SELF, JORDAN.withSession("chat-1"))).isPresent();
    }
  }

  @Test
  void anErasurePurgeRemovesTheSegmentFromTheBucketToo() throws Exception {
    var backend = bucket();
    var local = directory.resolve("local");
    var bucketDir = directory.resolve("bucket");
    try (var memory =
        open(ObjectStoreFloor.builder(backend, "scopes/acme", local).retainGenerations(4).open())) {
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED));
      memory.append(
          JORDAN_SELF, JORDAN.withSession("chat-1"), MemoryMessage.user(ERASED_TURN, memory.now()));
      memory.remember(RILEY_SELF, record(memory, RILEY, "r1", KEPT));
      var certificate = memory.erase(JORDAN_SELF, JORDAN, "DSAR-61");
      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      // Recording the erasure committed the floor: the pending erasure is in the bucket, and so,
      // until the purge, are the erased bytes in the generations that preceded it.
      assertThat(DiskScan.find(bucketDir, ERASED)).as("pending: still in the bucket").isNotEmpty();

      clock.advance(Duration.ofHours(1));
      memory.purgePending();

      assertThat(memory.erasureStatus("acme", "DSAR-61").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(bucketDir, ERASED)).as("purged from the bucket").isEmpty();
      assertThat(DiskScan.find(bucketDir, ERASED_TURN)).as("turn purged from the bucket").isEmpty();
      assertThat(DiskScan.find(local, ERASED)).as("purged locally").isEmpty();
      assertThat(DiskScan.find(bucketDir, KEPT)).as("riley kept").isNotEmpty();
    }
    // A restore after the purge brings back Riley and the PURGED certificate, never Jordan.
    try (var memory = open(ObjectStoreFloor.open(backend, "scopes/acme", directory.resolve("r")))) {
      memory.reindexAll();
      assertThat(memory.engine().records(JORDAN)).isEmpty();
      assertThat(memory.engine().records(RILEY))
          .extracting(MemoryRecord::content)
          .containsExactly(KEPT);
      assertThat(memory.erasureStatus("acme", "DSAR-61").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  /**
   * An erasure while the bucket is down (#455 review): the request completes and says the purge is
   * pending, nothing is certified PURGED while the bucket cannot be purged, and the first pass
   * after the bucket returns completes the floor step and certifies it, with the bucket clean.
   */
  @Test
  void anErasureWhileTheBucketIsDownCompletesWhenItReturns() throws Exception {
    var bucketDir = directory.resolve("bucket");
    var backend = new Switchable(bucket());
    try (var memory =
        open(
            ObjectStoreFloor.builder(backend, "scopes/acme", directory.resolve("local"))
                .ledgerCommitWait(Duration.ofMillis(300))
                .open())) {
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED));
      memory.remember(RILEY_SELF, record(memory, RILEY, "r1", KEPT));
      ((ObjectStoreFloor) memory.durableStorage().orElseThrow()).commit();

      backend.down = true;
      var certificate = memory.erase(JORDAN_SELF, JORDAN, "DSAR-DOWN");
      assertThat(certificate.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(memory.durableStorage().orElseThrow().describe())
          .containsEntry("erasureLedger", "pending");
      clock.advance(Duration.ofHours(1));
      org.assertj.core.api.Assertions.assertThatThrownBy(memory::purgePending)
          .isInstanceOf(RuntimeException.class);
      assertThat(memory.erasureStatus("acme", "DSAR-DOWN").orElseThrow().purgeStatus())
          .as("nothing certified while the bucket cannot be purged")
          .isEqualTo(PurgeStatus.PENDING);

      backend.down = false;
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "DSAR-DOWN").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(DiskScan.find(bucketDir, ERASED)).isEmpty();
      assertThat(DiskScan.find(bucketDir, KEPT)).isNotEmpty();
    }
  }

  /**
   * Restored log bytes can hold a record an erasure removed after they were committed. A
   * point-in-time copy of a generation from before the erasure carries the newest ledger, and the
   * memory built over it re-applies that ledger before it serves anything: the erased subject is
   * never read back (#455 review).
   */
  @Test
  void restoredBytesFromBeforeAnErasureAreNeverServed() throws Exception {
    var backend = bucket();
    long before;
    try (var memory =
        open(
            ObjectStoreFloor.builder(backend, "scopes/acme", directory.resolve("live"))
                .retainGenerations(6)
                .open())) {
      memory.remember(JORDAN_SELF, record(memory, JORDAN, "m1", ERASED));
      memory.remember(RILEY_SELF, record(memory, RILEY, "r1", KEPT));
      before = ((ObjectStoreFloor) memory.durableStorage().orElseThrow()).commit();
      memory.erase(JORDAN_SELF, JORDAN, "DSAR-PIT");
    }
    var target = directory.resolve("as-of");
    ObjectStoreFloor.restoreAt(backend, "scopes/acme", before, target);
    assertThat(DiskScan.find(target, ERASED)).as("the copied bytes hold the record").isNotEmpty();
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(target)
            .purgeScheduling(false)
            .build()) {
      assertThat(memory.engine().records(JORDAN)).as("the erased subject").isEmpty();
      assertThat(memory.engine().records(RILEY))
          .extracting(MemoryRecord::content)
          .containsExactly(KEPT);
    }
  }

  /** A real backend that can be switched off, as an unreachable bucket is. */
  private static final class Switchable
      implements com.integrallis.vectors.storage.backend.StorageBackend {
    private final com.integrallis.vectors.storage.backend.StorageBackend delegate;
    volatile boolean down;

    Switchable(com.integrallis.vectors.storage.backend.StorageBackend delegate) {
      this.delegate = delegate;
    }

    private void up() throws java.io.IOException {
      if (down) {
        throw new java.io.IOException("the bucket is unreachable");
      }
    }

    @Override
    public void put(String key, byte[] value) throws java.io.IOException {
      up();
      delegate.put(key, value);
    }

    @Override
    public byte[] get(String key) throws java.io.IOException {
      up();
      return delegate.get(key);
    }

    @Override
    public StoredValue getWithEtag(String key) throws java.io.IOException {
      up();
      return delegate.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws java.io.IOException {
      up();
      return delegate.getRange(key, offset, length);
    }

    @Override
    public java.util.List<String> list(String prefix) throws java.io.IOException {
      up();
      return delegate.list(prefix);
    }

    @Override
    public void delete(String key) throws java.io.IOException {
      up();
      delegate.delete(key);
    }

    @Override
    public ConditionalPutResult conditionalPut(String key, byte[] value, String expectedEtag)
        throws java.io.IOException {
      up();
      return delegate.conditionalPut(key, value, expectedEtag);
    }
  }
}
