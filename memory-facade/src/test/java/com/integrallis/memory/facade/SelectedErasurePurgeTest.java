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
  @org.junit.jupiter.params.provider.ValueSource(strings = {"read", "resume"})
  void restoredOpaqueTaskStatusCannotExposeErasedTextOrRemainCertifiedPurged(String path) {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      var task = SCOPE.withSession("old-task");
      memory
          .sessions()
          .serialized(
              task,
              () -> {
                memory
                    .sessions()
                    .recordSettled(
                        com.integrallis.memory.api.model.WorkingMemory.create(task, AT)
                            .withData("task", "settled")
                            .withData("task.reason", "Willowglass private"),
                        java.time.Duration.ofHours(24),
                        java.util.Map.of());
                return null;
              });
      assertThat(memory.sessions().settled(task).orElseThrow().data())
          .containsEntry("task.reason", "Willowglass private");
      var backup = new java.util.TreeMap<String, String>();
      sessions
          .keysWithPrefix("wm-settled")
          .forEach(
              key -> {
                backup.put(key, sessions.get(key).orElseThrow());
                sessions.delete(key);
              });
      assertThat(backup).hasSize(1);
      erase(memory);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      backup.forEach(sessions::put);
      if (path.equals("resume")) memory.erasurePurge().resume();
      assertThatThrownBy(() -> memory.sessions().settled(task))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .serialized(
                          task,
                          () -> {
                            memory
                                .sessions()
                                .recordSettled(
                                    com.integrallis.memory.api.model.WorkingMemory.create(task, AT)
                                        .withData("task.reason", "attempted replacement"),
                                    java.time.Duration.ofHours(24),
                                    java.util.Map.of());
                            return null;
                          }))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(sessions.get(backup.firstKey())).contains(backup.get(backup.firstKey()));
      assertThatThrownBy(memory::purgePending).isInstanceOf(RuntimeException.class);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  @Test
  void aNewTaskCanSettleAfterErasureAndRemainsReadableAfterRestore() {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      erase(memory);
      memory.purgePending();
      String taskId;
      try (var task = memory.openTask(OPERATOR, SCOPE, TaskOptions.defaults())) {
        taskId = task.id();
        task.fail("fresh work failed independently");
      }
      assertThat(memory.taskStatus(OPERATOR, SCOPE, taskId).orElseThrow().reason())
          .hasValueSatisfying(
              reason -> assertThat(reason).contains("fresh work failed independently"));
      memory.erasurePurge().resume();
      assertThat(memory.taskStatus(OPERATOR, SCOPE, taskId).orElseThrow().state())
          .isEqualTo(TaskStatus.State.SETTLED);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void legacyOpaqueStatusIsRefusedButAnotherPartitionRemainsReadable() {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      erase(memory);
      memory.purgePending();
      var same = SCOPE.withSession("legacy-task");
      var outside = MemoryScope.of("outside", "channel").withSession("legacy-task");
      for (var scope : java.util.List.of(same, outside)) {
        var key = "wm-settled" + '\u001f' + scope.segmentKey() + '\u001f' + "legacy-task";
        sessions.put(
            key,
            com.integrallis.memory.core.codec.WorkingMemoryCodec.encode(
                com.integrallis.memory.api.model.WorkingMemory.create(scope, AT)
                    .withData("task", "settled")
                    .withData("task.reason", "Willowglass private")));
      }
      assertThat(memory.sessions().settled(outside).orElseThrow().data())
          .containsEntry("task.reason", "Willowglass private");
      assertThatThrownBy(() -> memory.sessions().settled(same))
          .isInstanceOf(UnsupportedOperationException.class);
      memory.erase(OPERATOR, SCOPE, "whole-partition-recovery");
      memory.purgePending();
      assertThat(memory.sessions().settled(same)).isEmpty();
      assertThat(memory.sessions().settled(outside)).isPresent();
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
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
      memory.sessions().stage(scope, kept, AT, java.util.Map.of());
      var before = new java.util.TreeMap<String, String>();
      sessions.keysWithPrefix("").forEach(key -> before.put(key, sessions.get(key).orElseThrow()));
      var erased =
          MemoryRecord.create(
              "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT);
      var held = memory.sessions().get(scope, AT).orElseThrow();
      var replacement = held.withoutStaged(java.util.Set.of("fresh")).stage(erased);
      var discards = memory.sessionDiscards();
      assertThatThrownBy(
              () -> {
                switch (path) {
                  case "stage" -> memory.sessions().stage(scope, erased, AT, java.util.Map.of());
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
      assertThat(memory.sessionDiscards()).isEqualTo(discards);
      assertThat(memory.sessions().get(scope, AT).orElseThrow().staged()).containsExactly(kept);
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"read", "resume", "purge"})
  void restoredSessionCopiesOfSelectedRecordsStayHiddenAndArePurged(String mode) {
    var sessions = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    var documents = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).documentStore(documents).build()) {
      seed(memory);
      var recordBackup = new java.util.TreeMap<String, String>();
      documents
          .keysWithPrefix("")
          .forEach(
              key -> {
                var value = documents.get(key).orElseThrow();
                if (value.contains("Willowglass private")) recordBackup.put(key, value);
              });
      assertThat(recordBackup).isNotEmpty();
      var scope = SCOPE.withSession("old-thread");
      memory.append(OPERATOR, scope, MemoryMessage.user("surviving conversation", AT));
      var selected =
          MemoryRecord.create(
              "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT);
      var kept =
          MemoryRecord.create(
              "fresh", SCOPE, MemoryType.SEMANTIC, "surviving candidate", Map.of(), AT);
      memory.sessions().stage(scope, selected, AT, java.util.Map.of());
      memory.sessions().stage(scope, kept, AT, java.util.Map.of());
      var backup = new java.util.TreeMap<String, String>();
      sessions
          .keysWithPrefix("wm\u001f")
          .forEach(key -> backup.put(key, sessions.get(key).orElseThrow()));
      assertThat(backup).hasSize(1);
      memory.sessions().delete(scope, AT);
      erase(memory);
      if (!mode.equals("purge")) memory.purgePending();
      backup.forEach(sessions::put);
      recordBackup.forEach(documents::put);
      if (!mode.equals("read")) {
        if (mode.equals("resume")) memory.erasurePurge().resume();
        memory.purgePending();
        assertThat(sessions.keysWithPrefix("").stream().map(key -> sessions.get(key).orElseThrow()))
            .noneMatch(value -> value.contains("Willowglass private"));
        assertThat(
                documents.keysWithPrefix("").stream().map(key -> documents.get(key).orElseThrow()))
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"read", "resume", "purge"})
  void aRestoredChainCannotExposeAnErasedRecordsIndirectCopy(String mode) {
    var documents = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(documents).build()) {
      seed(memory);
      var scope = SCOPE.withSession("chain");
      memory.append(OPERATOR, scope, MemoryMessage.user("surviving conversation", AT));
      var held = memory.sessions().get(scope, AT).orElseThrow();
      for (var edge : Map.of("middle", "selected", "leaf", "middle").entrySet()) {
        held =
            held.stage(
                MemoryRecord.create(
                    edge.getKey(),
                    SCOPE,
                    MemoryType.SEMANTIC,
                    "Willowglass private " + edge.getKey(),
                    Map.of("derivedFrom", edge.getValue()),
                    AT));
      }
      held =
          held.stage(
              MemoryRecord.create(
                  "independent",
                  SCOPE,
                  MemoryType.SEMANTIC,
                  "surviving candidate",
                  Map.of("derivedFrom", "external-document"),
                  AT));
      memory.sessions().save(held);
      var backup = new java.util.TreeMap<String, String>();
      documents
          .keysWithPrefix("wm\u001f")
          .forEach(key -> backup.put(key, documents.get(key).orElseThrow()));
      memory.sessions().delete(scope, AT);
      erase(memory);
      if (!mode.equals("purge")) memory.purgePending();
      backup.forEach(documents::put);
      if (!mode.equals("read")) {
        if (mode.equals("resume")) memory.erasurePurge().resume();
        memory.purgePending();
      }
      assertThat(memory.sessions().get(scope, AT).orElseThrow().staged())
          .extracting(MemoryRecord::id)
          .containsExactly("independent");
      if (!mode.equals("read")) {
        assertThat(
                documents.keysWithPrefix("").stream().map(key -> documents.get(key).orElseThrow()))
            .noneMatch(value -> value.contains("Willowglass private"));
      }
    }
  }

  @Test
  void failedSessionRewriteCannotCertifyAPendingSelection() {
    var documents = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    var fail = new AtomicBoolean();
    var sessions =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  if (fail.get() && method.getName().equals("put")) {
                    throw new IllegalStateException("injected session rewrite failure");
                  }
                  try {
                    return method.invoke(documents, args);
                  } catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause();
                  }
                });
    try (var memory = builder().sessionStore(sessions).build()) {
      seed(memory);
      var scope = SCOPE.withSession("restored");
      memory.append(OPERATOR, scope, MemoryMessage.user("kept conversation", AT));
      memory
          .sessions()
          .stage(
              scope,
              MemoryRecord.create(
                  "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT),
              AT,
              java.util.Map.of());
      var backup = new java.util.TreeMap<String, String>();
      documents
          .keysWithPrefix("wm\u001f")
          .forEach(key -> backup.put(key, documents.get(key).orElseThrow()));
      memory.sessions().delete(scope, AT);
      erase(memory);
      backup.forEach(documents::put);
      fail.set(true);
      assertThatThrownBy(memory::purgePending)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("injected session rewrite failure");
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      fail.set(false);
      assertThat(memory.purgePending()).hasSize(1);
      assertThat(documents.keysWithPrefix("").stream().map(key -> documents.get(key).orElseThrow()))
          .noneMatch(value -> value.contains("Willowglass private"));
      assertThat(memory.sessions().get(scope, AT).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("kept conversation");
    }
  }

  @Test
  void diskRestoreReappliesSelectionAndRetainsAnotherTenantsSameId(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
    var scope = SCOPE.withSession("old-thread");
    var other = MemoryScope.of("other-tenant", "channel").withSession("old-thread");
    var kept =
        MemoryRecord.create(
            "fresh", SCOPE, MemoryType.SEMANTIC, "surviving candidate", Map.of(), AT);
    var selected =
        MemoryRecord.create(
            "selected", SCOPE, MemoryType.SEMANTIC, "Willowglass private", Map.of(), AT);
    var elsewhere =
        MemoryRecord.create(
            "selected",
            other.segment(),
            MemoryType.SEMANTIC,
            "other tenant candidate",
            Map.of(),
            AT);
    try (var memory = builder().persistentIn(directory).build()) {
      seed(memory);
      memory.append(OPERATOR, scope, MemoryMessage.user("surviving conversation", AT));
      memory.sessions().stage(scope, selected, AT, java.util.Map.of());
      memory.sessions().stage(scope, kept, AT, java.util.Map.of());
      var staged = memory.sessions().get(scope, AT).orElseThrow();
      memory
          .sessions()
          .save(
              staged.stage(
                  MemoryRecord.create(
                      "derived-copy",
                      SCOPE,
                      MemoryType.SEMANTIC,
                      "Willowglass private derivative",
                      Map.of("derivedFrom", "selected"),
                      AT)));
      memory
          .sessions()
          .save(com.integrallis.memory.api.model.WorkingMemory.create(other, AT).stage(elsewhere));
    }
    var backup = java.nio.file.Files.readAllBytes(directory.resolve("sessions.log"));
    try (var memory = builder().persistentIn(directory).build()) {
      memory.sessions().delete(scope, AT);
      erase(memory);
      memory.purgePending();
    }
    // Restore an actual old session log while preserving the current durable erasure ledger.
    java.nio.file.Files.write(directory.resolve("sessions.log"), backup);
    try (var memory = builder().persistentIn(directory).build()) {
      memory.purgePending();
      assertThat(memory.sessions().get(scope, AT).orElseThrow().staged()).containsExactly(kept);
      assertThat(memory.sessions().get(other, AT).orElseThrow().staged())
          .containsExactly(elsewhere);
      assertThatThrownBy(() -> memory.sessions().stage(scope, selected, AT, java.util.Map.of()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("erased");
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    assertThat(
            new String(
                java.nio.file.Files.readAllBytes(directory.resolve("sessions.log")),
                java.nio.charset.StandardCharsets.UTF_8))
        .doesNotContain("Willowglass private")
        .contains("surviving candidate", "other tenant candidate", "surviving conversation");
    try (var memory = builder().persistentIn(directory).build()) {
      assertThat(memory.sessions().get(scope, AT).orElseThrow().staged()).containsExactly(kept);
      assertThat(memory.sessions().get(other, AT).orElseThrow().staged())
          .containsExactly(elsewhere);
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
  void anotherAuthorsSessionDoesNotBlockErasureAndSurvivesIt() {
    // Until #460's authored-turn selection, any session in the partition refused the erasure.
    try (var memory = builder().build()) {
      seed(memory);
      memory.append(OPERATOR, SCOPE.withSession("thread"), MemoryMessage.user("kept session", AT));
      erase(memory);
      assertThat(memory.erasurePurge().entries()).hasSize(1);
      assertThat(memory.engine().records(SCOPE)).hasSize(1);
      assertThat(memory.session(OPERATOR, SCOPE.withSession("thread")).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("kept session");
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
