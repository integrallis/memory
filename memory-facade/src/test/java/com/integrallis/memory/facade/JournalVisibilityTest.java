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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #307: {@link Memory#journal} lists the lines that name no stored memory (a staged memory
 * discarded unpromoted, a settled task, a forget) to the principals entitled to the segment's audit
 * trail, and to nobody else.
 *
 * <p>The rule under test: a line about a stored memory is visible exactly when that memory is
 * readable by the caller (unchanged since #128). A line naming no stored memory is visible to every
 * principal that may act for the segment, except that while agent memories are private an agent
 * sees only the lines it produced: those whose memory or task was written under its agent
 * component.
 */
class JournalVisibilityTest {

  private static final String TENANT = "acme";
  private static final MemoryScope JORDAN = MemoryScope.of(TENANT, "jordan");
  private static final MemoryScope PLANNER_SCOPE = JORDAN.withAgent("planner");
  private static final MemoryScope PLANNER_SESSION = PLANNER_SCOPE.withSession("plan-1");
  private static final Principal PLANNER = Principal.agent("planner", TENANT, "jordan");
  private static final Principal CODER = Principal.agent("coder", TENANT, "jordan");
  private static final Principal USER = Principal.user("jordan", TENANT);
  private static final String SECRET_PREDICATE = "secret-plan";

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

  /** The three kinds of line #307 names, each written by the path that writes it in production. */
  static final class Fixture implements AutoCloseable {
    final Memory memory = Memory.builder().embedder(EMBEDDER).build();
    final List<AdmissionJournal.Entry> lines = new ArrayList<>();
    final String noteId;
    final String taskId;
    final String clearedId = "staged-cleared";
    final String forgotten = "f1";

    Fixture(boolean agentPrivate) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.secured().isolation(new IsolationPolicy(false, false, agentPrivate, List.of()));

      // A task of the planner's that fails: its note is discarded (RETIRED) and the task settles.
      try (var task = memory.openTask(PLANNER, PLANNER_SCOPE, TaskOptions.defaults())) {
        taskId = task.id();
        noteId =
            task.note(
                    MemoryRecord.create(
                        "note-1",
                        PLANNER_SCOPE,
                        MemoryType.SEMANTIC.id(),
                        "The deploy key is in the vault.",
                        Map.of("subject", "deploy", "predicate", SECRET_PREDICATE),
                        memory.now()))
                .id();
        task.fail("tests red");
      }

      // A plain session of the planner's, cleared with a staged memory in it.
      memory.append(PLANNER, PLANNER_SESSION, MemoryMessage.user("Staging.", memory.now()));
      memory
          .sessions()
          .stage(
              PLANNER_SESSION,
              MemoryRecord.create(
                  clearedId,
                  PLANNER_SESSION,
                  MemoryType.SEMANTIC.id(),
                  "Staged, then cleared.",
                  Map.of(),
                  memory.now()),
              memory.now(),
              java.util.Map.of());
      memory.clearSession(PLANNER, PLANNER_SESSION);

      // A forget the user runs over one of the planner's memories.
      memory.remember(
          PLANNER,
          MemoryRecord.create(
              forgotten,
              PLANNER_SCOPE,
              MemoryType.SEMANTIC.id(),
              "Forget me.",
              Map.of("predicate", "forgettable", WriteAuthority.KEY, "AGENT"),
              memory.now()));
      var preview = memory.forgetPreview(USER, JORDAN, ForgetSelector.ofPredicate("forgettable"));
      memory.forgetApply(USER, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, "asked to");
    }

    List<AdmissionJournal.Entry> readAs(Principal who) {
      return memory.journal(who, JORDAN).orElseThrow();
    }

    @Override
    public void close() {
      memory.close();
    }
  }

  /** One kind of line, found in a journal read. */
  enum Line {
    DISCARDED_NOTE,
    TASK_SETTLED,
    CLEARED_STAGED,
    FORGET_APPLIED;

    Predicate<AdmissionJournal.Entry> in(Fixture f) {
      return switch (this) {
        case DISCARDED_NOTE -> e -> e.recordId().equals(f.noteId) && e.outcome() == Outcome.RETIRED;
        case TASK_SETTLED ->
            e ->
                e.outcome() == Outcome.TASK_SETTLED
                    && e.otherId().filter(f.taskId::equals).isPresent();
        case CLEARED_STAGED ->
            e -> e.recordId().equals(f.clearedId) && e.outcome() == Outcome.RETIRED;
        case FORGET_APPLIED -> e -> e.outcome() == Outcome.FORGET_APPLIED;
      };
    }
  }

  /** reader, agent privacy, line, visible: the conformance rows in docs/agent-isolation.md. */
  static Stream<Arguments> table() {
    var rows = new ArrayList<Arguments>();
    for (var line : Line.values()) {
      var plannersLine = line != Line.FORGET_APPLIED;
      rows.add(Arguments.of("user jordan", USER, false, line, true));
      rows.add(Arguments.of("user jordan", USER, true, line, true));
      rows.add(Arguments.of("agent coder", CODER, false, line, true));
      rows.add(Arguments.of("agent coder", CODER, true, line, false));
      rows.add(Arguments.of("agent planner", PLANNER, false, line, true));
      rows.add(Arguments.of("agent planner", PLANNER, true, line, plannersLine));
    }
    return rows.stream();
  }

  @ParameterizedTest(name = "{0}, agentPrivate={2}, {3} -> visible={4}")
  @MethodSource("table")
  void aLineNamingNoStoredMemoryIsVisibleToTheSegmentsAuditReadersOnly(
      String name, Principal reader, boolean agentPrivate, Line line, boolean visible) {
    try (var f = new Fixture(agentPrivate)) {
      assertThat(f.lines).as("the fixture wrote the line").anyMatch(line.in(f));
      assertThat(f.readAs(reader).stream().anyMatch(line.in(f)))
          .as("%s reads %s: %s", name, line, f.readAs(reader))
          .isEqualTo(visible);
    }
  }

  /** The discarded note's claim does not reach an excluded agent by any line of the read. */
  @Test
  void anExcludedAgentLearnsNothingOfAnotherAgentsDiscardedMemory() {
    try (var f = new Fixture(true)) {
      var read = f.readAs(CODER);
      assertThat(read)
          .noneMatch(e -> e.recordId().equals(f.noteId))
          .noneMatch(e -> e.predicate().filter(SECRET_PREDICATE::equals).isPresent())
          .noneMatch(e -> e.detail().contains(f.taskId));
    }
  }

  /** Lines about stored memories keep #128's rule: an agent excluded from a memory sees none. */
  @Test
  void aLineAboutAStoredMemoryStillFollowsThatMemorysReadability() {
    try (var f = new Fixture(true)) {
      assertThat(f.readAs(CODER)).noneMatch(e -> e.recordId().equals(f.forgotten));
      assertThat(f.readAs(PLANNER)).anyMatch(e -> e.recordId().equals(f.forgotten));
      assertThat(f.readAs(USER)).anyMatch(e -> e.recordId().equals(f.forgotten));
    }
  }
}
