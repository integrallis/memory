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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #293 review (B2, S1): a task revert is held to the same per-record checks as {@code invalidate}.
 * A record the caller may not read and write is neither listed in the dry run nor retired, and an
 * agent reverts only its own writes, whatever the isolation policy: the user's direct writes and
 * another agent's task are the user's to revert.
 */
class TaskRevertAccessTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CODER_SCOPE = JORDAN.withAgent("coder");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build();
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.remember(USER, record(JORDAN, "u1", "Jordan's own fact."));
    memory.remember(CODER, record(CODER_SCOPE, "c1", "The coder's note."));
    // A record in the coder's writer scope that only jordan may read and write.
    var hidden =
        record(CODER_SCOPE, "c2", "Jordan's private diary entry.")
            .withAccess(AccessPolicy.ownedBy("jordan"));
    memory
        .engine()
        .admit(
            hidden,
            EMBEDDER.embed(hidden.content()),
            AdmissionSettings.defaults(),
            d -> {},
            T1,
            MemoryStore.CandidateAccess.system("test: a record the coder cannot reach"));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static MemoryRecord record(MemoryScope scope, String id, String text) {
    return MemoryRecord.create(
        id, scope, MemoryType.SEMANTIC.id(), text, Map.of(WriteAuthority.KEY, "AGENT"), T0);
  }

  @Test
  void aRecordTheCallerCannotReachIsNeitherListedNorRetired() {
    var plan = memory.previewTaskRevert(CODER, CODER_SCOPE, T0, null);
    assertThat(plan.retire()).containsExactly("c1");
    assertThat(plan.render()).doesNotContain("c2");

    memory.applyTaskRevert(CODER, CODER_SCOPE, T0, null, plan.fingerprint(), WriteAuthority.AGENT);
    assertThat(memory.engine().get(JORDAN, "c2").orElseThrow().validity().isOpenValidity())
        .as("the private record stays")
        .isTrue();
    assertThat(memory.engine().get(JORDAN, "c1").orElseThrow().validity().isOpenValidity())
        .isFalse();
  }

  @Test
  void theUserMayRevertTheirAgentsTaskAndSeesWhatTheAgentCannot() {
    assertThat(memory.previewTaskRevert(USER, CODER_SCOPE, T0, null).retire())
        .containsExactlyInAnyOrder("c1", "c2");
  }

  @Test
  void anAgentMayNotRevertTheUsersOwnWritesEvenWithoutAgentPrivacy() {
    assertThatThrownBy(() -> memory.previewTaskRevert(CODER, JORDAN, T0, null))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThat(lines)
        .anySatisfy(
            line -> assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.ACCESS_DENIED));
    assertThatThrownBy(
            () -> memory.applyTaskRevert(CODER, JORDAN, T0, null, "anything", WriteAuthority.AGENT))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThat(memory.engine().get(JORDAN, "u1").orElseThrow().validity().isOpenValidity())
        .isTrue();
  }
}
