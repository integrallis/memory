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

import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.facade.Memory;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #232: a {@code memory_store} naming its {@code sessionId} carries the session component, so an
 * isolation policy requiring one can be satisfied through the tool.
 */
class MemoryToolsSessionScopeTest {

  private static final com.integrallis.memory.api.inference.Embedder EMBEDDER =
      new com.integrallis.memory.api.inference.Embedder() {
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

  @Test
  void aStoreNamingItsSessionSatisfiesAPolicyThatRequiresOne() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.secured().isolation(new IsolationPolicy(false, true, false, List.of()));
      var tools = new MemoryTools(memory, "acme");

      var stored =
          tools
              .tool("memory_store")
              .orElseThrow()
              .call(Map.of("userId", "kai", "text", "Kai's flight is at nine.", "sessionId", "s1"));
      var unsessioned =
          tools
              .tool("memory_store")
              .orElseThrow()
              .call(Map.of("userId", "kai", "text", "Kai's train is at ten."));

      assertThat(stored).startsWith("Stored memory");
      assertThat(unsessioned).startsWith("Cannot do that").contains("session");
    }
  }
}
