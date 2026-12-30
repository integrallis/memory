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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SessionSummarySourcesTest {
  private static WorkingMemory covered() {
    var at = Instant.parse("2026-12-30T00:00:00Z");
    var memory =
        WorkingMemory.create(MemoryScope.of("acme", "team").withSession("thread"), at)
            .withData(WorkingMemorySessions.INCARNATION_KEY, "incarnation")
            .append(MemoryMessage.user("source", at).withId("turn,with.delimiters"));
    var proof = SessionSummarySources.compacted(memory, memory.messages(), "summary");
    return memory.withSummary("summary").withData(SessionSummarySources.KEY, proof);
  }

  @Test
  void exactTurnIdentitySurvivesDelimitersWithoutBecomingSeveralSources() {
    assertThat(SessionSummarySources.read(covered())).contains(Set.of("turn,with.delimiters"));
  }

  @Test
  void changedSummaryAndIncarnationCannotReuseCoverage() {
    for (var modified :
        java.util.List.of(
            covered().withSummary("different text"),
            covered().withData(WorkingMemorySessions.INCARNATION_KEY, "other"),
            covered().withData(WorkingMemorySessions.INCARNATION_KEY, ""))) {
      assertThatThrownBy(() -> SessionSummarySources.read(modified))
          .isInstanceOf(UnsupportedOperationException.class);
    }
  }

  @Test
  void corruptOrDuplicateReferencesNeverMeanAnEmptySourceSet() {
    var memory = covered();
    var proof = memory.data().get(SessionSummarySources.KEY);
    for (var broken :
        java.util.List.of(proof + ",", proof + "\n", proof + "," + proof.split("\n")[1])) {
      assertThatThrownBy(
              () -> SessionSummarySources.read(memory.withData(SessionSummarySources.KEY, broken)))
          .isInstanceOf(UnsupportedOperationException.class);
    }
  }
}
