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
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * LangChain4j's {@link ChatMemory} as this library's working memory (#349): the conversation an AI
 * Service keeps is a working-memory session, turn by turn.
 *
 * <p><b>One add, one turn.</b> LangChain4j adds each message to its chat memory as it happens: the
 * system message, the user's message after retrieval augmentation and input guardrails, each model
 * response, each tool result ({@code DefaultAiServices.java} 1.6.0 {@code :311}, 1.17.2 {@code
 * :267}, 1.23.0 {@code :1026}; {@code ToolService.java} 1.6.0 {@code :226}/{@code :259}, 1.17.2
 * {@code :561}/{@code :616}, 1.23.0 {@code :663}/{@code :1194}; streaming through {@code
 * AiServiceStreamingResponseHandler.addToMemory}). {@link #add(ChatMessage)} appends that message
 * as one new turn, under the session's lock: nothing infers which message is new, as a {@code
 * ChatMemoryStore}, handed the whole window on each save, must.
 *
 * <p><b>Failed questions are marked by identity.</b> With a {@link ConversationCaptureListener}
 * built on the same {@link MemoryChatMemoryProvider}, the user message added on an invocation's
 * thread is that invocation's question, the exact turn stored, and the listener marks that turn
 * failed if the model call fails ({@link InvocationTurns}). No words are compared.
 *
 * <p><b>What the model is given.</b> {@link #messages()} is the session's {@code
 * contextMessages()}, so a failed question is never handed back as conversation, windowed by this
 * library rather than by LangChain4j: the system message first, then the newest turns that fit the
 * session's token budget (and the provider's message limit, when it sets one), never beginning with
 * a tool result whose request has left the window. Turns outside the window stay in working memory,
 * where extraction and compaction see them; nothing is evicted by reading.
 *
 * <p><b>System messages.</b> An equal system message is not added again; a different one replaces
 * it. LangChain4j's {@code MessageWindowChatMemory} does the same, appending the replacement at the
 * end unless {@code alwaysKeepSystemMessageFirst} is set (1.17.0+); this memory always keeps it
 * first, where model APIs expect it.
 *
 * <p><b>Messages the model needs as they were.</b> Tool requests and results are kept as
 * LangChain4j gave them for as long as this memory object lives, so a tool-calling loop sees its
 * execution ids; a turn read back after a restart is rebuilt from its text, a tool turn as an AI
 * message.
 *
 * <p>{@link #clear()} deletes the session through the discard path (#294): staged memories are
 * reported as cleared. {@code set} (LangChain4j 1.17.0+, used to rewrite tool results it
 * compensated) replaces the transcript and keeps staged memories. The asynchronous methods
 * (LangChain4j 1.20.0+) run the blocking call on the provider's executor; a question added that way
 * is off the invocation's thread, so its failure is not marked (counted by {@link
 * MemoryChatMemoryProvider#unattributedQuestions()}).
 */
public final class MemoryChatMemory implements ChatMemory {

  private final MemoryChatMemoryProvider provider;
  private final Object id;
  private final MemoryScope scope;

  MemoryChatMemory(MemoryChatMemoryProvider provider, Object id, MemoryScope scope) {
    this.provider = Objects.requireNonNull(provider, "provider");
    this.id = Objects.requireNonNull(id, "id");
    this.scope = Objects.requireNonNull(scope, "scope");
  }

  @Override
  public Object id() {
    return id;
  }

  /** The working-memory session this conversation is. */
  public MemoryScope scope() {
    return scope;
  }

  @Override
  public void add(ChatMessage message) {
    Objects.requireNonNull(message, "message");
    var now = provider.clock().instant();
    var turn = ChatMessages.toTurn(message, now);
    if (turn.role() == MemoryMessage.Role.SYSTEM) {
      provider.sessions().setSystemMessage(scope, turn, now);
      return;
    }
    var stored = provider.sessions().appendTurn(scope, turn, now);
    provider.remember(scope, stored, message);
    if (stored.role() == MemoryMessage.Role.USER) {
      provider.turns().claim(scope, stored);
    }
  }

  @Override
  public List<ChatMessage> messages() {
    var session = provider.sessions().get(scope, provider.clock().instant());
    if (session.isEmpty()) {
      return List.of();
    }
    var memory = session.get();
    var turns = memory.contextMessages();
    var system = new ArrayList<MemoryMessage>();
    var rest = new ArrayList<MemoryMessage>();
    for (var turn : turns) {
      (turn.role() == MemoryMessage.Role.SYSTEM ? system : rest).add(turn);
    }
    var budget = (long) memory.maxTokens() * 4;
    long characters = 0;
    for (var turn : system) {
      characters += turn.content().length();
    }
    var limit = provider.maxMessages();
    var from = rest.size();
    while (from > 0) {
      var next = rest.get(from - 1);
      var count = system.size() + rest.size() - from + 1;
      if ((limit > 0 && count > limit) || characters + next.content().length() > budget) {
        break;
      }
      characters += next.content().length();
      from--;
    }
    var window = new ArrayList<ChatMessage>(system.size() + rest.size() - from);
    for (var turn : system) {
      window.add(provider.original(scope, turn));
    }
    var started = false;
    for (var i = from; i < rest.size(); i++) {
      var message = provider.original(scope, rest.get(i));
      if (!started && isToolFollowUp(message, rest.get(i))) {
        continue;
      }
      started = true;
      window.add(message);
    }
    return window;
  }

  /** A tool result, or an AI message that requested tools, cut from what came before it. */
  private static boolean isToolFollowUp(ChatMessage message, MemoryMessage turn) {
    return message instanceof ToolExecutionResultMessage
        || turn.role() == MemoryMessage.Role.TOOL
        || (message instanceof AiMessage ai && ai.hasToolExecutionRequests());
  }

  @Override
  public void clear() {
    provider.sessions().delete(scope, provider.clock().instant());
    provider.forget(scope);
  }

  /**
   * Replaces the conversation with {@code messages} (LangChain4j 1.17.0+ calls this to rewrite tool
   * results it compensated). The transcript is replaced and staged memories are kept, as {@code
   * WorkingMemorySessions.replaceMessages} does; LangChain4j's default, a clear and an add, would
   * discard them. No {@code @Override}: the method is absent from 1.6.0's interface.
   */
  public void set(Iterable<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var now = provider.clock().instant();
    var turns = new ArrayList<MemoryMessage>();
    var originals = new ArrayList<ChatMessage>();
    for (var message : messages) {
      turns.add(ChatMessages.toTurn(message, now));
      originals.add(message);
    }
    var saved = provider.sessions().replaceMessages(scope, turns, now);
    var context = saved.contextMessages();
    for (var i = 0; i < Math.min(context.size(), originals.size()); i++) {
      provider.remember(scope, context.get(i), originals.get(i));
    }
  }

  /** {@link #add(ChatMessage)} for each message, on the provider's executor (1.20.0+). */
  public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
    var copy = List.copyOf(Objects.requireNonNull(messages, "messages"));
    return CompletableFuture.runAsync(() -> copy.forEach(this::add), provider.executor());
  }

  /** {@link #set(Iterable)} on the provider's executor (1.20.0+). */
  public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
    var copy = List.copyOf(Objects.requireNonNull(messages, "messages"));
    return CompletableFuture.runAsync(() -> set(copy), provider.executor());
  }

  /** {@link #messages()} on the provider's executor (1.20.0+). */
  public CompletableFuture<List<ChatMessage>> messagesAsync() {
    return CompletableFuture.supplyAsync(() -> messages(), provider.executor());
  }
}
