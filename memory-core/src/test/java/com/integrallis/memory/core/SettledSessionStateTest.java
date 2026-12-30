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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SettledSessionStateTest {
  private final WorkingMemory memory =
      WorkingMemory.create(MemoryScope.of("tenant", "owner").withSession("task"), Instant.EPOCH)
          .withData("task.reason", "!settled:999! caller text cannot set the boundary");

  @Test
  void theBoundaryIsOutsideCallerMetadataAndPreservesTheStatus() {
    assertThat(SettledSessionState.decode(SettledSessionState.encode(3, memory)))
        .isEqualTo(new SettledSessionState(3, memory));
  }

  @Test
  void aLegacyRecordPredatesEverySelectedErasure() {
    assertThat(SettledSessionState.decode(WorkingMemoryCodec.encode(memory)))
        .isEqualTo(new SettledSessionState(0, memory));
  }

  @Test
  void malformedBoundariesAreRefused() {
    for (var header :
        java.util.List.of(
            "!settled:-1!", "!settled:01!", "!settled:+1!", "!settled:!", "!settled:overflow!")) {
      assertThatThrownBy(
              () -> SettledSessionState.decode(header + WorkingMemoryCodec.encode(memory)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> SettledSessionState.decode("!settled:1"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
