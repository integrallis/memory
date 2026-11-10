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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Instant;
import java.util.List;

/**
 * A session's whole transcript as test lines: every stored turn, in order, marked {@code [failed]}
 * and {@code [hidden]} (hidden from LangChain4j's views by {@code clear()} or {@code set}, #349).
 */
final class Lines {

  private Lines() {}

  static List<String> of(WorkingMemorySessions sessions, MemoryScope scope, Instant now) {
    return of(sessions, scope, now, Integer.MAX_VALUE);
  }

  /** As {@link #of}, each turn's text cut to {@code width} characters and an ellipsis. */
  static List<String> of(
      WorkingMemorySessions sessions, MemoryScope scope, Instant now, int width) {
    var memory = sessions.get(scope, now).orElse(null);
    if (memory == null) {
      return List.of();
    }
    var data = memory.data();
    return memory.messages().stream()
        .map(
            m ->
                m.role()
                    + (m.isFailed() ? " [failed]" : "")
                    + (data.containsKey(MemoryChatMemory.HIDDEN + m.createdAt()) ? " [hidden]" : "")
                    + " "
                    + (m.content().length() > width
                        ? m.content().substring(0, width) + "..."
                        : m.content()))
        .toList();
  }
}
