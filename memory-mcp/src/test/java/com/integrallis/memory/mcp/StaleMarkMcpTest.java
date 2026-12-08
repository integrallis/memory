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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.StaleAfter;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #612 item 2c: under {@code exclude-stale} (#58), {@code memory_get} marks a memory whose authored
 * {@code staleAfter} has passed, as the REST read by id does with {@code stale: true}; while the
 * switch is off, or before the date, nothing is marked.
 */
class StaleMarkMcpTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final com.integrallis.memory.facade.Memory memory =
      com.integrallis.memory.facade.Memory.builder().embedder(EMBEDDER).build();
  private final MemoryTools tools = new MemoryTools(memory, "acme");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void remember(String id, String staleAfter) {
    memory.remember(
        Principal.user("jordan", "acme"),
        MemoryRecord.create(
            id,
            MemoryScope.of("acme", "jordan"),
            "semantic",
            "The lobby door code rotates monthly.",
            Map.of("authority", "HUMAN", StaleAfter.KEY, staleAfter),
            Instant.parse("1999-06-01T00:00:00Z")));
  }

  private String get(String id) {
    return tools.tool("memory_get").orElseThrow().call(Map.of("memoryId", id, "userId", "jordan"));
  }

  @Test
  void aStaleMemoryIsMarkedOnlyWhileExcludeStaleIsOn() {
    remember("passed", "2000-01-01");
    remember("ahead", "2999-01-01");

    assertThat(get("passed")).doesNotContain("stale");
    memory.engine().excludeStale(true);
    assertThat(get("passed")).contains("(stale: its staleAfter 2000-01-01 has passed)");
    assertThat(get("ahead")).doesNotContain("stale");
  }
}
