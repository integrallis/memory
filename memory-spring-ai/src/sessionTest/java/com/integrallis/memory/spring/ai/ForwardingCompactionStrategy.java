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
package com.integrallis.memory.spring.ai;

import com.integrallis.memory.api.model.MemoryMessage;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;

/**
 * Wraps a {@link CompactionStrategy} so that every compaction forwards its covered events to a
 * provided sink (#43). Spring AI Session does not expose a post-compaction listener SPI, but it
 * does allow the strategy to be replaced: a wrapper delegates to the real compaction and then
 * delivers the covered message events as {@link MemoryMessage} items.
 *
 * <p>This is a test-only utility today because the Session types are test-only dependencies. When
 * {@code spring-ai-session-advisor} becomes a compile dependency (after ChatMemory is removed),
 * this class can move into {@code src/main/java} for production use.
 */
public final class ForwardingCompactionStrategy implements CompactionStrategy {

  private final CompactionStrategy delegate;
  private final Consumer<List<MemoryMessage>> sink;

  ForwardingCompactionStrategy(CompactionStrategy delegate, Consumer<List<MemoryMessage>> sink) {
    this.delegate = delegate;
    this.sink = sink;
  }

  @Override
  public CompactionResult compact(CompactionRequest request) {
    var result = delegate.compact(request);
    var covered = result.coveredEvents();
    if (covered == null || covered.isEmpty()) {
      return result;
    }
    var messages =
        covered.stream()
            .filter(SessionEvent::hasMessage)
            .map(
                event -> {
                  var msg = event.getMessage();
                  var role =
                      switch (msg.getMessageType()) {
                        case USER -> MemoryMessage.Role.USER;
                        case ASSISTANT -> MemoryMessage.Role.ASSISTANT;
                        case SYSTEM -> MemoryMessage.Role.SYSTEM;
                        case TOOL -> MemoryMessage.Role.TOOL;
                      };
                  return MemoryMessage.of(role, msg.getText(), event.getTimestamp());
                })
            .toList();
    if (!messages.isEmpty()) {
      sink.accept(messages);
    }
    return result;
  }
}
