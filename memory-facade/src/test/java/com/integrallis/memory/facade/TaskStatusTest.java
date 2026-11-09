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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task's status, read without changing it: open or settled, its notes, its children and its
 * outcome, from {@link Memory#taskStatus} and {@link TaskScope#status()}. Another agent cannot read
 * it under agent privacy.
 */
class TaskStatusTest {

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
  private Memory memory;

  @BeforeEach
  void setUp() {
    memory = newMemory(IsolationPolicy.open());
  }

  private Memory newMemory(IsolationPolicy policy) {
    var clock =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    var built =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .sessionStore(new InMemoryDocumentStore(now::get))
            .build();
    built.secured().isolation(policy);
    return built;
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  @Test
  void anOpenTaskReportsItsNotesAndChildrenAndNoOutcome() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("The build needs JDK 25.");
    task.note("PaymentsIT is flaky.");
    var child = task.child();

    var status = memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow();

    assertThat(status.taskId()).isEqualTo(task.id());
    assertThat(status.parentTaskId()).isEmpty();
    assertThat(status.state()).isEqualTo(TaskStatus.State.OPEN);
    assertThat(status.staged()).isEqualTo(2);
    assertThat(status.children())
        .containsExactly(new TaskStatus.Child(child.id(), TaskStatus.State.OPEN, Optional.empty()));
    assertThat(status.outcome()).isEmpty();
    assertThat(status.settlement()).isEmpty();
    assertThat(status.reason()).isEmpty();
    assertThat(memory.taskStatus(SELF, JORDAN, child.id()).orElseThrow().parentTaskId())
        .contains(task.id());
  }

  @Test
  void readingTheStatusChangesNothing() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("The build needs JDK 25.");
    var before = memory.session(task.scope()).orElseThrow();
    now.set(T0.plusSeconds(30));

    memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow();

    assertThat(memory.session(task.scope())).contains(before);
  }

  @Test
  void theHandleThatReportedAnOutcomeShowsItBeforeSettling() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.fail("tests red");

    assertThat(task.status().orElseThrow().state()).isEqualTo(TaskStatus.State.OPEN);
    assertThat(task.status().orElseThrow().outcome()).contains(TaskOutcome.FAILED);
    // Another reader sees what is stored: the outcome lives on the handle until it settles.
    assertThat(memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow().outcome()).isEmpty();
  }

  @Test
  void aSettledTaskReportsItsOutcomeSettlementAndChildren() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("The build needs JDK 25.");
    var child = task.child();
    child.note("PaymentsIT needs the clock fixed.");
    child.succeed(TaskEvidence.by(WriteAuthority.VERIFIER));
    task.succeed(TaskEvidence.by(WriteAuthority.VERIFIER));
    task.close();

    var status = memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow();

    assertThat(status.state()).isEqualTo(TaskStatus.State.SETTLED);
    assertThat(status.outcome()).contains(TaskOutcome.SUCCEEDED);
    assertThat(status.settlement()).contains(TaskResult.Settlement.PROMOTED);
    assertThat(status.staged()).isEqualTo(task.result().orElseThrow().staged()).isEqualTo(2);
    assertThat(status.reason()).contains(task.result().orElseThrow().reason());
    assertThat(status.children())
        .containsExactly(
            new TaskStatus.Child(
                child.id(), TaskStatus.State.SETTLED, Optional.of(TaskOutcome.SUCCEEDED)));
    var childStatus = memory.taskStatus(SELF, JORDAN, child.id()).orElseThrow();
    assertThat(childStatus.settlement()).contains(TaskResult.Settlement.MERGED_INTO_PARENT);
    assertThat(task.status()).contains(status);
  }

  @Test
  void aFailedTaskReportsDiscarded() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.note("A wrong guess.");
    task.fail("tests red");
    task.close();

    var status = memory.taskStatus(SELF, JORDAN, task.id()).orElseThrow();

    assertThat(status.state()).isEqualTo(TaskStatus.State.SETTLED);
    assertThat(status.outcome()).contains(TaskOutcome.FAILED);
    assertThat(status.settlement()).contains(TaskResult.Settlement.DISCARDED);
    assertThat(status.staged()).isEqualTo(1);
  }

  @Test
  void aSettlementIsReportedForItsRetentionAndNotAfter() {
    var task = memory.openTask(SELF, JORDAN, TaskOptions.defaults());
    task.close();

    now.set(T0.plus(TaskScope.SETTLED_RETENTION).minusSeconds(1));
    assertThat(memory.taskStatus(SELF, JORDAN, task.id())).isPresent();
    now.set(T0.plus(TaskScope.SETTLED_RETENTION).plusSeconds(1));
    assertThat(memory.taskStatus(SELF, JORDAN, task.id())).isEmpty();
  }

  @Test
  void anIdThatNamesNoTaskHasNoStatus() {
    assertThat(memory.taskStatus(SELF, JORDAN, "task-never-opened")).isEmpty();
    // A plain session is not a task.
    memory.append(
        SELF,
        JORDAN.withSession("chat"),
        com.integrallis.memory.api.model.MemoryMessage.user("hi", T0));
    assertThat(memory.taskStatus(SELF, JORDAN, "chat")).isEmpty();
  }

  @Test
  void underAgentPrivacyAnotherAgentCannotReadTheStatusOpenOrSettled() {
    memory.close();
    memory = newMemory(new IsolationPolicy(false, false, true, List.of()));
    var plannerScope = JORDAN.withAgent("planner");
    var task = memory.openTask(PLANNER, plannerScope, TaskOptions.defaults());
    task.note("Planner's note.");

    assertThat(memory.taskStatus(PLANNER, plannerScope, task.id())).isPresent();
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.taskStatus(CODER, JORDAN.withAgent("coder"), task.id()));

    task.close();
    assertThat(memory.taskStatus(PLANNER, plannerScope, task.id())).isPresent();
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.taskStatus(CODER, JORDAN.withAgent("coder"), task.id()));
  }
}
