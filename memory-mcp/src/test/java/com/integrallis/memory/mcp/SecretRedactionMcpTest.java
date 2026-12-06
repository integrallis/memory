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
import com.integrallis.memory.facade.Memory;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Secrets are redacted on write through the MCP tools (#463): {@code memory_store} and {@code
 * working_memory_add} store a typed placeholder in place of a pasted key, so {@code memory_search},
 * {@code memory_get} and {@code working_memory_get} never hand it back. The key is invented and
 * assembled from pieces.
 */
class SecretRedactionMcpTest {

  private static final String KEY = "ghp" + "_" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7T";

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

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();
  private final MemoryTools tools = new MemoryTools(memory, "acme");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private String call(String tool, Map<String, Object> args) {
    return tools.tool(tool).orElseThrow().call(args);
  }

  @Test
  void aKeyStoredThroughMemoryStoreIsNeverHandedBack() {
    var stored =
        call("memory_store", Map.of("text", "The deploy token is " + KEY, "userId", "jordan"));
    var id = stored.substring(stored.indexOf("mem-")).split("[\\s.,)]")[0];

    var found = call("memory_search", Map.of("query", "deploy token", "userId", "jordan"));
    assertThat(found).contains("[REDACTED:github-token]").doesNotContain(KEY);
    assertThat(call("memory_get", Map.of("memoryId", id, "userId", "jordan")))
        .contains("[REDACTED:github-token]")
        .doesNotContain(KEY);
  }

  @Test
  void aKeyAddedToWorkingMemoryIsNeverHandedBack() {
    call(
        "working_memory_add",
        Map.of("sessionId", "s-1", "userId", "jordan", "content", "token " + KEY));

    assertThat(call("working_memory_get", Map.of("sessionId", "s-1", "userId", "jordan")))
        .contains("token [REDACTED:github-token]")
        .doesNotContain(KEY);
  }

  /** Review of #591: a key in memory_store's topics was stored and listed verbatim. */
  @Test
  void aKeyInTopicsIsNeverHandedBack() {
    var stored =
        call(
            "memory_store",
            Map.of(
                "text", "The release checklist lives in the wiki.",
                "userId", "jordan",
                "topics", java.util.List.of("release", KEY)));
    var id = stored.substring(stored.indexOf("mem-")).split("[\\s.,)]")[0];

    assertThat(
            memory
                .get(
                    com.integrallis.memory.api.security.Principal.user("jordan", "acme"),
                    com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan"),
                    id)
                .orElseThrow()
                .metadata()
                .values())
        .noneMatch(value -> value.contains(KEY));
  }
}
