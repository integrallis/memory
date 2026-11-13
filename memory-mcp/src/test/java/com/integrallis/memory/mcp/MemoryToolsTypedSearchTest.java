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

import com.integrallis.memory.api.types.MemoryTypePolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.facade.Memory;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #236: {@code memory_search} with a {@code memoryType} means what the REST search means: the type
 * narrows retrieval rather than trimming an unfiltered top-k, and the type's {@code retrieveNum}
 * bounds the page.
 */
class MemoryToolsTypedSearchTest {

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

  private static String call(MemoryTools tools, String tool, Map<String, Object> args) {
    return tools.tool(tool).orElseThrow().call(args);
  }

  @Test
  void aSearchRestrictedToATypeNarrowsRetrievalRatherThanTrimmingItsTopK() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var tools = new MemoryTools(memory, "acme");
      for (int i = 0; i < 8; i++) {
        call(
            tools,
            "memory_store",
            Map.of("userId", "kai", "text", "Release plan note " + i + " about the release plan."));
      }
      call(
          tools,
          "memory_store",
          Map.of(
              "userId",
              "kai",
              "memoryType",
              "episodic",
              "text",
              "Kai hiked after the release plan review."));

      var found =
          call(
              tools,
              "memory_search",
              Map.of(
                  "userId", "kai", "query", "release plan", "memoryType", "episodic", "limit", 2));

      assertThat(found).contains("Kai hiked after the release plan review.");
    }
  }

  @Test
  void aTypesRetrieveNumBoundsATypedSearchAsItDoesOverRest() {
    var types =
        TypeRegistry.withBuiltIns()
            .override(
                "semantic",
                spec ->
                    new MemoryTypeSpec(
                        spec.typeId(),
                        spec.displayName(),
                        spec.ttl(),
                        spec.forgetting(),
                        new MemoryTypePolicy(Optional.empty(), Optional.of(2), Optional.empty())));
    try (var memory = Memory.builder().embedder(EMBEDDER).types(types).build()) {
      var tools = new MemoryTools(memory, "acme");
      for (int i = 0; i < 5; i++) {
        call(
            tools,
            "memory_store",
            Map.of("userId", "kai", "text", "Tea note " + i + " about tea."));
      }

      var found =
          call(
              tools,
              "memory_search",
              Map.of("userId", "kai", "query", "tea", "memoryType", "semantic", "limit", 5));

      assertThat(found).startsWith("Found 2 memories");
    }
  }
}
