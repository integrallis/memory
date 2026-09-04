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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

/**
 * Spring AI's {@link ChatMemory} over this library's working memory.
 *
 * <p>An application that already uses {@code ChatClient} with a chat-memory advisor gets this
 * system's session handling by swapping one bean — and gets more than it asked for, because these
 * sessions are the working-memory tier: what accumulates here can later be extracted and promoted
 * into long-term memory through admission, which a plain message list cannot do.
 *
 * <p>Spring AI identifies a conversation by a single string. This library scopes memory by {@code
 * (tenant, subject, session)} because multi-tenancy is structural here, so a conversation id is
 * mapped through a {@link ConversationScope} function — the default reads {@code tenant/user/id}
 * and falls back to a configured tenant and subject. Applications with real principals should
 * supply their own mapping rather than encoding identity in a string.
 *
 * <p>Tool-call messages round-trip as their text; Spring AI's tool-response structure is not
 * preserved, because working memory stores what was said, not the wire format it arrived in. An
 * application that needs verbatim tool payloads should keep them in its own transcript.
 */
public final class MemoryChatMemory implements ChatMemory {

  /** Maps a Spring AI conversation id onto this library's scope. */
  @FunctionalInterface
  public interface ConversationScope {
    MemoryScope resolve(String conversationId);
  }

  private final WorkingMemorySessions sessions;
  private final ConversationScope scopes;
  private final Clock clock;

  public MemoryChatMemory(WorkingMemorySessions sessions, ConversationScope scopes) {
    this(sessions, scopes, Clock.systemUTC());
  }

  public MemoryChatMemory(WorkingMemorySessions sessions, ConversationScope scopes, Clock clock) {
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.scopes = Objects.requireNonNull(scopes, "scopes");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * The default mapping: {@code "tenant/subject/session"} if the id has that shape, otherwise the
   * given tenant and subject with the whole id as the session.
   */
  public static ConversationScope defaultScopes(String tenant, String subject) {
    Objects.requireNonNull(tenant, "tenant");
    Objects.requireNonNull(subject, "subject");
    return conversationId -> {
      var parts = conversationId.split("/", 3);
      return parts.length == 3
          ? MemoryScope.of(parts[0], parts[1]).withSession(parts[2])
          : MemoryScope.of(tenant, subject).withSession(conversationId);
    };
  }

  @Override
  public void add(String conversationId, List<Message> messages) {
    Objects.requireNonNull(conversationId, "conversationId");
    Objects.requireNonNull(messages, "messages");
    var scope = scopes.resolve(conversationId);
    var now = clock.instant();
    var session = sessions.get(scope, now).orElseGet(() -> WorkingMemory.create(scope, now));
    for (var message : messages) {
      session = session.append(MemoryMessage.of(roleOf(message), textOf(message), now));
    }
    sessions.save(session.touched(now));
  }

  @Override
  public List<Message> get(String conversationId) {
    Objects.requireNonNull(conversationId, "conversationId");
    var session = sessions.get(scopes.resolve(conversationId), clock.instant());
    if (session.isEmpty()) {
      return List.of();
    }
    var messages = new ArrayList<Message>(session.get().messages().size());
    for (var message : session.get().messages()) {
      messages.add(toSpringAi(message));
    }
    return List.copyOf(messages);
  }

  @Override
  public void clear(String conversationId) {
    Objects.requireNonNull(conversationId, "conversationId");
    sessions.delete(scopes.resolve(conversationId));
  }

  // ------------------------------------------------------------------

  private static MemoryMessage.Role roleOf(Message message) {
    var type = message.getMessageType();
    if (type == MessageType.ASSISTANT) {
      return MemoryMessage.Role.ASSISTANT;
    }
    if (type == MessageType.SYSTEM) {
      return MemoryMessage.Role.SYSTEM;
    }
    if (type == MessageType.TOOL) {
      return MemoryMessage.Role.TOOL;
    }
    return MemoryMessage.Role.USER;
  }

  /**
   * A tool-response message has no text of its own in Spring AI; its content lives in typed
   * responses. Joining them keeps the turn in the transcript rather than dropping it silently,
   * which is the failure a reader would never notice.
   */
  private static String textOf(Message message) {
    if (message instanceof ToolResponseMessage tool) {
      var out = new StringBuilder();
      for (var response : tool.getResponses()) {
        if (!out.isEmpty()) {
          out.append('\n');
        }
        out.append(response.name()).append(": ").append(response.responseData());
      }
      return out.toString();
    }
    var text = message.getText();
    return text == null ? "" : text;
  }

  private static Message toSpringAi(MemoryMessage message) {
    return switch (message.role()) {
      case ASSISTANT -> new AssistantMessage(message.content());
      case SYSTEM -> new SystemMessage(message.content());
      // A stored tool turn returns as an assistant message: its wire structure was not kept, and
      // fabricating a ToolResponseMessage with invented ids would be worse than saying so.
      case TOOL -> new AssistantMessage(message.content());
      case USER -> new UserMessage(message.content());
    };
  }
}
