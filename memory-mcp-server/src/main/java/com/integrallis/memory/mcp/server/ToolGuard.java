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
package com.integrallis.memory.mcp.server;

import com.integrallis.memory.mcp.MemoryToolSpec;
import java.util.Map;
import java.util.Optional;

/**
 * A host's own checks before {@link McpMemoryServer} runs a tool (#46): memory-server applies the
 * same gate to an MCP call as to its REST tool route, so the two surfaces refuse the same calls. A
 * refusal is answered in the tool's channel, never as a transport error.
 */
@FunctionalInterface
public interface ToolGuard {

  /** No checks of the host's own: a stdio process is bound to its one user. */
  ToolGuard NONE = (spec, arguments) -> Optional.empty();

  /**
   * Why the call is refused, or empty to run it.
   *
   * @param spec the tool called
   * @param arguments the call's arguments, JSON nulls removed
   * @return the refusal, worded as {@code ToolAnswers} words one ({@code Not permitted: } or {@code
   *     Cannot do that: }), or empty
   */
  Optional<String> refusal(MemoryToolSpec spec, Map<String, Object> arguments);
}
