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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Reverting a task does not strand a fact compaction retired in favour of the task's write (#526
 * review). A deduplicate retirement named no survivor, so the revert plan, which follows {@code
 * supersededBy}, could not see it: reverting the task that wrote the higher-trust copy retired that
 * copy and left no copy of the fact current. A retirement now names its survivor as a dreamed
 * merge's does, and the revert brings the earlier copy back.
 */
class CompactionRevertTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope TASK = SEGMENT.withAgent("worker");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String TEXT = "Jordan prefers email.";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static void write(Memory memory, String id, Trust trust, Instant at) {
    var metadata = new HashMap<String, String>(Map.of("authority", "AGENT", "topics", id));
    metadata.put(Trust.TRUST_KEY, trust.declared());
    memory
        .engine()
        .remember(
            MemoryRecord.create(id, TASK, "semantic", TEXT, metadata, at), EMBEDDER.embed(TEXT));
  }

  private static TreeSet<String> current(Memory memory) {
    var out = new TreeSet<String>();
    for (var record : memory.engine().records(SEGMENT)) {
      if (record.validity().isOpenValidity() && record.validity().isCurrentRecord()) {
        out.add(record.id());
      }
    }
    return out;
  }

  @Test
  void revertingTheTaskThatWroteTheSurvivorBringsTheRetiredCopyBack() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(T0.plusSeconds(1000), ZoneOffset.UTC))
            .build()) {
      write(memory, "a-before-task", Trust.REPORTED, T0);
      write(memory, "b-task-write", Trust.AUTHORITATIVE, T0.plusSeconds(100));
      memory.deduplicate(SEGMENT, 1.0);
      assertThat(current(memory)).containsExactly("b-task-write");

      var since = T0.plusSeconds(50);
      var plan = memory.previewTaskRevert(SELF, TASK, since, null);
      assertThat(plan.render()).contains("reinstate a-before-task (superseded by b-task-write)");
      var outcome =
          memory.applyTaskRevert(SELF, TASK, since, null, plan.fingerprint(), WriteAuthority.HUMAN);
      var restored = outcome.reinstated().getFirst().restoredId();

      assertThat(current(memory))
          .as("the task's copy is retired and the copy it replaced is current again")
          .containsExactly(restored);
      assertThat(memory.engine().get(TASK, restored).orElseThrow().content()).isEqualTo(TEXT);
    }
  }
}
