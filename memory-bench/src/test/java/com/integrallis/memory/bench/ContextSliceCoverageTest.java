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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextSliceCoverageTest {
  @Test
  void matchedBaselineReservesWholeQuestionAndDoesNotTreatNoRoomAsUnlimited() {
    var record =
        MemoryRecord.create(
            "x", MemoryScope.of("t", "u"), "semantic", "fact", Map.of(), Instant.EPOCH);
    var empty = ContextSliceCoverage.baseline(List.of(record), "question", 8, String::length);
    assertThat(empty.context().included()).isEmpty();
    assertThat(ContextSliceCoverage.combined("question", empty.context().text()))
        .isEqualTo("question");
    assertThatThrownBy(
            () -> ContextSliceCoverage.baseline(List.of(record), "question", 7, String::length))
        .isInstanceOf(IllegalArgumentException.class);
    var full = ContextSliceCoverage.baseline(List.of(record), "question", 400, String::length);
    assertThat(full.context().included()).containsExactly(record);
    assertThat(ContextSliceCoverage.combined("question", full.context().text()).length())
        .isLessThanOrEqualTo(400);
  }

  @Test
  void emittedDigestsAreFullSha256RatherThanCacheKeys() {
    assertThat(ContextSliceCoverage.hash("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }
}
