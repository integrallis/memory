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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Third adversarial pass over PR #455 (head 3a2c127f). */
class ReviewFloorThirdPassTest {

  @TempDir Path dir;

  private static ObjectStoreFloor.Builder floor(StorageBackend backend, Path local) {
    return ObjectStoreFloor.builder(backend, "scopes/acme-jordan", local)
        .commitInterval(Duration.ZERO)
        .retryWithBackoff(false);
  }

  /**
   * Failover: machine A crashes holding a compaction it never shipped (local incarnation 1, bucket
   * incarnation 0). The operator restores on machine B, which commits more writes (still
   * incarnation 0). When A comes back, "local incarnation higher: ship whole" discards everything B
   * committed. A's compaction is of an older generation than the bucket's; it must be refused.
   */
  @Test
  void aStaleDirectoryWithAnUnshippedCompactionMustNotOverwriteALaterWritersCommits()
      throws Exception {
    var heap = new HeapStorageBackend();
    var a = floor(heap, dir.resolve("a")).open();
    a.documentStore().put("k1", "one");
    a.commit();
    a.documentStore().compact(); // incarnation 1, never shipped
    a.abandon(); // machine A dies

    try (var b = floor(heap, dir.resolve("b")).open()) { // failover restore
      b.documentStore().put("k2", "committed by B after the failover");
      b.commit();
      b.documentStore().close();
      b.sessionStore().close();
      b.attachmentStore().close();
      b.erasureLedger().close();
    }

    try (var back = floor(heap, dir.resolve("a")).open()) { // machine A comes back
      back.commit();
      back.abandon();
    } catch (IllegalStateException refused) {
      return; // refusing is the right answer
    }
    var fresh = floor(heap, dir.resolve("fresh")).open();
    try {
      assertThat(fresh.documentStore().get("k2")).contains("committed by B after the failover");
    } finally {
      fresh.abandon();
    }
  }

  /**
   * Two processes with the same writer id (a copied data directory, marker included). "Any attempt
   * by our writer is ours" makes the loser resync onto the winner's generation and then ship its
   * own log whole over it, instead of fencing.
   */
  @Test
  void aCopiedDataDirectoryMustFenceNotMerge() throws Exception {
    var heap = new HeapStorageBackend();
    var a = floor(heap, dir.resolve("a")).open();
    a.documentStore().put("k0", "base");
    a.commit();
    a.abandon();
    copyTree(dir.resolve("a"), dir.resolve("b")); // same marker, same writer id

    var first = floor(heap, dir.resolve("a")).open();
    var second = floor(heap, dir.resolve("b")).open();
    try {
      first.documentStore().put("ka", "committed by the original");
      first.commit();
      second.documentStore().put("kb", "from the copy");
      try {
        second.commit();
      } catch (IllegalStateException fenced) {
        assertThat(fenced.getMessage()).contains("another writer");
        return;
      }
      // Not fenced: the original's committed write must at least survive.
      var fresh = floor(heap, dir.resolve("fresh")).open();
      try {
        assertThat(fresh.documentStore().get("ka"))
            .as("the copy was not fenced, and the original's committed write")
            .contains("committed by the original");
      } finally {
        fresh.abandon();
      }
      throw new AssertionError("a copied data directory (same writer id) was not fenced");
    } finally {
      first.abandon();
      second.abandon();
    }
  }

  private static void copyTree(Path from, Path to) throws Exception {
    try (Stream<Path> files = Files.walk(from)) {
      for (var source : files.toList()) {
        var target = to.resolve(from.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(target);
        } else if (!source.getFileName().toString().equals("writer.lock")) {
          Files.copy(source, target);
        }
      }
    }
  }
}
