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

import com.integrallis.memory.api.model.MemoryMessage;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Instant;

/** Converts between LangChain4j's chat messages and this library's working-memory turns. */
final class ChatMessages {

  private ChatMessages() {}

  static MemoryMessage toTurn(ChatMessage message, Instant at) {
    return MemoryMessage.of(roleOf(message), textOf(message), at);
  }

  static MemoryMessage.Role roleOf(ChatMessage message) {
    var type = message.type();
    if (type == ChatMessageType.AI) {
      return MemoryMessage.Role.ASSISTANT;
    }
    if (type == ChatMessageType.SYSTEM) {
      return MemoryMessage.Role.SYSTEM;
    }
    if (type == ChatMessageType.TOOL_EXECUTION_RESULT) {
      return MemoryMessage.Role.TOOL;
    }
    return MemoryMessage.Role.USER;
  }

  /** Text as the transcript records it; tool results keep their payload, not their wire shape. */
  static String textOf(ChatMessage message) {
    if (message instanceof UserMessage user) {
      return user.hasSingleText() ? user.singleText() : textParts(user);
    }
    if (message instanceof AiMessage ai) {
      var text = ai.text();
      return text == null ? "" : text;
    }
    if (message instanceof SystemMessage system) {
      return system.text();
    }
    if (message instanceof ToolExecutionResultMessage tool) {
      return tool.toolName() + ": " + tool.text();
    }
    return String.valueOf(message);
  }

  private static String textParts(UserMessage user) {
    var text = new StringBuilder();
    for (var content : user.contents()) {
      if (content instanceof dev.langchain4j.data.message.TextContent part) {
        if (!text.isEmpty()) {
          text.append('\n');
        }
        text.append(part.text());
      }
    }
    return text.toString();
  }

  /**
   * A stored turn as a LangChain4j message. A tool turn returns as an AI message: its execution id
   * was not kept, and inventing one would produce a message the framework would try to correlate
   * and fail.
   */
  static ChatMessage toChatMessage(MemoryMessage message) {
    return switch (message.role()) {
      case ASSISTANT, TOOL -> AiMessage.from(message.content());
      case SYSTEM -> SystemMessage.from(message.content());
      case USER -> UserMessage.from(message.content());
    };
  }
}
