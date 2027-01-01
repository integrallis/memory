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
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a working-memory turn needs, besides its role and text, to be handed back to LangChain4j as
 * the message it was (#349): an AI message's tool requests (id, name, arguments) and a tool
 * result's id and tool name. Kept in the session's data, keyed by the turn's time, which {@code
 * WorkingMemorySessions.appendTurn} makes unique in its session; so it survives a restart and needs
 * no cache.
 */
final class ToolCalls {

  static final String PREFIX = "langchain4j.message:";

  private ToolCalls() {}

  static String keyOf(MemoryMessage turn) {
    return PREFIX + turn.turnId();
  }

  /** The data to keep for {@code message}, if any. */
  static Optional<String> encode(ChatMessage message) {
    if (message instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
      var fields = new ArrayList<String>();
      fields.add("ai");
      for (var request : ai.toolExecutionRequests()) {
        fields.add(nullToEmpty(request.id()));
        fields.add(nullToEmpty(request.name()));
        fields.add(nullToEmpty(request.arguments()));
      }
      return Optional.of(join(fields));
    }
    if (message instanceof ToolExecutionResultMessage tool) {
      return Optional.of(
          join(List.of("tool", nullToEmpty(tool.id()), nullToEmpty(tool.toolName()))));
    }
    return Optional.empty();
  }

  /** The message {@code turn} was, rebuilt from its text and what was kept for it. */
  static ChatMessage rebuild(MemoryMessage turn, Map<String, String> data) {
    var kept = data.get(keyOf(turn));
    if (kept != null) {
      var fields = split(kept);
      if (!fields.isEmpty()
          && fields.getFirst().equals("ai")
          && turn.role() == MemoryMessage.Role.ASSISTANT) {
        var requests = new ArrayList<ToolExecutionRequest>();
        for (var i = 1; i + 2 < fields.size(); i += 3) {
          requests.add(
              ToolExecutionRequest.builder()
                  .id(fields.get(i))
                  .name(fields.get(i + 1))
                  .arguments(fields.get(i + 2))
                  .build());
        }
        return turn.content().isEmpty()
            ? AiMessage.from(requests)
            : AiMessage.from(turn.content(), requests);
      }
      if (fields.size() == 3
          && fields.getFirst().equals("tool")
          && turn.role() == MemoryMessage.Role.TOOL) {
        var name = fields.get(2);
        var prefix = name + ": ";
        var text =
            turn.content().startsWith(prefix)
                ? turn.content().substring(prefix.length())
                : turn.content();
        return ToolExecutionResultMessage.from(fields.get(1), name, text);
      }
    }
    return ChatMessages.toChatMessage(turn);
  }

  /**
   * The tool-call ids {@code kept} names (#460): an AI message's request ids, or the id a tool
   * result answers. Registered with working memory so author erasure binds each result to its call.
   */
  static java.util.Set<String> callIds(String kept) {
    var fields = split(kept);
    var ids = new java.util.LinkedHashSet<String>();
    if (!fields.isEmpty() && fields.getFirst().equals("ai")) {
      for (var i = 1; i + 2 < fields.size(); i += 3) ids.add(fields.get(i));
    } else if (fields.size() == 3 && fields.getFirst().equals("tool")) {
      ids.add(fields.get(1));
    }
    ids.remove("");
    return ids;
  }

  /** Whether {@code turn} is an AI message that requested tools. */
  static boolean requestsTools(MemoryMessage turn, Map<String, String> data) {
    var kept = data.get(keyOf(turn));
    return kept != null && kept.startsWith("2:ai");
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  /** Length-prefixed fields: any text, separators included, round-trips. */
  static String join(List<String> fields) {
    var out = new StringBuilder();
    for (var field : fields) {
      out.append(field.length()).append(':').append(field);
    }
    return out.toString();
  }

  static List<String> split(String joined) {
    var fields = new ArrayList<String>();
    var at = 0;
    while (at < joined.length()) {
      var colon = joined.indexOf(':', at);
      if (colon < 0) {
        break;
      }
      var length = Integer.parseInt(joined.substring(at, colon));
      fields.add(joined.substring(colon + 1, colon + 1 + length));
      at = colon + 1 + length;
    }
    return fields;
  }
}
