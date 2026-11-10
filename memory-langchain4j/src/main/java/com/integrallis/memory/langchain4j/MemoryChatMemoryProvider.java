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
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * LangChain4j's {@link ChatMemoryProvider} over this library's working memory (#349): each memory
 * id is a working-memory session, kept by a {@link MemoryChatMemory}.
 *
 * <pre>{@code
 * var memory = MemoryChatMemoryProvider.builder().sessions(sessions).conversationScoped("acme", "jordan").build();
 * var capture = ConversationCaptureListener.builder().chatMemory(memory).build();
 * AiServices.builder(Assistant.class)
 *     .chatModel(model)
 *     .chatMemoryProvider(memory)
 *     .registerListeners(capture.listeners())
 *     .build();
 * }</pre>
 *
 * <p>Build the {@link ConversationCaptureListener} with {@code chatMemory(provider)} and register
 * it on the same AI Service: the conversation's turns are then written by this memory, the listener
 * writes none of its own for them, and a question whose model call fails is marked failed by
 * identity ({@link InvocationTurns}). Without the listener this memory still keeps the
 * conversation, but nothing marks a failed question.
 */
public final class MemoryChatMemoryProvider implements ChatMemoryProvider {

  /**
   * Messages kept as LangChain4j gave them, per conversation, beyond which the oldest are dropped.
   */
  private static final int ORIGINALS = 1024;

  private final WorkingMemorySessions sessions;
  private final MemoryChatMemoryStore.ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;
  private final int maxMessages;
  private final InvocationTurns turns = new InvocationTurns();
  private final Map<MemoryScope, LinkedHashMap<String, ChatMessage>> originals =
      new ConcurrentHashMap<>();

  private MemoryChatMemoryProvider(Builder builder) {
    this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.clock = builder.clock;
    this.executor = builder.executor;
    this.maxMessages = builder.maxMessages;
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public ChatMemory get(Object memoryId) {
    var id = memoryId == null ? ConversationCaptureListener.DEFAULT_CONVERSATION_ID : memoryId;
    return new MemoryChatMemory(this, id, scopeOf(id));
  }

  /**
   * How many user messages were added with no invocation on the adding thread to own them: added
   * outside an AI Service, by an asynchronous or reactive one (LangChain4j 1.23.0 adds those off
   * the calling thread), or with no {@link ConversationCaptureListener} built on this provider. A
   * failure of the call that asked such a question is not marked.
   */
  public long unattributedQuestions() {
    return turns.unattributed();
  }

  /** How many running invocations the tracking bound forgot ({@value InvocationTurns#LIMIT}). */
  public long forgottenInvocations() {
    return turns.forgotten();
  }

  MemoryScope scopeOf(Object memoryId) {
    return Objects.requireNonNull(scopes.resolve(memoryId), "scope resolved for " + memoryId);
  }

  WorkingMemorySessions sessions() {
    return sessions;
  }

  MemoryChatMemoryStore.ConversationScope scopes() {
    return scopes;
  }

  Clock clock() {
    return clock;
  }

  Executor executor() {
    return executor;
  }

  int maxMessages() {
    return maxMessages;
  }

  InvocationTurns turns() {
    return turns;
  }

  /** Keeps the message LangChain4j gave for a stored turn, so it is handed back as it was. */
  void remember(MemoryScope scope, MemoryMessage turn, ChatMessage original) {
    var kept = originals.computeIfAbsent(scope, key -> new LinkedHashMap<>());
    synchronized (kept) {
      kept.put(keyOf(turn), original);
      var oldest = kept.keySet().iterator();
      while (kept.size() > ORIGINALS) {
        oldest.next();
        oldest.remove();
      }
    }
  }

  /** The message LangChain4j gave for a stored turn, else one rebuilt from its text. */
  ChatMessage original(MemoryScope scope, MemoryMessage turn) {
    var kept = originals.get(scope);
    ChatMessage original = null;
    if (kept != null) {
      synchronized (kept) {
        original = kept.get(keyOf(turn));
      }
    }
    return original != null ? original : ChatMessages.toChatMessage(turn);
  }

  void forget(MemoryScope scope) {
    originals.remove(scope);
  }

  private static String keyOf(MemoryMessage turn) {
    return turn.role() + "\u0000" + turn.createdAt() + "\u0000" + turn.content();
  }

  /** Assembly; the sessions and a scope resolution are required. */
  public static final class Builder {
    private WorkingMemorySessions sessions;
    private MemoryChatMemoryStore.ConversationScope scopes;
    private Clock clock = Clock.systemUTC();
    private Executor executor = VirtualThreads.EXECUTOR;
    private int maxMessages;

    private Builder() {}

    public Builder sessions(WorkingMemorySessions sessions) {
      this.sessions = Objects.requireNonNull(sessions, "sessions");
      return this;
    }

    /** How a memory id names the session it is. */
    public Builder scopes(MemoryChatMemoryStore.ConversationScope scopes) {
      this.scopes = Objects.requireNonNull(scopes, "scopes");
      return this;
    }

    /** The default resolution, see {@link MemoryChatMemoryStore#defaultScopes(String, String)}. */
    public Builder conversationScoped(String tenant, String subject) {
      this.scopes = MemoryChatMemoryStore.defaultScopes(tenant, subject);
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
      return this;
    }

    /** Where the asynchronous methods (LangChain4j 1.20.0+) run; a virtual thread per call. */
    public Builder executor(Executor executor) {
      this.executor = Objects.requireNonNull(executor, "executor");
      return this;
    }

    /**
     * The most messages handed to the model, the system message included; by default only the
     * session's token budget limits them.
     */
    public Builder maxMessages(int maxMessages) {
      if (maxMessages < 1) {
        throw new IllegalArgumentException("maxMessages must be positive: " + maxMessages);
      }
      this.maxMessages = maxMessages;
      return this;
    }

    public MemoryChatMemoryProvider build() {
      return new MemoryChatMemoryProvider(this);
    }
  }
}
