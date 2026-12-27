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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Dream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SelectedErasurePurgeTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "channel");
  private static final Principal OPERATOR = Principal.user("channel", "acme");
  private static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(AT, ZoneOffset.UTC);
  private static final Embedder EMBEDDER =
      new Embedder() {
        public int dimension() {
          return 2;
        }

        public float[] embed(String text) {
          return new float[] {1, 0};
        }
      };

  private static Memory.Builder builder() {
    return Memory.builder().embedder(EMBEDDER).clock(CLOCK).purgeScheduling(false);
  }

  private static void seed(Memory memory) {
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                "selected",
                SCOPE,
                MemoryType.SEMANTIC,
                "Willowglass private",
                Map.of("author", "dana"),
                AT),
            new float[] {1, 0});
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                "kept",
                SCOPE,
                MemoryType.SEMANTIC,
                "Silvermeadow kept",
                Map.of("author", "tom"),
                AT),
            new float[] {0, 1});
  }

  private static void erase(Memory memory) {
    memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "request");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"stage", "save", "update"})
  void aPurgedRecordCannotBeWrittenBackThroughSessionStaging(String path) {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      erase(memory);
      memory.purgePending();
      var scope = SCOPE.withSession("fresh-thread");
      memory.append(OPERATOR, scope, MemoryMessage.user("new conversation", AT));
      var kept =
          MemoryRecord.create("fresh", SCOPE, MemoryType.SEMANTIC, "new candidate", Map.of(), AT);
      memory.sessions().stage(scope, kept, AT);
      var before = new java.util.TreeMap<String, String>();
      sessions.keysWithPrefix("").forEach(key -> before.put(key, sessions.get(key).orElseThrow()));
      var erased =
          MemoryRecord.create(
              "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT);
      var held = memory.sessions().get(scope, AT).orElseThrow();
      var replacement = held.withoutStaged(java.util.Set.of("fresh")).stage(erased);
      assertThatThrownBy(
              () -> {
                switch (path) {
                  case "stage" -> memory.sessions().stage(scope, erased, AT);
                  case "save" -> memory.sessions().save(replacement);
                  case "update" -> memory.sessions().update(scope, AT, previous -> replacement);
                  default -> throw new AssertionError(path);
                }
              })
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("erased");
      var after = new java.util.TreeMap<String, String>();
      sessions.keysWithPrefix("").forEach(key -> after.put(key, sessions.get(key).orElseThrow()));
      assertThat(after).isEqualTo(before);
      assertThat(memory.sessions().get(scope, AT).orElseThrow().staged()).containsExactly(kept);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void restoredSessionCopiesOfSelectedRecordsStayHiddenAndArePurged(boolean resume) {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      var scope = SCOPE.withSession("old-thread");
      memory.append(OPERATOR, scope, MemoryMessage.user("surviving conversation", AT));
      var selected =
          MemoryRecord.create(
              "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT);
      var kept =
          MemoryRecord.create(
              "fresh", SCOPE, MemoryType.SEMANTIC, "surviving candidate", Map.of(), AT);
      memory.sessions().stage(scope, selected, AT);
      memory.sessions().stage(scope, kept, AT);
      var backup = new java.util.TreeMap<String, String>();
      sessions
          .keysWithPrefix("wm\u001f")
          .forEach(key -> backup.put(key, sessions.get(key).orElseThrow()));
      assertThat(backup).hasSize(1);
      memory.sessions().delete(scope, AT);
      erase(memory);
      memory.purgePending();
      backup.forEach(sessions::put);
      if (resume) {
        memory.erasurePurge().resume();
        memory.purgePending();
        assertThat(sessions.keysWithPrefix("").stream().map(key -> sessions.get(key).orElseThrow()))
            .noneMatch(value -> value.contains("Willowglass private"));
        assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
      }
      var restored = memory.sessions().get(scope, AT).orElseThrow();
      assertThat(restored.staged()).containsExactly(kept);
      assertThat(restored.messages())
          .extracting(MemoryMessage::content)
          .containsExactly("surviving conversation");
    }
  }

  @Test
  void failedCompactionNeverCertifiesPurgedAndRecoveryKeepsOtherRecords() {
    try (var memory = builder().build()) {
      seed(memory);
      var fail = new AtomicBoolean(true);
      memory
          .erasurePurge()
          .addStep(
              "fault injection",
              () -> {
                if (fail.get()) {
                  throw new IllegalStateException("injected compaction failure");
                }
              });
      erase(memory);
      assertThatThrownBy(memory::purgePending).isInstanceOf(IllegalStateException.class);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThat(memory.engine().records(SCOPE))
          .extracting(MemoryRecord::id)
          .containsExactly("kept");
      fail.set(false);
      var purged = memory.purgePending();
      assertThat(purged).hasSize(1);
      assertThat(purged.getFirst().purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      assertThat(purged.getFirst().selection().orElseThrow().recordIds())
          .containsExactly("selected");
      fail.set(true);
      memory.erasurePurge().resume();
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .as("failed physical revalidation cannot retain an old PURGED claim")
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  @Test
  void wholeSegmentOnlyExtensionsAreRefusedBeforeTheirGuardOrDeletionRuns() {
    try (var memory = builder().build()) {
      seed(memory);
      var ran = new AtomicBoolean();
      memory
          .erasurePurge()
          .addRestoreGuard(
              e -> {
                ran.set(true);
                return 0;
              });
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(ran).isFalse();
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(memory.engine().records(SCOPE)).hasSize(2);
    }
  }

  @Test
  void sessionStateRefusesWithoutErasingTheSessionOrRecords() {
    try (var memory = builder().build()) {
      seed(memory);
      memory.append(OPERATOR, SCOPE.withSession("thread"), MemoryMessage.user("kept session", AT));
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(memory.engine().records(SCOPE)).hasSize(2);
      assertThat(memory.session(OPERATOR, SCOPE.withSession("thread"))).isPresent();
    }
  }

  @Test
  @Timeout(15)
  void aDreamAlreadyReadingSelectedDataCannotPublishAfterErasure() throws Exception {
    var read = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    Dream dream =
        (scope, generation, transcripts) -> {
          read.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS)) {
              throw new AssertionError("dream was not released");
            }
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
          }
          return Dream.noop(CLOCK).propose(scope, generation, transcripts);
        };
    try (var memory = builder().dream(dream).build();
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      seed(memory);
      var job = executor.submit(() -> memory.dreaming().runNow(SCOPE));
      try {
        assertThat(read.await(5, TimeUnit.SECONDS)).isTrue();
        erase(memory);
      } finally {
        release.countDown();
      }
      assertThatThrownBy(() -> job.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThat(memory.dreaming().proposals(SCOPE)).isEmpty();
      assertThat(memory.engine().records(SCOPE))
          .extracting(MemoryRecord::id)
          .containsExactly("kept");
    }
  }

  @Test
  void proposalsAlreadyHeldAreDroppedAndNewOnesRemainAfterResume() {
    try (var memory = builder().dream(Dream.noop(CLOCK)).build()) {
      seed(memory);
      var old = memory.dreaming().runNow(SCOPE);
      assertThat(memory.dreaming().proposal(old.id())).isPresent();
      erase(memory);
      assertThat(memory.dreaming().proposal(old.id())).isEmpty();
      var fresh = memory.dreaming().runNow(SCOPE);
      memory.erasurePurge().resume();
      assertThat(memory.dreaming().proposal(fresh.id())).isPresent();
    }
  }
}
