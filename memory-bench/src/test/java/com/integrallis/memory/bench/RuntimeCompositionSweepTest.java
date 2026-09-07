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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.models.api.GenerationUsage;
import com.integrallis.models.runtime.GenerationMetrics;
import com.integrallis.models.runtime.PromptCacheMetrics;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RuntimeCompositionSweepTest {

  @Test
  void comparesTheQualifiedQwenToolModelWithTheSmallerQwenChatModel() {
    assertThat(RuntimeCompositionSweep.modelCoordinates(RuntimeCompositionProtocol.Arm.CONTROL))
        .containsExactlyEntriesOf(
            Map.of(
                "qwen-1.7b", "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2"));

    assertThat(RuntimeCompositionSweep.modelCoordinates(RuntimeCompositionProtocol.Arm.RUNG_2))
        .containsExactlyEntriesOf(
            Map.of(
                "qwen-0.6b",
                "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1",
                "qwen-1.7b",
                "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2"));
  }

  @Test
  void requiresOneExplicitArmPerProcess() {
    assertThat(RuntimeCompositionSweep.parseArm("control"))
        .isEqualTo(RuntimeCompositionProtocol.Arm.CONTROL);
    assertThat(RuntimeCompositionSweep.parseArm("rung-1"))
        .isEqualTo(RuntimeCompositionProtocol.Arm.RUNG_1);
    assertThat(RuntimeCompositionSweep.parseArm("rung-2"))
        .isEqualTo(RuntimeCompositionProtocol.Arm.RUNG_2);
    assertThat(RuntimeCompositionSweep.parseArm("rung-3"))
        .isEqualTo(RuntimeCompositionProtocol.Arm.RUNG_3);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> RuntimeCompositionSweep.parseArm("all"))
        .withMessageContaining("one arm per process");
  }

  @Test
  void copiesRuntimeTimingsAndActualPromptCacheCountsIntoEvidence() {
    var generation =
        new GenerationMetrics(
            true,
            true,
            Duration.ofMillis(2),
            Duration.ofMillis(3),
            Duration.ofMillis(5),
            Optional.of(Duration.ofMillis(11)),
            Duration.ofMillis(7),
            Duration.ofMillis(19),
            new GenerationUsage(12, 3),
            new PromptCacheMetrics(true, 12, 7, 5));
    var memory = new RuntimeCompositionSweep.MemorySnapshot(100, 120, 40, 20, 10);

    var metrics = RuntimeCompositionSweep.toCallMetrics(generation, memory);

    assertThat(metrics.promptTokens()).isEqualTo(12);
    assertThat(metrics.completionTokens()).isEqualTo(3);
    assertThat(metrics.cacheInputTokens()).isEqualTo(12);
    assertThat(metrics.cacheReadInputTokens()).isEqualTo(7);
    assertThat(metrics.cacheWriteInputTokens()).isEqualTo(5);
    assertThat(metrics.timeToFirstTokenMillis()).isEqualTo(11);
    assertThat(metrics.currentRssBytes()).isEqualTo(100);
    assertThat(metrics.peakRssBytes()).isEqualTo(120);
  }

  @Test
  void readsLinuxResidentAndHighWaterMemoryWithoutConfusingKilobytesForBytes() {
    String status = "Name:\tjava\nVmHWM:\t  4096 kB\nVmRSS:\t  3072 kB\nRssAnon:\t 1024 kB\n";

    var process = RuntimeCompositionSweep.parseLinuxProcessMemory(status);

    assertThat(process.currentRssBytes()).isEqualTo(3L * 1024 * 1024);
    assertThat(process.peakRssBytes()).isEqualTo(4L * 1024 * 1024);
  }
}
