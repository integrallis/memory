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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #548: the task revert dry run and apply name records by id (retire, reinstate, review, left and
 * the rendered text). Under agent privacy none of them may name a record the caller may not read,
 * which other read routes answer as a missing id (#469) and redact from links (#493, {@code
 * SecuredMemoryStore.shownTo}). The plan is computed over the caller's {@code revertView} (readable
 * and writable records only), so an unreadable record never enters it.
 *
 * <p>Admission never links one agent's private record to another agent's write (review of #469,
 * {@code AdmissionIsolationConformanceTest}), so these shapes are built with the engine's system
 * access: the closest a store gets to them is a grant revoked after the link was made, or an engine
 * pass. The user, who may read everything, is shown the private record in the same plan; that is
 * what makes each assertion on the agent's plan a real check rather than an empty one.
 */
class TaskRevertNamesNoUnreadableRecordTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final MemoryScope CODER_SCOPE = JORDAN.withAgent("coder");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final String PRIVATE = "planner-private-successor";
  private static final String EARLIER = "planner-private-earlier";
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T01:00:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T02:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void admit(MemoryScope scope, String id, String object, Instant at) {
    var record =
        MemoryRecord.create(
            id,
            scope,
            MemoryType.SEMANTIC.id(),
            "The build command is " + object + ".",
            Map.of(
                WriteAuthority.KEY,
                "AGENT",
                "subject",
                "build",
                "predicate",
                "command",
                "object",
                object),
            at);
    memory
        .engine()
        .admit(
            record,
            EMBEDDER.embed(record.content()),
            AdmissionSettings.defaults(),
            d -> {},
            at,
            MemoryStore.CandidateAccess.system("test: the shape under test"));
  }

  private static String named(com.integrallis.memory.core.TaskRevertPlan plan) {
    return plan.toString() + "\n" + plan.render();
  }

  /** A task write the planner's private record superseded since: the review names no successor. */
  @Test
  void aTaskWriteSupersededByAnotherAgentsPrivateRecordIsHeldWithoutNamingIt() {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    admit(JORDAN, "u", "./gradlew build", T0);
    admit(CODER_SCOPE, "c", "make all", T1);
    admit(JORDAN.withAgent("planner"), PRIVATE, "bazel build", T2);
    assertThat(memory.engine().get(JORDAN, "c").orElseThrow().metadata())
        .as("the shape under test: the planner's private record superseded the task write")
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, PRIVATE);

    var user = memory.previewTaskRevert(USER, CODER_SCOPE, T1, null);
    assertThat(user.review())
        .singleElement()
        .satisfies(h -> assertThat(h.currentId()).hasValue(PRIVATE));

    var coder = memory.previewTaskRevert(CODER, CODER_SCOPE, T1, null);
    assertThat(coder.review())
        .singleElement()
        .satisfies(
            h -> {
              assertThat(h.recordId()).isEqualTo("u");
              assertThat(h.currentId()).isEmpty();
            });
    assertThat(named(coder)).doesNotContain(PRIVATE);

    var outcome =
        memory.applyTaskRevert(
            CODER, CODER_SCOPE, T1, null, coder.fingerprint(), WriteAuthority.AGENT);
    assertThat(outcome.toString()).doesNotContain(PRIVATE);
  }

  /**
   * A task write that superseded the planner's private record: it is neither listed nor restored.
   */
  @Test
  void anotherAgentsPrivateRecordTheTaskSupersededIsNeitherListedNorRestored() {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    admit(JORDAN.withAgent("planner"), EARLIER, "bazel build", T0);
    admit(CODER_SCOPE, "c", "make all", T1);
    assertThat(memory.engine().get(JORDAN, EARLIER).orElseThrow().metadata())
        .as("the shape under test: the task write superseded the planner's private record")
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "c");

    assertThat(memory.previewTaskRevert(USER, CODER_SCOPE, T1, null).reinstate())
        .as("the user is shown the planner's record to reinstate")
        .anySatisfy(r -> assertThat(r.incumbentId()).isEqualTo(EARLIER));

    var coder = memory.previewTaskRevert(CODER, CODER_SCOPE, T1, null);
    assertThat(coder.retire()).containsExactly("c");
    assertThat(coder.reinstate()).isEmpty();
    assertThat(named(coder)).doesNotContain(EARLIER);

    var outcome =
        memory.applyTaskRevert(
            CODER, CODER_SCOPE, T1, null, coder.fingerprint(), WriteAuthority.AGENT);
    assertThat(outcome.retired()).containsExactly("c");
    assertThat(outcome.toString()).doesNotContain(EARLIER);
  }
}
