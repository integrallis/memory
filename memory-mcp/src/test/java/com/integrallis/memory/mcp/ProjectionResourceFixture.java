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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import java.util.Map;

/** A memory with two of Jordan's memories stored through the tools, shared by the #17 tests. */
final class ProjectionResourceFixture {

  static final Embedder EMBEDDER =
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

  /** A started server the stock MCP client can talk to over stdio. */
  record Server(String tenant, Memory memory) implements AutoCloseable {
    @Override
    public void close() {
      memory.close();
    }
  }

  private ProjectionResourceFixture() {}

  static Memory seeded() {
    var memory = Memory.builder().embedder(EMBEDDER).build();
    var tools = new MemoryTools(memory, "acme");
    for (var text :
        new String[] {"Jordan prefers window seats.", "Jordan's team ships on Tuesdays."}) {
      var answer =
          tools.tool("memory_store").orElseThrow().call(Map.of("text", text, "userId", "jordan"));
      if (answer.startsWith("Not permitted") || answer.startsWith("Cannot")) {
        throw new IllegalStateException(answer);
      }
    }
    return memory;
  }

  static Server server() {
    return new Server("acme", seeded());
  }
}
