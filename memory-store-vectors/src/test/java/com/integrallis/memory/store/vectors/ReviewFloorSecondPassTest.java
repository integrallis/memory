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

import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Second adversarial pass over PR #455 (head 2cefb709). Each test states the expected behaviour.
 */
class ReviewFloorSecondPassTest {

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

  /**
   * A conditional put times out client-side but the store applies it later (a delayed request). The
   * read-back sees the manifest unchanged and declares "did not land"; the delayed put then lands,
   * and the next attempt's CAS loses to this writer's own earlier attempt. The single writer must
   * not fence itself.
   */
  @Test
  void aDelayedApplyOfOurOwnAttemptMustNotFenceUs() throws Exception {
    var heap = new HeapStorageBackend();
    var backend = new DelayedApplyBackend(heap);
    try (var a = floor(backend, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      a.documentStore().put("k2", "two");
      backend.armed = true;
      try {
        a.commit(); // times out, read-back: unchanged, "did not land"
      } catch (RuntimeException expected) {
        // reported as not landed
      }
      a.documentStore().put("k3", "three");
      a.commit(); // the delayed put lands just before this CAS: must not be a second writer
      closeStores(a);
    }
  }

  /**
   * Compacting a log that is empty in the bucket records a compaction (length 0) that no commit
   * ever forgets, because the commit that follows does not "rebase" an empty chain. A later power
   * cut that loses the tail of that log is then taken for a compaction and shipped whole: D4 again.
   */
  @Test
  void aCompactionOfAnEmptyLogMustNotDisableTheShortLogRule() throws Exception {
    var heap = new HeapStorageBackend();
    var local = dir.resolve("a");
    long before;
    try (var a = floor(heap, local).open()) {
      a.documentStore().put("k", "v");
      a.commit(); // sessions log empty in the bucket
      a.sessionStore().compact(); // a purge pass compacts sessions on every pass
      a.commit();
      a.sessionStore().put("s1", "one");
      a.commit();
      before = Files.size(local.resolve("sessions.log"));
      a.sessionStore().put("s2", "two, committed to the bucket");
      a.commit();
      closeStores(a);
    }
    try (var ch = FileChannel.open(local.resolve("sessions.log"), StandardOpenOption.WRITE)) {
      ch.truncate(before); // the page cache never reached the disk
    }
    try (var a = floor(heap, local).open()) {
      a.commit();
      closeStores(a);
    } catch (IllegalStateException refused) {
      return; // refusing would be acceptable
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.sessionStore().get("s2")).contains("two, committed to the bucket");
      closeStores(fresh);
    }
  }

  /**
   * A compaction whose marker record never landed (the process died after the rename and before
   * onCompacted, or compacted() swallowed a marker IOException) that dropped the log's tail is a
   * strict prefix of the bucket's log, so the prefix rule "restores" the erased tail.
   */
  @Test
  void anUnrecordedTailCompactionMustNotBringErasedDataBack() throws Exception {
    var heap = new HeapStorageBackend();
    var local = dir.resolve("a");
    var a = floor(heap, local).lockLocalCache(false).open();
    a.documentStore().put("a1", "kept");
    a.documentStore().put("zsecret", "erased subject");
    a.commit(); // the bucket holds the secret (before any purge, as documented)
    a.documentStore().delete("zsecret");
    closeStores(a); // the process dies: no commit, no floor close
    try (var raw = new FileDocumentStore(local.resolve("memories.log"))) {
      raw.compact(); // the compaction landed; its record in the marker did not
    }
    try (var reopened = floor(heap, local).lockLocalCache(false).open()) {
      assertThat(reopened.documentStore().get("zsecret")).isEmpty();
      closeStores(reopened);
    } catch (IllegalStateException refused) {
      // refusing is not a leak, but it is refused until an operator moves the log aside
      throw new AssertionError("refused: " + refused.getMessage(), refused);
    }
  }

