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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fault injection beyond the review's four (#455): the commit protocol's other outcomes, the
 * local-copy rules, the vectors restore point, the ledger outside the data directory, and the
 * latency of an erasure while an upload is slow.
 */
class ObjectStoreFloorFaultsTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @TempDir Path dir;

  private static ObjectStoreFloor.Builder floor(StorageBackend backend, Path local) {
    return ObjectStoreFloor.builder(backend, "scopes/acme-jordan", local)
        .commitInterval(Duration.ZERO);
  }

  private static void closeStores(ObjectStoreFloor floor) {
    floor.documentStore().close();
    floor.sessionStore().close();
    floor.attachmentStore().close();
    floor.erasureLedger().close();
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

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0};
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  @Test
  @DisplayName(
      "a lost response whose read-back also fails stays pending and the next commit adopts it")
  void anUnknownOutcomeIsResolvedByTheNextCommit() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    try (var a = floor(faults, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      a.documentStore().put("k2", "two");
      faults.throwAfterNextManifestPut = true;
      faults.failManifestReads = 1;
      assertThatThrownBy(a::commit).hasMessageContaining("unknown");
      a.documentStore().put("k3", "three");
      a.commit();
      assertThat(a.describe()).containsEntry("commitFailures", "0");
      closeStores(a);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k2")).contains("two");
      assertThat(fresh.documentStore().get("k3")).contains("three");
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("a commit that never landed is retried under new keys and nothing is overwritten")
  void aFailedPutIsRetriedUnderNewKeys() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    try (var a = floor(faults, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      faults.failNextManifestPutBeforeApplying = true;
      assertThatThrownBy(a::commit).hasMessageContaining("did not land");
      a.commit();
      assertThat(faults.overwrites).as("no key written twice").isEmpty();
      closeStores(a);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k1")).contains("one");
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("a compaction this directory recorded is shipped whole after a crash before commit")
  void aRecordedCompactionIsShipped() throws Exception {
    var heap = new HeapStorageBackend();
    var local = dir.resolve("a");
    var a = floor(heap, local).open();
    a.documentStore().put("k1", "one");
    a.documentStore().put("gone", "erased");
    a.commit();
    a.documentStore().delete("gone");
    a.documentStore().compact();
    closeStores(a); // the process dies before any commit ships the compacted log
    try (var reopened = floor(heap, dir.resolve("a2-unused")).open()) {
      closeStores(reopened); // another directory: a restore, untouched by the compaction
    }
    // Reopen the same directory: the compaction is recorded, so it is accepted and shipped.
    try (var reopened = floor(heap, local).lockLocalCache(false).open()) {
      reopened.commit();
      closeStores(reopened);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k1")).contains("one");
      assertThat(fresh.documentStore().get("gone")).isEmpty();
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("a local log that diverged without a recorded compaction is refused")
  void anUnrecordedDivergenceIsRefused() throws Exception {
    var heap = new HeapStorageBackend();
    var local = dir.resolve("a");
    try (var a = floor(heap, local).open()) {
      a.documentStore().put("k1", "one");
      closeStores(a);
    }
    Files.delete(local.resolve("memories.log"));
    try (var other = new FileDocumentStore(local.resolve("memories.log"))) {
      other.put("k1", "rewritten by someone else");
    }
    assertThatThrownBy(() -> floor(heap, local).open())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("disagree on [memories]");
  }

  @Test
  @DisplayName(
      "a restore hydrates the vectors generation the descriptor names, not a newer CURRENT")
  void vectorsRestoreAtTheDescriptorsGeneration() throws Exception {
    var heap = new HeapStorageBackend();
    var a = floor(heap, dir.resolve("a")).open();
    var index = a.vectorIndex(EMBEDDER).orElseThrow();
    a.documentStore().put("memory:m1", "first");
    index.upsert(
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "first", Map.of(), T0),
        new float[] {1, 0, 0});
    index.commit();
    awaitVectorsCurrentAtLeast(heap, ((VectorCollectionIndex) index).storedGeneration());
    a.commit();
    var committedVectors = vectorsCurrent(heap);
    index.upsert(
        MemoryRecord.create("m2", SCOPE, MemoryType.SEMANTIC, "second", Map.of(), T0),
        new float[] {0, 1, 0});
    index.commit();
    index.close(); // ships the newer generation; the floor never commits it
    assertThat(vectorsCurrent(heap)).isGreaterThan(committedVectors);

    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      var restored = (VectorCollectionIndex) fresh.vectorIndex(EMBEDDER).orElseThrow();
      assertThat(restored.storedGeneration()).isEqualTo(committedVectors);
      assertThat(restored.contains(SCOPE, "m1")).isTrue();
      assertThat(restored.contains(SCOPE, "m2")).isFalse();
      restored.close();
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("an erasure ledger outside the data directory survives a wiped data directory")
  void aLedgerOutsideTheDataDirectory() throws Exception {
    var heap = new HeapStorageBackend();
    var data = dir.resolve("data");
    var ledgerFile = dir.resolve("elsewhere/erasures.log");
    try (var a = floor(heap, data).ledgerFile(ledgerFile).open()) {
      a.documentStore().put("k1", "one");
      a.erasureLedger().record(certificate("req-1"));
      closeStores(a);
    }
    deleteTree(data);
    try (var again = floor(heap, data).ledgerFile(ledgerFile).open()) {
      assertThat(again.restored()).isTrue();
      assertThat(again.documentStore().get("k1")).contains("one");
      assertThat(again.erasureLedger().entries()).extracting("requestId").containsExactly("req-1");
      closeStores(again);
    }
  }

  @Test
  @DisplayName(
      "an erasure-ledger write returns within its bound while a slow upload holds the floor")
  void ledgerLatencyIsBoundedDuringASlowUpload() throws Exception {
    var heap = new HeapStorageBackend();
    var slow = new Faults(heap);
    try (var a = floor(slow, dir.resolve("a")).ledgerCommitWait(Duration.ofMillis(200)).open()) {
      a.documentStore().put("big", "x".repeat(1 << 16));
      slow.segmentPutDelayMillis = 2_000;
      var upload = CompletableFuture.runAsync(a::commit);
      Thread.sleep(100); // the upload holds the floor
      var started = System.nanoTime();
      a.erasureLedger().record(certificate("req-slow"));
      var tookMillis = (System.nanoTime() - started) / 1_000_000;
      System.out.println("[ObjectStoreFloorFaultsTest] ledger write took " + tookMillis + " ms");
      assertThat(tookMillis).isLessThan(1_000);
      assertThat(a.describe()).containsEntry("erasureLedger", "pending");
      upload.get();
      slow.segmentPutDelayMillis = 0;
      a.commit();
      assertThat(a.describe()).containsEntry("erasureLedger", "committed");
      closeStores(a);
    }
  }

  @Test
  @DisplayName(
      "while the bucket is down an erasure is recorded locally, reported pending, and ships later")
  void anErasureWhileTheBucketIsDown() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    try (var a = floor(faults, dir.resolve("a")).ledgerCommitWait(Duration.ofMillis(500)).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      faults.down = true;
      a.erasureLedger().record(certificate("req-down")); // does not throw
      assertThat(a.erasureLedger().entries()).extracting("requestId").containsExactly("req-down");
      assertThat(a.describe()).containsEntry("erasureLedger", "pending");
      assertThat(a.lag()).isPositive();
      assertThatThrownBy(a::purgeHistory).isInstanceOf(RuntimeException.class);
      faults.down = false;
      a.purgeHistory();
      assertThat(a.describe())
          .containsEntry("erasureLedger", "committed")
          .containsEntry("lagMillis", "0");
      closeStores(a);
    }
  }

  @Test
  @DisplayName(
      "with no commit interval a failed commit is retried with backoff until the lag clears")
  void aFailedCommitIsRetriedWithoutAnInterval() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    try (var a = floor(faults, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      faults.down = true;
      assertThatThrownBy(a::commit).isInstanceOf(RuntimeException.class);
      assertThat(a.lag()).isPositive();
      faults.down = false; // nobody calls commit again
      var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (!a.lag().isZero() && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
      assertThat(a.lag()).as("lag after the backoff retry").isZero();
      closeStores(a);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k1")).contains("one");
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("a restore never brings vectors back ahead of their records")
  void vectorsNeverRestoreAheadOfTheirRecords() throws Exception {
    var heap = new HeapStorageBackend();
    var gated = new Faults(heap);
    var a = floor(gated, dir.resolve("a")).open();
    var index = (VectorCollectionIndex) a.vectorIndex(EMBEDDER).orElseThrow();
    a.documentStore().put("memory:m1", "first");
    index.upsert(
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "first", Map.of(), T0),
        new float[] {1, 0, 0});
    index.commit();
    awaitVectorsCurrentAtLeast(heap, index.storedGeneration());
    a.commit();
    // A commit is under way; while it is between its reads, a record and its vector are written
    // and the vector shipped. Whichever generation the commit records, no vector may come back
    // without its record.
    var captured = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    pauseAfterLogSnapshot(a, captured, release);
    a.documentStore().put("memory:m1", "first, revised"); // something to commit
    var commit = CompletableFuture.runAsync(a::commit);
    assertThat(captured.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    a.documentStore().put("memory:m2", "second");
    index.upsert(
        MemoryRecord.create("m2", SCOPE, MemoryType.SEMANTIC, "second", Map.of(), T0),
        new float[] {0, 1, 0});
    index.commit();
    awaitVectorsCurrentAtLeast(heap, index.storedGeneration());
    release.countDown(); // release the commit after the old log snapshot was captured
    commit.get();
    a.abandon();

    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      var restored = (VectorCollectionIndex) fresh.vectorIndex(EMBEDDER).orElseThrow();
      for (var id : List.of("m1", "m2")) {
        if (restored.contains(SCOPE, id)) {
          assertThat(fresh.documentStore().contains("memory:" + id))
              .as("vector " + id + " restored without its record")
              .isTrue();
        }
      }
      restored.close();
      closeStores(fresh);
    }
  }

  /** Pause after the records are captured, so a late vector read would violate the assertion. */
  private static void pauseAfterLogSnapshot(
      ObjectStoreFloor floor,
      java.util.concurrent.CountDownLatch captured,
      java.util.concurrent.CountDownLatch release)
      throws ReflectiveOperationException {
    var chainsField = ObjectStoreFloor.class.getDeclaredField("chains");
    chainsField.setAccessible(true);
    var chain = ((List<?>) chainsField.get(floor)).getFirst();
    var readerField = chain.getClass().getDeclaredField("reader");
    readerField.setAccessible(true);
    var original = readerField.get(chain);
    var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
    var readerType = readerField.getType();
    var proxy =
        java.lang.reflect.Proxy.newProxyInstance(
            readerType.getClassLoader(),
            new Class<?>[] {readerType},
            (instance, method, arguments) -> {
              method.setAccessible(true);
              var snapshot = method.invoke(original, arguments);
              if (armed.compareAndSet(true, false)) {
                captured.countDown();
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                  throw new AssertionError("log snapshot gate timed out");
                }
              }
              return snapshot;
            });
    readerField.set(chain, proxy);
  }

  @Test
  @DisplayName("an own attempt landing late after a compaction resyncs and ships the log whole")
  void resyncAfterACompactionShipsTheLogWhole() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    try (var a = floor(faults, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      a.documentStore().put("k2", "two");
      faults.applyNextManifestPutLate = true;
      assertThatThrownBy(a::commit).hasMessageContaining("did not land");
      a.documentStore().put("gone", "deleted before the compaction");
      a.documentStore().delete("gone");
      a.documentStore().compact(); // the local log is a new incarnation now
      a.documentStore().put("k3", "three");
      a.commit(); // the late put lands first: resync onto it, then ship the compacted log whole
      assertThat(a.describe()).containsEntry("commitFailures", "0");
      closeStores(a);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k1")).contains("one");
      assertThat(fresh.documentStore().get("k2")).contains("two");
      assertThat(fresh.documentStore().get("k3")).contains("three");
      assertThat(fresh.documentStore().get("gone")).isEmpty();
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName(
      "repeated failed retries stop at close, which returns, and a reopen ships the writes")
  void retriesUnderRepeatedFailureStopAtClose() throws Exception {
    var heap = new HeapStorageBackend();
    var faults = new Faults(heap);
    var local = dir.resolve("a");
    var a = floor(faults, local).open();
    a.documentStore().put("k1", "one");
    a.commit();
    a.documentStore().put("k2", "two");
    faults.down = true;
    assertThatThrownBy(a::commit).isInstanceOf(RuntimeException.class);
    Thread.sleep(3_500); // the backoff retries (1 s, then 2 s) fail too
    assertThat(Long.parseLong(a.describe().get("commitFailures"))).isGreaterThanOrEqualTo(1);
    closeStores(a);
    var started = System.nanoTime();
    try {
      a.close(); // the final commit fails; close still returns and releases everything
    } catch (RuntimeException expected) {
      // the bucket is down
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    faults.down = false;
    try (var reopened = floor(faults, local).open()) {
      reopened.commit();
      closeStores(reopened);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k2")).contains("two");
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName(
      "when a twin with the writer's id commits first, it wins and loses no committed write")
  void aTwinThatCommitsFirstWinsAndLosesNothing() throws Exception {
    var heap = new HeapStorageBackend();
    var writerDir = dir.resolve("writer");
    var twinDir = dir.resolve("twin");
    try (var writer = floor(heap, writerDir).open()) {
      writer.documentStore().put("k0", "committed by the writer");
      writer.commit();
      Files.createDirectories(twinDir);
      Files.copy(
          writerDir.resolve(ObjectStoreFloor.MARKER), twinDir.resolve(ObjectStoreFloor.MARKER));
      try (var twin = floor(heap, twinDir).open()) {
        twin.documentStore().put("k1", "committed by the twin, first");
        twin.commit(); // first to commit wins
        writer.documentStore().put("k2", "the writer, too late");
        assertThatThrownBy(writer::commit).hasMessageContaining("another writer");
        closeStores(twin);
      }
      closeStores(writer);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k0")).contains("committed by the writer");
      assertThat(fresh.documentStore().get("k1")).contains("committed by the twin, first");
      assertThat(fresh.documentStore().get("k2")).isEmpty();
      closeStores(fresh);
    }
  }

  @Test
  @DisplayName("a directory holding only a restored copy of the writer's marker is fenced")
  void aRestoredMarkerIsFenced() throws Exception {
    var heap = new HeapStorageBackend();
    var writerDir = dir.resolve("writer");
    try (var writer = floor(heap, writerDir).open()) {
      writer.documentStore().put("k0", "base");
      writer.commit();
      var twinDir = dir.resolve("twin");
      Files.createDirectories(twinDir);
      Files.copy(
          writerDir.resolve(ObjectStoreFloor.MARKER), twinDir.resolve(ObjectStoreFloor.MARKER));
      try (var twin = floor(heap, twinDir).open()) {
        writer.documentStore().put("k1", "committed by the writer");
        writer.commit();
        twin.documentStore().put("k2", "from the restored marker");
        assertThatThrownBy(twin::commit).hasMessageContaining("another writer");
        closeStores(twin);
      }
      closeStores(writer);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k1")).contains("committed by the writer");
      assertThat(fresh.documentStore().get("k2")).isEmpty();
      closeStores(fresh);
    }
  }

  private static long vectorsCurrent(StorageBackend backend) throws IOException {
    var bytes = backend.get("scopes/acme-jordan/vectors/CURRENT");
    return bytes == null ? -1 : ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong();
  }

  private static void awaitVectorsCurrentAtLeast(StorageBackend backend, long generation)
      throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (vectorsCurrent(backend) < generation) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("vectors generation " + generation + " never shipped");
      }
      Thread.sleep(20);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  /** A real backend with switchable faults. */
  static final class Faults implements StorageBackend, java.io.Closeable {
    private final StorageBackend delegate;
    int closes;
    boolean failClose;
    volatile boolean down;
    volatile boolean throwAfterNextManifestPut;
    volatile boolean failNextManifestPutBeforeApplying;
    volatile int failManifestReads;
    volatile boolean applyNextManifestPutLate;
    private String lateKey;
    private byte[] lateValue;
    private String lateEtag;
    volatile boolean applyNextVectorCurrentLate;
    final java.util.concurrent.CountDownLatch vectorCurrentDelayed =
        new java.util.concurrent.CountDownLatch(1);
    private String lateVectorKey;
    private byte[] lateVectorValue;
    private String lateVectorEtag;
    private boolean lateVectorConditional;

    void finishLateVectorCurrent() throws IOException {
      if (lateVectorConditional) {
        delegate.conditionalPut(lateVectorKey, lateVectorValue, lateVectorEtag);
      } else {
        delegate.put(lateVectorKey, lateVectorValue);
      }
    }

    volatile long segmentPutDelayMillis;
    final List<String> overwrites = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.Set<String> written =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    Faults(StorageBackend delegate) {
      this.delegate = delegate;
    }

    @Override
    public void close() throws IOException {
      closes++;
      if (failClose) {
        throw new IOException("backend close failed");
      }
      if (delegate instanceof java.io.Closeable closeable) {
        closeable.close();
      }
    }

    private void up() throws IOException {
      if (down) {
        throw new IOException("the bucket is down");
      }
    }

    @Override
    public void put(String key, byte[] value) throws IOException {
      up();
      if (key.endsWith("/vectors/CURRENT") && applyNextVectorCurrentLate) {
        applyNextVectorCurrentLate = false;
        lateVectorKey = key;
        lateVectorValue = value.clone();
        vectorCurrentDelayed.countDown();
        throw new IOException("vector CURRENT request timed out but can still land");
      }
      if (key.contains("/segments/") && segmentPutDelayMillis > 0) {
        try {
          Thread.sleep(segmentPutDelayMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      if (!key.contains("/vectors/") && !written.add(key)) {
        overwrites.add(key);
      }
      delegate.put(key, value);
    }

    @Override
    public byte[] get(String key) throws IOException {
      up();
      return delegate.get(key);
    }

    @Override
    public StoredValue getWithEtag(String key) throws IOException {
      up();
      if (key.endsWith("MANIFEST") && failManifestReads > 0) {
        failManifestReads--;
        throw new IOException("read timed out");
      }
      return delegate.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
      up();
      return delegate.getRange(key, offset, length);
    }

    @Override
    public List<String> list(String prefix) throws IOException {
      up();
      return delegate.list(prefix);
    }

    @Override
    public void delete(String key) throws IOException {
      up();
      delegate.delete(key);
    }

    @Override
    public ConditionalPutResult conditionalPut(String key, byte[] value, String expectedEtag)
        throws IOException {
      up();
      if (key.endsWith("/vectors/CURRENT") && applyNextVectorCurrentLate) {
        applyNextVectorCurrentLate = false;
        lateVectorKey = key;
        lateVectorValue = value.clone();
        lateVectorEtag = expectedEtag;
        lateVectorConditional = true;
        vectorCurrentDelayed.countDown();
        throw new IOException("vector CURRENT request timed out but can still land");
      }
      if (key.endsWith("MANIFEST") && lateKey != null) {
        delegate.conditionalPut(lateKey, lateValue, lateEtag); // the delayed request lands
        lateKey = null;
      }
      if (key.endsWith("MANIFEST") && applyNextManifestPutLate) {
        applyNextManifestPutLate = false;
        lateKey = key;
        lateValue = value;
        lateEtag = expectedEtag;
        throw new IOException("read timed out (the request is still in flight)");
      }
      if (key.endsWith("MANIFEST") && failNextManifestPutBeforeApplying) {
        failNextManifestPutBeforeApplying = false;
        throw new IOException("connection reset before the put was sent");
      }
      var result = delegate.conditionalPut(key, value, expectedEtag);
      if (key.endsWith("MANIFEST") && throwAfterNextManifestPut && result.succeeded()) {
        throwAfterNextManifestPut = false;
        throw new IOException("read timed out (the put was applied)");
      }
      return result;
    }
  }
}
