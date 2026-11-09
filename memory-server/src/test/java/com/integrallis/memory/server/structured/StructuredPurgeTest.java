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
package com.integrallis.memory.server.structured;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.security.Principal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: the erasure purge's {@code structured.log} step. A failed compaction leaves the previous
 * log intact, so it neither marks the storage failed nor stops a later purge from succeeding; and
 * the purge does not hold the sessions' monitor, so a session lookup during the rewrite returns at
 * once.
 */
class StructuredPurgeTest {

  @TempDir Path directory;

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  private StructuredSessions open() throws Exception {
    var account =
        new StructuredServerSettings.Account(
            "a".repeat(64), "owner", "tenant", Set.of("subject", "other"));
    var policy =
        Map.<String, Object>of(
            "writers", List.of("owner"), "resolvers", List.of("owner"), "cardinality", "one");
    return new StructuredSessions(
        new StructuredServerSettings(
            directory.toString(), Map.of("address", policy), List.of(account)),
        EMBEDDER);
  }

  private static final Principal SUBJECT = Principal.user("subject", "tenant");
  private static final Principal OTHER = Principal.user("other", "tenant");

  @Test
  void aFailedCompactionDoesNotLatchAndTheNextPurgeSucceeds() throws Exception {
    try (var sessions = open()) {
      sessions.session(SUBJECT, "tenant", "subject");
      var blocker = directory.resolve("structured.log.compact");
      Files.createDirectories(blocker);
      Files.writeString(blocker.resolve("occupied"), "x");

      assertThatThrownBy(sessions::purge).isInstanceOf(java.io.UncheckedIOException.class);

      // Not latched: the store still serves, and the next purge, once the cause is gone, succeeds.
      assertThat(sessions.session(OTHER, "tenant", "other")).isNotNull();
      Files.delete(blocker.resolve("occupied"));
      Files.delete(blocker);
      sessions.purge();
      assertThat(sessions.documents().compactions()).isEqualTo(1);
    }
  }

  @Test
  void aSessionLookupDuringThePurgeDoesNotWaitForIt() throws Exception {
    var lookup = Executors.newSingleThreadExecutor();
    try (var sessions = open()) {
      sessions.session(SUBJECT, "tenant", "subject");
      var looked = new boolean[1];
      sessions
          .documents()
          .compactionHooks(
              () -> {
                try {
                  looked[0] =
                      lookup
                              .submit(() -> sessions.session(OTHER, "tenant", "other"))
                              .get(5, TimeUnit.SECONDS)
                          != null;
                } catch (Exception e) {
                  throw new AssertionError("a session lookup waited for the purge", e);
                }
              },
              () -> {});

      sessions.purge();

      assertThat(looked[0]).isTrue();
    } finally {
      lookup.shutdownNow();
    }
  }
}