  /**
   * Two compactions around one commit: the commit read the first compaction's output; the second
   * compaction (dropping the tail) records itself while the upload is in flight; adopting the
   * commit forgets the record of the SECOND compaction. A crash before the next commit then
   * restores the erased tail from the bucket.
   */
  @Test
  void aCompactionDuringAnUploadMustStayRecorded() throws Exception {
    var heap = new HeapStorageBackend();
    var slow = new GatedBackend(heap);
    var local = dir.resolve("a");
    var a = floor(slow, local).lockLocalCache(false).open();
    a.documentStore().put("a1", "kept");
    a.documentStore().put("zsecret", "erased subject");
    a.commit();
    a.documentStore().compact(); // compaction 1: recorded
    var gate = new CountDownLatch(1);
    slow.gate = gate;
    slow.entered = new CountDownLatch(1);
    var committer = new Thread(a::commit);
    committer.start(); // reads compaction 1's output, then blocks uploading it
    assertThat(slow.entered.await(10, TimeUnit.SECONDS)).isTrue();
    a.documentStore().delete("zsecret");
    a.documentStore().compact(); // compaction 2: drops the tail, records itself
    gate.countDown();
    committer.join(10_000);
    closeStores(a); // the process dies before the next commit
    try (var reopened = floor(heap, local).lockLocalCache(false).open()) {
      assertThat(reopened.documentStore().get("zsecret")).isEmpty();
      closeStores(reopened);
    } catch (IllegalStateException refused) {
      throw new AssertionError("refused: " + refused.getMessage(), refused);
    }
  }

  /**
   * lag() counts from the last successful commit, so after an idle period a healthy commit in
   * flight reports the whole idle time as lag (readiness DOWN past max-lag on a healthy bucket).
   */
  @Test
  void lagMustNotCountIdleTimeWhileAHealthyCommitIsInFlight() throws Exception {
    var heap = new HeapStorageBackend();
    var slow = new GatedBackend(heap);
    try (var a = floor(slow, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      Thread.sleep(1_500); // idle, nothing to ship: lag is 0
      assertThat(a.lag()).isEqualTo(Duration.ZERO);
      a.documentStore().put("k2", "two");
      var gate = new CountDownLatch(1);
      slow.gate = gate;
      slow.entered = new CountDownLatch(1);
      var committer = new Thread(a::commit);
      committer.start();
      assertThat(slow.entered.await(10, TimeUnit.SECONDS)).isTrue();
      var lag = a.lag(); // the write is milliseconds old
      gate.countDown();
      committer.join(10_000);
      assertThat(lag).isLessThan(Duration.ofMillis(1_000));
      closeStores(a);
    }
  }

  // ------------------------------------------------------------------ backends

  private abstract static class Wrapping implements StorageBackend {
    final StorageBackend d;

    Wrapping(StorageBackend d) {
      this.d = d;
    }

    @Override
    public void put(String key, byte[] value) throws IOException {
      d.put(key, value);
    }

    @Override
    public byte[] get(String key) throws IOException {
      return d.get(key);
    }

    @Override
    public StoredValue getWithEtag(String key) throws IOException {
      return d.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
      return d.getRange(key, offset, length);
    }

    @Override
    public List<String> list(String prefix) throws IOException {
      return d.list(prefix);
    }

    @Override
    public void delete(String key) throws IOException {
      d.delete(key);
    }

    @Override
    public ConditionalPutResult conditionalPut(String key, byte[] value, String expectedEtag)
        throws IOException {
      return d.conditionalPut(key, value, expectedEtag);
    }
  }

  /** Throws on the armed CAS without applying it, then applies it just before the next CAS. */
  private static final class DelayedApplyBackend extends Wrapping {
    volatile boolean armed;
    private byte[] delayedValue;
    private String delayedEtag;
    private String delayedKey;

    DelayedApplyBackend(StorageBackend d) {
      super(d);
    }

    @Override
    public synchronized ConditionalPutResult conditionalPut(
        String key, byte[] value, String expectedEtag) throws IOException {
      if (armed && key.endsWith("MANIFEST")) {
        armed = false;
        delayedKey = key;
        delayedValue = value;
        delayedEtag = expectedEtag;
        throw new IOException("read timed out (the request is still in flight)");
      }
      if (delayedKey != null && key.equals(delayedKey)) {
        d.conditionalPut(delayedKey, delayedValue, delayedEtag); // the delayed request lands
        delayedKey = null;
      }
      return d.conditionalPut(key, value, expectedEtag);
    }
  }

  /** Blocks the first segment put after a gate is set until the gate opens. */
  private static final class GatedBackend extends Wrapping {
    volatile CountDownLatch gate;
    volatile CountDownLatch entered;

    GatedBackend(StorageBackend d) {
      super(d);
    }

    @Override
    public void put(String key, byte[] value) throws IOException {
      var g = gate;
      if (g != null && key.contains("/segments/")) {
        gate = null;
        entered.countDown();
        try {
          g.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      d.put(key, value);
    }
  }
}
