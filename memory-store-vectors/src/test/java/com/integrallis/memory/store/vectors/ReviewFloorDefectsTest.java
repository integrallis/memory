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

import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The four defects an adversarial review of #455 found, each as its fault-injection test. */
class ReviewFloorDefectsTest {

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

  /** Zombie writer: B's failed commit overwrites A's committed generations/N descriptor. */
  @Test
  void zombieWriterMustNotCorruptTheCommittedGeneration() throws Exception {
    var backend = new HeapStorageBackend();
    try (var a = floor(backend, dir.resolve("a")).open()) {
      a.documentStore().put("k", "from a");
      a.commit();
      try (var b = floor(backend, dir.resolve("b")).open()) {
        a.documentStore().put("k2", "from a again");
        a.commit(); // generation 1, by A
        b.documentStore().put("k3", "from b");
        try {
          b.commit(); // refused, but only after writing generations/1
        } catch (IllegalStateException expected) {
          // refused as designed
        }
        closeStores(b);
      }
      closeStores(a);
    }
    try (var fresh = floor(backend, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k2")).contains("from a again");
      closeStores(fresh);
    }
  }

  /** CAS applied, response lost (IOException): the retry must not corrupt the landed generation. */
  @Test
  void lostCasResponseMustNotCorruptTheFloor() throws Exception {
    var heap = new HeapStorageBackend();
    var lossy = new LossyBackend(heap, Mode.THROW_AFTER_APPLY);
    try (var a = floor(lossy, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit(); // gen 0
      a.documentStore().put("k2", "two");
      lossy.armed = true;
      try {
        a.commit(); // gen 1 lands, caller sees IOException
      } catch (RuntimeException expected) {
        // timeout after apply
      }
      a.documentStore().put("k3", "three");
      try {
        a.commit(); // retry
      } catch (RuntimeException ignored) {
        // whatever it does
      }
      closeStores(a);
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k2")).contains("two");
      closeStores(fresh);
    }
  }

  /** CAS applied, SDK retry answers 412: the floor must not declare a phantom second writer. */
  @Test
  void retried412AfterAppliedCasMustNotStopTheFloorForever() throws Exception {
    var heap = new HeapStorageBackend();
    var lossy = new LossyBackend(heap, Mode.FALSE_AFTER_APPLY);
    try (var a = floor(lossy, dir.resolve("a")).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      a.documentStore().put("k2", "two");
      lossy.armed = true;
      try {
        a.commit();
      } catch (RuntimeException expected) {
        // phantom conflict
      }
      a.documentStore().put("k3", "three");
      a.commit(); // must succeed: there is no other writer
      closeStores(a);
    }
  }

  /**
   * Power loss: the bucket holds bytes the local (un-fsynced) log lost, the marker survived. The
   * reopen must not ship the shorter log as the new truth.
   */
  @Test
  void shorterLocalLogMustNotReplaceTheFloor() throws Exception {
    var heap = new HeapStorageBackend();
    var local = dir.resolve("a");
    long before;
    try (var a = floor(heap, local).open()) {
      a.documentStore().put("k1", "one");
      a.commit();
      before = java.nio.file.Files.size(local.resolve("memories.log"));
      a.documentStore().put("k2", "two acknowledged and committed");
      a.commit();
      closeStores(a);
    }
    try (var ch = FileChannel.open(local.resolve("memories.log"), StandardOpenOption.WRITE)) {
      ch.truncate(before); // the page cache never reached the disk
    }
    try (var a = floor(heap, local).open()) {
      a.commit();
      closeStores(a);
    } catch (IllegalStateException refused) {
      return; // refusing is acceptable
    }
    try (var fresh = floor(heap, dir.resolve("fresh")).open()) {
      assertThat(fresh.documentStore().get("k2")).contains("two acknowledged and committed");
      closeStores(fresh);
    }
  }

  enum Mode {
    THROW_AFTER_APPLY,
    FALSE_AFTER_APPLY
  }

  private static final class LossyBackend implements StorageBackend {
    private final StorageBackend d;
    private final Mode mode;
    volatile boolean armed;

    LossyBackend(StorageBackend d, Mode mode) {
      this.d = d;
      this.mode = mode;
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
      var r = d.conditionalPut(key, value, expectedEtag);
      if (armed && key.endsWith("MANIFEST") && r.succeeded()) {
        armed = false;
        if (mode == Mode.THROW_AFTER_APPLY) {
          throw new IOException("read timed out (the put was applied)");
        }
        return new ConditionalPutResult(false, null);
      }
      return r;
    }
  }
}
