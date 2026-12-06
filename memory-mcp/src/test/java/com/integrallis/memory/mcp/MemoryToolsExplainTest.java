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

import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.facade.Memory;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #71's explain on {@code memory_search}: an optional {@code explain} argument, off by default,
 * that ends each result line with the same {@code explain} REST returns (each ranking that placed
 * it, then {@code fusion}, as {@code {rank, score}}), and only for the results the caller is
 * served.
 */
class MemoryToolsExplainTest {

  // A hashing embedder: unrelated texts are orthogonal, so the semantic channel finds nothing and
  // the keyword channel is the one that ranks; the assertions read that channel.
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
  void theToolDeclaresAnOptionalExplainArgument() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var spec = new MemoryTools(memory, "acme").tool("memory_search").orElseThrow();
      assertThat(spec.parameters())
          .anySatisfy(
              p -> {
                assertThat(p.name()).isEqualTo("explain");
                assertThat(p.type()).isEqualTo("boolean");
                assertThat(p.required()).isFalse();
              });
    }
  }

  /**
   * The stdio server's schema types explain as a JSON boolean, so a client sends true, not "true".
   */
  @Test
  @SuppressWarnings("unchecked")
  void theServersSchemaTypesExplainAsABoolean() throws Exception {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var spec = new MemoryTools(memory, "acme").tool("memory_search").orElseThrow();
      var schemaOf = McpMemoryServer.class.getDeclaredMethod("toolSchema", MemoryToolSpec.class);
      schemaOf.setAccessible(true);
      var schema = (Map<String, Object>) schemaOf.invoke(null, spec);
      var explain = ((Map<String, Map<String, Object>>) schema.get("properties")).get("explain");
      assertThat(explain).containsEntry("type", "boolean");
      assertThat((List<String>) schema.get("required")).doesNotContain("explain");
    }
  }

  @Test
  void explainEndsEachResultWithItsSignalsAndIsOffByDefault() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var tools = new MemoryTools(memory, "acme");
      call(tools, "memory_store", Map.of("userId", "kai", "text", "The ferry leaves at noon."));

      var plain = call(tools, "memory_search", Map.of("userId", "kai", "query", "ferry"));
      assertThat(plain).contains("The ferry leaves at noon.").doesNotContain("explain");

      var explained =
          call(tools, "memory_search", Map.of("userId", "kai", "query", "ferry", "explain", true));
      assertThat(explained)
          .contains("The ferry leaves at noon.")
          .contains("explain {\"signals\":{")
          .contains("\"lexical\":{\"rank\":1,\"score\":")
          .contains("\"fusion\":{\"rank\":1,\"score\":");
    }
  }

  @Test
  void explainDescribesOnlyTheCallersOwnResults() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.<AgentGrant>of()));
      var tools = new MemoryTools(memory, "acme");
      call(
          tools,
          "memory_store",
          Map.of("userId", "kai", "agentId", "planner", "text", "Planner: the ferry plan."));
      call(
          tools,
          "memory_store",
          Map.of("userId", "kai", "agentId", "coder", "text", "Coder: the ferry ticket."));

      var explained =
          call(
              tools,
              "memory_search",
              Map.of("userId", "kai", "agentId", "coder", "query", "ferry", "explain", true));
      assertThat(explained).contains("Coder: the ferry ticket.").doesNotContain("Planner");
      // One served result, so one explanation, and its ranks count only what the coder may read.
      assertThat(explained.split("explain \\{", -1)).hasSize(2);
      assertThat(explained).contains("\"lexical\":{\"rank\":1,");
    }
  }
}
