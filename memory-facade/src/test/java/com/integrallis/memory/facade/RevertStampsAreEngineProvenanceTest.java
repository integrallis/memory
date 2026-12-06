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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.TaskRevertPlan;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Review of #558: {@code taskRevert} and {@code reinstates} are a task revert's own stamps, and the
 * derived-source cascade believes a record a revert reinstated (#554). A caller who could state
 * them would keep what was derived from a retired record current, and could make a write immune to
 * a later revert. They are engine provenance: every caller write path refuses them, and an update
 * of a version a revert wrote is still allowed and does not inherit them.
 */
class RevertStampsAreEngineProvenanceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String TEXT = "Jordan's badge number is 4417.";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[32];
          vector[Math.floorMod(text.hashCode(), 32)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private static final class SetClock extends Clock {
    private Instant now = T0;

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
      return now;
    }
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** A forged copy of A, claiming a revert reinstated A, is refused; retracting A reaches "sum". */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aForgedRevertCopyIsRefusedAndTheCascadeStillRuns(DerivedSourcePolicy policy) {
    var clock = new SetClock();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      memory.engine().derivedSourcePolicy(policy);
      memory.remember(
          SELF,
          MemoryRecord.create("A", JORDAN, "semantic", TEXT, Map.of("authority", "HUMAN"), T0));
      memory.remember(
          SELF,
          MemoryRecord.create(
              "sum",
              JORDAN,
              "semantic",
              "Badge summary.",
              Map.of(Derivation.DERIVED_FROM_KEY, "A", "authority", "HUMAN"),
              T0));
      clock.now = clock.now.plusSeconds(60);
      var forged =
          MemoryRecord.create(
              "forged",
              JORDAN,
              "semantic",
              TEXT,
              Map.of(
                  TaskRevertPlan.TASK_REVERT_KEY,
                  "x",
                  TaskRevertPlan.REINSTATES_KEY,
                  "A",
                  "authority",
                  "HUMAN"),
              clock.now);

      assertThatThrownBy(() -> memory.remember(SELF, forged))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("only the engine");
      clock.now = clock.now.plusSeconds(60);
      memory.invalidate(SELF, JORDAN, "A", InvalidationReason.RETRACTED);

      var sum = memory.engine().get(JORDAN, "sum").orElseThrow();
      if (policy == DerivedSourcePolicy.RETIRE_EXCLUSIVE) {
        assertThat(isCurrent(sum)).isFalse();
      } else {
        assertThat(sum.metadata()).containsKey(Derivation.STALE_SOURCE_KEY);
      }
    }
  }

  /**
   * A task revert reinstates a belief; the user then edits the reinstated version, the way {@code
   * PUT /api/v1/memories/{type}/{id}} does. The edit is admitted and does not carry the revert's
   * stamps.
   */
  @Test
  void aVersionARevertWroteCanStillBeEdited() {
    var clock = new SetClock();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      memory.remember(
          SELF,
          MemoryRecord.create(
              "before", JORDAN, "semantic", TEXT, Map.of("authority", "HUMAN"), clock.now));
      clock.now = clock.now.plusSeconds(60);
      var since = clock.now;
      memory.supersede(
          SELF,
          JORDAN,
          "before",
          null,
          MemoryRecord.create(
              "during",
              JORDAN,
              "semantic",
              "Jordan's badge number is 9999.",
              Map.of("authority", "HUMAN"),
              clock.now));
      clock.now = clock.now.plusSeconds(60);
      var plan = memory.previewTaskRevert(SELF, JORDAN, since, null);
      var restored =
          memory
              .applyTaskRevert(SELF, JORDAN, since, null, plan.fingerprint(), WriteAuthority.HUMAN)
              .reinstated()
              .getFirst()
              .restoredId();
      var reinstated = memory.engine().get(JORDAN, restored).orElseThrow();
      assertThat(reinstated.metadata())
          .containsKeys(TaskRevertPlan.TASK_REVERT_KEY, TaskRevertPlan.REINSTATES_KEY);
      clock.now = clock.now.plusSeconds(60);

      var metadata =
          EngineProvenance.forNewVersion(
              reinstated.metadata(), reinstated.content(), "Jordan's badge number is 4418.");
      metadata.put("authority", "HUMAN");
      memory.supersede(
          SELF,
          JORDAN,
          restored,
          null,
          MemoryRecord.create(
              "edited", JORDAN, "semantic", "Jordan's badge number is 4418.", metadata, clock.now));

      var edited = memory.engine().get(JORDAN, "edited").orElseThrow();
      assertThat(isCurrent(edited)).isTrue();
      assertThat(edited.metadata())
          .doesNotContainKeys(TaskRevertPlan.TASK_REVERT_KEY, TaskRevertPlan.REINSTATES_KEY);
    }
  }
}
