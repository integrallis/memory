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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.Authorship;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #460: a task's state is erasable by author. Its structural keys (kind, children, parent, context
 * ids, unsettled rule) hold no content; a note is staged stamped with the principal that wrote it;
 * the settlement record (its free-text reason) is stamped with the principal that settled it.
 * Author erasure removes that author's notes and settlements and keeps everyone else's. Task state
 * an earlier build wrote, with no stamp, keeps the erasure refusing.
 */
class TaskStateErasureTest {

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

  private final InMemoryDocumentStore sessions = new InMemoryDocumentStore();
  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(Clock.fixed(T0, ZoneOffset.UTC))
          .sessionStore(sessions)
          .purgeScheduling(false)
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private Optional<TaskStatus> status(String taskId) {
    return memory.taskStatus(SELF, JORDAN, taskId);
  }

  private void erasePlanner(String requestId) {
    var certificate = memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), requestId);
    assertThat(certificate.complete()).isTrue();
  }

  private String settledFailing(Principal who, String note, String reason) {
    var task = memory.openTask(who, JORDAN, TaskOptions.defaults());
    task.note(note);
    task.fail(reason);
    task.close();
    return task.id();
  }

  private boolean anyStoredValueContains(String text) {
    return sessions.keysWithPrefix("").stream()
        .map(key -> sessions.get(key).orElse(""))
        .anyMatch(value -> value.contains(text));
  }

  @Test
  void anAuthorsNotesAndSettlementsAreErasedAndOthersKept() {
    var plannerOpen = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());
    plannerOpen.note("Willowglass plan step");
    var coderOpen = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    coderOpen.note("Brackenford217 fix step");
    var plannerSettled = settledFailing(PLANNER, "Willowglass draft", "Willowglass broke");
    var coderSettled = settledFailing(CODER, "Brackenford217 draft", "Brackenford217 broke");

    erasePlanner("offboard-planner");

    assertThat(status(plannerOpen.id()).orElseThrow().staged()).isZero();
    assertThat(status(coderOpen.id()).orElseThrow().staged()).isEqualTo(1);
    assertThat(status(plannerSettled)).isEmpty();
    assertThat(status(coderSettled).orElseThrow().reason())
        .hasValueSatisfying(reason -> assertThat(reason).contains("Brackenford217 broke"));
    assertThat(anyStoredValueContains("Willowglass")).isFalse();
    assertThat(anyStoredValueContains("Brackenford217")).isTrue();
    // The open task itself goes on: a later note is kept.
    plannerOpen.note("Later step");
    assertThat(status(plannerOpen.id()).orElseThrow().staged()).isEqualTo(1);
  }

  /** A promoted note is its writer's, so the erasure of its writer removes it from the store. */
  @Test
  void aPromotedNoteIsItsWritersAndIsErasedWithThem() {
    try (var task = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults())) {
      task.note("Willowglass decision");
      task.succeed();
    }
    assertThat(memory.engine().records(JORDAN))
        .anySatisfy(
            record -> {
              assertThat(record.content()).contains("Willowglass");
              assertThat(record.metadata().get(Authorship.AUTHOR)).isEqualTo("planner");
            });

    erasePlanner("offboard-planner");

    assertThat(memory.engine().records(JORDAN))
        .noneMatch(record -> record.content().contains("Willowglass"));
  }

  /** A note promoted by someone else is still its writer's, not the promoter's. */
  @Test
  void aNotePromotedBySomeoneElseStaysItsWriters() {
    var task = memory.openTask(PLANNER, JORDAN, TaskOptions.defaults());
    task.note("Willowglass finding");
    memory.promote(SELF, task.scope());
    assertThat(memory.engine().records(JORDAN))
        .filteredOn(record -> record.content().contains("Willowglass"))
        .singleElement()
        .satisfies(
            record -> assertThat(record.metadata().get(Authorship.AUTHOR)).isEqualTo("planner"));

    erasePlanner("offboard-planner");

    assertThat(memory.engine().records(JORDAN))
        .noneMatch(record -> record.content().contains("Willowglass"));
  }

  /** A task key whose value is not the shape its rule accepts holds words: the erasure refuses. */
  @Test
  void aTaskKeyHoldingWordsKeepsRefusing() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    memory
        .sessions()
        .update(
            task.scope(), T0, stored -> stored.withData("task.context", "Willowglass is secret"));
    var before = snapshot();
    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("does not classify");
    assertThat(snapshot()).isEqualTo(before);
  }

  /** A task the author settles after the erasure is a new write: it is kept. */
  @Test
  void aSettlementWrittenAfterTheErasureIsKept() {
    settledFailing(PLANNER, "Willowglass draft", "Willowglass broke");
    erasePlanner("offboard-planner");
    var later = settledFailing(PLANNER, "Quillmarsh562 draft", "Quillmarsh562 broke");
    assertThat(status(later).orElseThrow().reason())
        .hasValueSatisfying(reason -> assertThat(reason).contains("Quillmarsh562 broke"));
  }

  /**
   * A restored copy of an erased settlement is hidden on read and deleted by the purge it reopens;
   * a restored copy of another author's is readable.
   */
  @Test
  void aRestoredSettlementOfTheAuthorIsHiddenAndPurged() {
    var plannerSettled = settledFailing(PLANNER, "Willowglass draft", "Willowglass broke");
    var coderSettled = settledFailing(CODER, "Brackenford217 draft", "Brackenford217 broke");
    var backup = new LinkedHashMap<String, String>();
    sessions
        .keysWithPrefix("wm-settled")
        .forEach(key -> backup.put(key, sessions.get(key).orElseThrow()));

    erasePlanner("offboard-planner");
    memory.purgePending();
    assertThat(memory.erasureStatus("acme", "offboard-planner").orElseThrow().purgeStatus())
        .isEqualTo(PurgeStatus.PURGED);
    backup.forEach(sessions::put);

    assertThat(status(plannerSettled)).isEmpty();
    // Held again, so the certificate is not PURGED until the purge removes it.
    assertThat(memory.erasureStatus("acme", "offboard-planner").orElseThrow().purgeStatus())
        .isEqualTo(PurgeStatus.PENDING);
    assertThat(status(coderSettled).orElseThrow().reason())
        .hasValueSatisfying(reason -> assertThat(reason).contains("Brackenford217 broke"));
    memory.purgePending();
    assertThat(memory.erasureStatus("acme", "offboard-planner").orElseThrow().purgeStatus())
        .isEqualTo(PurgeStatus.PURGED);
    assertThat(anyStoredValueContains("Willowglass")).isFalse();
  }

  /** A settlement an earlier build kept names no author: the erasure refuses, changing nothing. */
  @Test
  void aSettlementWithNoAuthorKeepsRefusing() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    memory
        .sessions()
        .serialized(
            task.scope(),
            () -> {
              memory
                  .sessions()
                  .recordSettled(
                      WorkingMemory.create(task.scope(), T0)
                          .withData("task", "settled")
                          .withData("task.outcome", "FAILED")
                          .withData("task.settlement", "DISCARDED")
                          .withData("task.staged", "0")
                          .withData("task.reason", "Willowglass broke")
                          .withData("task.children", ""),
                      TaskScope.SETTLED_RETENTION,
                      java.util.Map.of());
              return null;
            });
    var before = snapshot();
    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("task state");
    assertThat(snapshot()).isEqualTo(before);
  }

  /** A note staged with no author (an earlier build's) keeps the erasure refusing. */
  @Test
  void aNoteWithNoAuthorKeepsRefusing() {
    var task = memory.openTask(CODER, JORDAN, TaskOptions.defaults());
    memory
        .sessions()
        .stage(
            task.scope(),
            MemoryRecord.create(
                "legacy-note", task.scope(), "semantic", "Willowglass", Map.of(), T0),
            T0,
            java.util.Map.of());
    var before = snapshot();
    assertThatThrownBy(
            () -> memory.eraseRecords(SELF, JORDAN, "planner", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("staged");
    assertThat(snapshot()).isEqualTo(before);
  }

  private Map<String, String> snapshot() {
    var out = new LinkedHashMap<String, String>();
    sessions.keysWithPrefix("").forEach(key -> out.put(key, sessions.get(key).orElseThrow()));
    return out;
  }
}
