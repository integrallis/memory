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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.Authorship;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #866 review: a settlement's erasure boundary is independent of ledger order; a note's id cannot
 * take another writer's record or note with it; a typed erasure selects a note by the type it is
 * promoted as; a task's context lists only engine-minted ids; and the engine's own keys cannot be
 * stated by a caller.
 */
class TaskStateErasureReviewTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final AtomicReference<Instant> now = new AtomicReference<>(T0);
  private final Clock clock =
      new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return now.get();
        }
      };
  private final InMemoryDocumentStore sessions = new InMemoryDocumentStore();
  private Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(clock)
          .sessionStore(sessions)
          .purgeScheduling(false)
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private boolean anyStoredValueContains(String text) {
    return sessions.keysWithPrefix("").stream()
        .map(key -> sessions.get(key).orElse(""))
        .anyMatch(value -> value.contains(text));
  }

  private String settledFailing(Memory in, Principal who, String reason) {
    var task = in.openTask(who, JORDAN, TaskOptions.defaults());
    task.fail(reason);
    task.close();
    return task.id();
  }

  /** The clock steps back between two erasures: a settlement made between them is still erased. */
  @Test
  void aSettlementBeforeItsAuthorsErasureIsErasedWhenTheClockStepsBack() {
    now.set(T0.plusSeconds(100));
    settledFailing(memory, CODER, "Brackenford217 broke");
    memory.eraseRecords(SELF, JORDAN, "coder", Optional.empty(), "e-coder");
    now.set(T0.plusSeconds(101));
    var planner = settledFailing(memory, PLANNER, "Willowglass broke");
    now.set(T0.plusSeconds(50));

    var certificate = memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "e-planner");
    memory.purgePending();

    assertThat(certificate.complete()).isTrue();
    assertThat(memory.taskStatus(SELF, JORDAN, planner)).isEmpty();
    assertThat(anyStoredValueContains("Willowglass")).isFalse();
  }

  /**
   * The file ledger orders erasures made at one instant by request id: "a-planner" sorts before
   * "z-coder" though it was made after. The planner's settlement, made between them, is erased.
   */
  @Test
  void aSettlementBeforeItsAuthorsErasureIsErasedWhateverTheFileLedgerOrder(@TempDir Path dir)
      throws Exception {
    memory.close();
    memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(dir)
            .purgeScheduling(false)
            .build();
    settledFailing(memory, CODER, "Brackenford217 broke");
    memory.eraseRecords(SELF, JORDAN, "coder", Optional.empty(), "z-coder");
    var planner = settledFailing(memory, PLANNER, "Willowglass broke");

    memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "a-planner");
    memory.purgePending();

    assertThat(memory.taskStatus(SELF, JORDAN, planner)).isEmpty();
    try (var files = Files.walk(dir)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        assertThat(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8))
            .as(file.toString())
            .doesNotContain("Willowglass");
      }
    }
  }

  /** A note may not take the id of a stored record: erasing its writer would delete that one. */
  @Test
  void aNoteWithAStoredRecordsIdIsRefused() {
    var coderTask = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    coderTask.note(
        MemoryRecord.create("shared-1", coderTask.scope(), "semantic", "Coder fact", Map.of(), T0));
    coderTask.succeed();
    coderTask.close();
    var plannerTask = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());

    assertThatThrownBy(
            () ->
                plannerTask.note(
                    MemoryRecord.create(
                        "shared-1", plannerTask.scope(), "semantic", "Willowglass", Map.of(), T0)))
        .isInstanceOf(IllegalArgumentException.class);
    memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard");
    assertThat(memory.engine().get(JORDAN, "shared-1"))
        .hasValueSatisfying(
            record -> assertThat(record.metadata().get(Authorship.AUTHOR)).isEqualTo("coder"));
  }

  /** Two writers' notes with one id: erasing either refuses, since the id names both. */
  @Test
  void aNoteIdAnotherWriterAlsoStagedRefusesTheErasure() {
    var coderTask = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    coderTask.note(
        MemoryRecord.create("dup-1", coderTask.scope(), "semantic", "Coder step", Map.of(), T0));
    var plannerTask = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());
    plannerTask.note(
        MemoryRecord.create("dup-1", plannerTask.scope(), "semantic", "Willowglass", Map.of(), T0));

    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("also staged by another writer");
    assertThat(memory.taskStatus(SELF, JORDAN, coderTask.id()).orElseThrow().staged()).isEqualTo(1);
  }

  /** A stored record written with a staged note's id after the note: the erasure refuses. */
  @Test
  void aStoredRecordWithAStagedNotesIdRefusesTheErasure() {
    var plannerTask = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());
    plannerTask.note(
        MemoryRecord.create(
            "late-1", plannerTask.scope(), "semantic", "Willowglass", Map.of(), T0));
    memory.remember(
        CODER,
        MemoryRecord.create(
            "late-1",
            JORDAN.withAgent("coder"),
            "semantic",
            "Coder",
            Map.of("authority", "AGENT"),
            T0));

    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("another author's stored record");
    assertThat(memory.engine().get(JORDAN, "late-1")).isPresent();
  }

  /** A typed erasure selects a staged note by the type it will be promoted as. */
  @Test
  void aTypedErasureSelectsANoteByThePromotedType() {
    var task = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());
    task.note(
        MemoryRecord.create(
            "mem-ev",
            task.scope(),
            "procedural",
            "Willowglass meeting",
            Map.of("eventDate", "2026-02-01"),
            T0));

    memory.eraseRecords(SELF, JORDAN, "planner", Optional.of("episodic"), "offboard");

    assertThat(memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow().staged()).isZero();
    task.succeed();
    task.close();
    assertThat(memory.engine().records(JORDAN))
        .noneMatch(record -> record.content().contains("Willowglass"));
  }

  /** A context id that is not one the engine mints may be words: the erasure refuses. */
  @Test
  void aContextValueThatIsNotAnEngineIdRefuses() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    memory
        .sessions()
        .update(
            task.scope(),
            T0,
            stored -> stored.withData("task.context", "Willowglass-launch-codeword-7731"));

    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("does not classify");
  }

  /** A caller cannot state who staged a note. */
  @Test
  void stagingRefusesACallerStatedWriter() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    assertThatThrownBy(
            () ->
                memory
                    .sessions()
                    .stage(
                        task.scope(),
                        MemoryRecord.create(
                            "mem-x",
                            task.scope(),
                            "semantic",
                            "Willowglass",
                            Map.of(WorkingMemorySessions.STAGED_BY_PREFIX + "author", "planner"),
                            T0),
                        T0,
                        Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("only the engine stamps");
  }

  /** A caller cannot state who settled a task, or which erasures preceded it. */
  @Test
  void settlingRefusesCallerStatedEngineKeys() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    for (var key : new String[] {"wm.settledBy.author", "wm.settledPriorErasures"}) {
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .serialized(
                          task.scope(),
                          () -> {
                            memory
                                .sessions()
                                .recordSettled(
                                    WorkingMemory.create(task.scope(), T0).withData(key, "x"),
                                    TaskScope.SETTLED_RETENTION,
                                    Map.of());
                            return null;
                          }))
          .as(key)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("only the engine stamps");
    }
  }

  /** The authored-note mark is the engine's: a caller's write stating it is refused. */
  @Test
  void theAuthoredNoteMarkIsReserved() {
    assertThatThrownBy(
            () ->
                memory.remember(
                    CODER,
                    MemoryRecord.create(
                        "mem-y",
                        JORDAN.withAgent("coder"),
                        "semantic",
                        "Willowglass",
                        Map.of(WorkingMemorySessions.AUTHORED_NOTE, "true", "authority", "AGENT"),
                        T0)))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining(WorkingMemorySessions.AUTHORED_NOTE);
  }
}
