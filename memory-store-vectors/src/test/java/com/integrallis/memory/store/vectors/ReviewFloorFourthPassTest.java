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
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fourth adversarial pass over PR #455 (head 64ce20a0). */
class ReviewFloorFourthPassTest {

  @TempDir Path dir;

  private static ObjectStoreFloor.Builder floor(StorageBackend backend, Path local) {
    return ObjectStoreFloor.builder(backend, "scopes/acme-jordan", local)
        .commitInterval(Duration.ZERO)
        .retryWithBackoff(false);
  }

  /**
   * Two unresolved attempts, then a crash. Attempt P1 times out still in flight; its read-back sees
   * the manifest unchanged. Attempt P2 replaces it as the marker's only "pending" line and fails
   * before sending; the process dies. P1 (expecting the same etag as P2) then lands. The marker has
   * forgotten P1, so the reopened directory treats its own commit as another writer's.
   */
  @Test
  void anEarlierUnresolvedAttemptLandingAfterARestartIsStillOurs() throws Exception {
    var heap = new HeapStorageBackend();
    var net = new Net(heap);
    var local = dir.resolve("a");
    var a = floor(net, local).open();
    a.documentStore().put("k1", "one");
    a.commit();
    a.documentStore().put("k2", "two");
    net.mode = Net.Mode.HOLD; // P1: in flight, the caller gives up
    try {
      a.commit();
    } catch (RuntimeException expected) {
      // "did not land (the manifest is unchanged)"
    }
    a.documentStore().put("k3", "three");
    net.mode = Net.Mode.RESET; // P2: refused before it was sent
    try {
      a.commit();
    } catch (RuntimeException expected) {
      // unchanged again
    }
    a.abandon(); // the process dies
    net.landHeld(); // P1 lands late: same etag, the manifest never moved

    try (var reopened = floor(heap, local).open()) {
      reopened.documentStore().put("k4", "four");
      reopened.commit(); // must not fence itself: P1 was this directory's
      reopened.abandon();
    } catch (IllegalStateException e) {
      throw new AssertionError(
          "this directory's own landed attempt was refused: " + e.getMessage(), e);
    }
  }

  private static final class Net implements StorageBackend {
    enum Mode {
      PASS,
      HOLD,
      RESET
    }

    private final StorageBackend d;
    volatile Mode mode = Mode.PASS;
    private String heldKey;
    private byte[] heldValue;
    private String heldEtag;

    Net(StorageBackend d) {
      this.d = d;
    }

    synchronized void landHeld() throws IOException {
      var r = d.conditionalPut(heldKey, heldValue, heldEtag);
      assertThat(r.succeeded()).as("the held attempt lands").isTrue();
    }

    @Override
    public synchronized ConditionalPutResult conditionalPut(
        String key, byte[] value, String expectedEtag) throws IOException {
      if (key.endsWith("MANIFEST") && mode != Mode.PASS) {
        var m = mode;
        mode = Mode.PASS;
        if (m == Mode.HOLD) {
          heldKey = key;
          heldValue = value;
          heldEtag = expectedEtag;
          throw new IOException("read timed out (still in flight)");
        }
        throw new IOException("connection reset before the put was sent");
      }
      return d.conditionalPut(key, value, expectedEtag);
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
  }
}
