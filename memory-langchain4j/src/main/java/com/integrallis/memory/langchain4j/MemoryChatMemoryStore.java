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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.WorkingMemorySessions;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * LangChain4j's {@link ChatMemoryStore} over this library's working memory.
 *
 * <p><b>Optional.</b> The write path into working memory is {@link ConversationCaptureListener},
 * which observes each AI Service invocation and leaves history with whatever store the application
 * already uses, the same layering the Spring AI adapter has. This store is for an application that
 * also wants the history window itself to live here. Do not combine the two on one session: this
 * store replaces the session's transcript with LangChain4j's window on every update, so it would
 * overwrite what the listener appended, and turns the window already holds would otherwise be
 * written twice.
 *
 * <p>Drop-in for any {@code MessageWindowChatMemory} or {@code TokenWindowChatMemory}: the
 * application keeps its own windowing policy and this becomes where the window lives — and, unlike
 * an in-memory or SQL store, what lands here is the working-memory tier, so it can be extracted and
 * promoted into long-term memory through admission.
 *
 * <p>LangChain4j identifies a conversation with an arbitrary {@code Object} id. This library scopes
 * memory by {@code (tenant, subject, session)}, so ids are mapped through a {@link
 * ConversationScope}; the default parses {@code "tenant/subject/session"} and otherwise treats the
 * id as a session under a configured tenant and subject.
 *
 * <p>{@code updateMessages} replaces the stored transcript, because that is the contract
 * LangChain4j defines — it hands back the whole window after eviction. Replacement is the honest
 * implementation: appending would silently accumulate what the framework already decided to drop.
 * Only the transcript is replaced ({@link WorkingMemorySessions#replaceMessages}): memories staged
 * from turns that have since left the window stay staged until they are promoted, the session is
 * cleared ({@code deleteMessages}), or it expires.
 *
 * <p>LangChain4j 1.20.0 added asynchronous counterparts ({@code getMessagesAsync}, {@code
 * updateMessagesAsync}, {@code deleteMessagesAsync}) whose defaults fail, and its asynchronous and
 * reactive AI Services refuse a store that leaves them in place. The working-memory tier is
 * synchronous, so this store answers them by running the blocking call on an explicit executor —
 * one virtual thread per call unless another is given — which is the option that interface's
 * documentation names for a blocking store. The methods carry no {@code @Override} so the class
 * still compiles against the 1.17.2 baseline line, where they are ordinary methods.
 */
public final class MemoryChatMemoryStore implements ChatMemoryStore {

  /** Maps a LangChain4j memory id onto this library's scope. */
  @FunctionalInterface
  public interface ConversationScope {
    MemoryScope resolve(Object memoryId);
  }

  private final WorkingMemorySessions sessions;
  private final ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;

  public MemoryChatMemoryStore(WorkingMemorySessions sessions, ConversationScope scopes) {
    this(sessions, scopes, Clock.systemUTC());
  }

  public MemoryChatMemoryStore(
      WorkingMemorySessions sessions, ConversationScope scopes, Clock clock) {
    this(sessions, scopes, clock, VirtualThreads.EXECUTOR);
  }

  /** As above, with the executor the asynchronous methods run their blocking call on. */
  public MemoryChatMemoryStore(
      WorkingMemorySessions sessions, ConversationScope scopes, Clock clock, Executor executor) {
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.scopes = Objects.requireNonNull(scopes, "scopes");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  /** {@code "tenant/subject/session"} when the id has that shape, else the given tenant/subject. */
  public static ConversationScope defaultScopes(String tenant, String subject) {
    Objects.requireNonNull(tenant, "tenant");
    Objects.requireNonNull(subject, "subject");
    return memoryId -> {
      var id = String.valueOf(memoryId);
      var parts = id.split("/", 3);
      return parts.length == 3
          ? MemoryScope.of(parts[0], parts[1]).withSession(parts[2])
          : MemoryScope.of(tenant, subject).withSession(id);
    };
  }

  @Override
  public List<ChatMessage> getMessages(Object memoryId) {
    var session = sessions.get(scopes.resolve(memoryId), clock.instant());
    if (session.isEmpty()) {
      return List.of();
    }
    // The history window the model is given: a turn whose model call failed (#296) is left out,
    // and replaceMessages keeps it in the transcript when this window is saved back.
    var turns = session.get().contextMessages();
    var messages = new ArrayList<ChatMessage>(turns.size());
    for (var message : turns) {
      messages.add(toLangChain4j(message));
    }
    return List.copyOf(messages);
  }

  @Override
  public void updateMessages(Object memoryId, List<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var now = clock.instant();
    var window = new ArrayList<MemoryMessage>(messages.size());
    for (var message : messages) {
      window.add(MemoryMessage.of(roleOf(message), textOf(message), now));
    }
    // The transcript only (#294): the staging area, summary and data stay, so a window slide does
    // not drop a staged candidate that was never promoted.
    sessions.replaceMessages(scopes.resolve(memoryId), window, now);
  }

  @Override
  public void deleteMessages(Object memoryId) {
    sessions.delete(scopes.resolve(memoryId), clock.instant());
  }

  /** {@link #getMessages(Object)} on this store's executor (LangChain4j 1.20.0 async seam). */
  public CompletableFuture<List<ChatMessage>> getMessagesAsync(Object memoryId) {
    return CompletableFuture.supplyAsync(() -> getMessages(memoryId), executor);
  }

  /**
   * {@link #updateMessages(Object, List)} on this store's executor (LangChain4j 1.20.0 async seam).
   * The window is copied before the call leaves the caller's thread, so a caller that reuses its
   * list cannot change what is stored. A null window is refused on the caller's thread, as the
   * synchronous method refuses it.
   */
  public CompletableFuture<Void> updateMessagesAsync(Object memoryId, List<ChatMessage> messages) {
    var window = List.copyOf(Objects.requireNonNull(messages, "messages"));
    return CompletableFuture.runAsync(() -> updateMessages(memoryId, window), executor);
  }

  /** {@link #deleteMessages(Object)} on this store's executor (LangChain4j 1.20.0 async seam). */
  public CompletableFuture<Void> deleteMessagesAsync(Object memoryId) {
    return CompletableFuture.runAsync(() -> deleteMessages(memoryId), executor);
  }

  // ------------------------------------------------------------------

  private static MemoryMessage.Role roleOf(ChatMessage message) {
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
  private static String textOf(ChatMessage message) {
    if (message instanceof UserMessage user) {
      return user.singleText();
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

  private static ChatMessage toLangChain4j(MemoryMessage message) {
    return switch (message.role()) {
      case ASSISTANT -> AiMessage.from(message.content());
      case SYSTEM -> SystemMessage.from(message.content());
      // A stored tool turn returns as an AI message: its execution id was not kept, and inventing
      // one would produce a message the framework would try to correlate and fail.
      case TOOL -> AiMessage.from(message.content());
      case USER -> UserMessage.from(message.content());
    };
  }
}
