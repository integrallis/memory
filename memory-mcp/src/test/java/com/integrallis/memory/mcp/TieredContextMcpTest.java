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
import com.integrallis.memory.api.packing.ContextTiers;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class TieredContextMcpTest {
  private static final Embedder EMBEDDER =
      new Embedder() {
        public int dimension() {
          return 2;
        }

        public float[] embed(String text) {
          return new float[] {1, 0};
        }
      };

  @Test
  void catalogIssuesAWindowAndExpansionRefusesUnissuedOrForeignIds() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .contextPacking(PackingStrategy.GREEDY, 150)
            .contextTiers(new ContextTiers(true, false, true, true))
            .build()) {
      var who = Principal.user("jordan", "acme");
      var scope = MemoryScope.of("acme", "jordan");
      var body = "Travel guide ".repeat(1000);
      memory.remember(
          who,
          MemoryRecord.create(
              "source", scope, "semantic", body, Map.of("authority", "HUMAN"), Instant.EPOCH));
      var tools = new MemoryTools(memory, "acme").withoutReadWriteBack();
      var context =
          tools
              .tool("memory_context")
              .orElseThrow()
              .call(Map.of("query", "Travel guide", "userId", "jordan", "limit", 5));
      assertThat(context).contains("[pointer]").doesNotContain(body);
      var match = Pattern.compile("Expansion window: ([0-9a-f-]{36})").matcher(context);
      assertThat(match.find()).isTrue();
      var window = match.group(1);
      var expand = tools.tool("memory_expand").orElseThrow();
      assertThat(expand.call(Map.of("userId", "jordan", "windowId", window, "memoryId", "source")))
          .contains(body);
      assertThat(expand.call(Map.of("userId", "jordan", "windowId", window, "memoryId", "guessed")))
          .isEqualTo("No such memory.");
      assertThat(
              expand.call(
                  Map.of(
                      "userId",
                      "jordan",
                      "agentId",
                      "other",
                      "windowId",
                      window,
                      "memoryId",
                      "source")))
          .isEqualTo("No such memory.");
      assertThat(MemoryTools.READ_TOOLS).contains("memory_context", "memory_expand");
    }
  }
}
