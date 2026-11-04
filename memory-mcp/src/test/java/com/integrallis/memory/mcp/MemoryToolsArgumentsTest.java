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
 * #237: an argument a memory tool cannot apply is refused rather than dropped or replaced. A tool
 * call that answers as though a type, a role or a namespace had applied, when it had not, tells the
 * agent something false about its own memory.
 */
class MemoryToolsArgumentsTest {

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
  void anUnknownMemoryTypeIsRefusedNotStored() {
    var answer =
        call("memory_store", Map.of("userId", "kai", "memoryType", "semantik", "text", "A note."));

    assertThat(answer).startsWith("Cannot do that").contains("semantik");
    assertThat(call("memory_search", Map.of("userId", "kai", "query", "A note.")))
        .isEqualTo("No memories found.");
  }

  @Test
  void anUnknownRoleIsRefusedNotRecordedAsTheUser() {
    var answer =
        call(
            "working_memory_add",
            Map.of("userId", "kai", "sessionId", "s1", "role", "assitant", "content", "Hello."));

    assertThat(answer).startsWith("Cannot do that").contains("assitant");
    assertThat(call("working_memory_get", Map.of("userId", "kai", "sessionId", "s1")))
        .isEqualTo("Working memory is empty.");
  }

  @Test
  void aLimitThatIsNotANumberIsRefusedNotReplacedByTheDefault() {
    call("memory_store", Map.of("userId", "kai", "text", "Kai likes tea."));

    assertThat(call("memory_search", Map.of("userId", "kai", "query", "tea", "limit", "ten")))
        .startsWith("Cannot do that")
        .contains("limit");
  }

  @Test
  void anArgumentTheToolDoesNotTakeIsRefusedNotDropped() {
    // namespace is a REST field; a tool's tenant is fixed when the catalog is built, so a call
    // naming another namespace would otherwise write into this one and say "Stored".
    var answer =
        call(
            "memory_store",
            Map.of("userId", "kai", "text", "Kai likes tea.", "namespace", "globex"));

    assertThat(answer).startsWith("Cannot do that").contains("namespace");
  }
}
