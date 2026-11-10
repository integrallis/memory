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
import com.integrallis.memory.api.model.WorkingMemory;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * as one new turn, under the session's lock; a tool request's ids, names and arguments, and a tool
 * result's id and tool name, are kept with it in the session ({@link ToolCalls}), so it is handed
 * back as it was, after a restart too.
 *
 * <p><b>Failed questions are marked by identity.</b> With a {@link ConversationCaptureListener}
 * built on the same {@link MemoryChatMemoryProvider}, the user message added on an invocation's
 * thread is that invocation's question, the other turns it adds are its own too, and the listener
 * marks them all failed if the model call fails ({@link InvocationTurns}). No words are compared.
 *
 * <p><b>{@link #messages()} is a view.</b> It is the session's {@code contextMessages()}, so failed
 * turns are never handed back, windowed by this library: the system message first, then the turns
 * of the current exchange (the current invocation's question, else the newest question, and
 * everything added since, its tool rounds included), always, then the newest earlier turns that fit
 * the session's token budget and the provider's message limit, whole tool groups only (a tool
 * request with its results), as LangChain4j's {@code MessageWindowChatMemory} evicts them (1.6.0
 * {@code :77-94}, 1.17.2 {@code :122-139}, 1.23.0 {@code :174-192}). When the current exchange
 * alone exceeds the limits it is handed over whole, and {@link
 * MemoryChatMemoryProvider#oversizedWindows()} counts it: the model is never sent a request without
 * the question. Turns outside the view stay in working memory, where extraction and compaction see
 * them.
 *
 * <p><b>{@code clear()} and {@code set} act on that view.</b> LangChain4j treats the view as the
 * whole conversation ({@link ChatView}): {@link #clear()} takes the view's turns out of the
 * conversation and nothing else, staged memories included; adding back an instance the view handed
 * out puts its turn back in place, as it was. {@code set} keeps the view's instances it is given,
 * takes out the ones it is not, and adds new ones. To erase a conversation, staged memories and
 * all, use {@link #forget()}.
 *
 * <p><b>System messages.</b> An equal system message is not added again; a different one replaces
 * it. LangChain4j's {@code MessageWindowChatMemory} does the same, appending the replacement at the
 * end unless {@code alwaysKeepSystemMessageFirst} is set (1.17.0+); this memory always keeps it
 * first, where model APIs expect it.
 *
 * <p>The asynchronous methods (LangChain4j 1.20.0+) run the blocking call on the provider's
 * executor; a question added that way is off the invocation's thread, and LangChain4j names no
 * invocation to a chat memory (langchain4j/langchain4j#7047 proposes it), so its failure is not
 * marked (counted by {@link MemoryChatMemoryProvider#unattributedQuestions()}).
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

  private ChatView view() {
    return provider.view(scope);
  }

  @Override
  public void add(ChatMessage message) {
    Objects.requireNonNull(message, "message");
    var now = provider.clock().instant();
    var view = view();
    var restored = view.takeCleared(message);
    if (restored != null) {
      provider.sessions().restoreTurn(scope, restored, now);
      return;
    }
    if (view.turnOf(message) != null) {
      return; // Already the turn it shows: adding it again changes nothing.
    }
    var turn = ChatMessages.toTurn(message, now);
    if (turn.role() == MemoryMessage.Role.SYSTEM) {
      provider.sessions().setSystemMessage(scope, turn, now);
      return;
    }
    var stored =
        provider
            .sessions()
            .appendTurn(scope, turn, now, (s, memory) -> dataWith(memory, s, message));
    view.stored(stored, message);
    if (stored.role() == MemoryMessage.Role.USER) {
      provider.turns().claimQuestion(scope, stored);
    } else {
      provider.turns().attribute(scope, stored);
    }
  }

  /** The session's data with the new turn's tool data, and none for turns no longer in it. */
  private static Map<String, String> dataWith(
      WorkingMemory memory, MemoryMessage stored, ChatMessage message) {
    var present = new HashSet<String>();
    for (var turn : memory.contextMessages()) {
      present.add(ToolCalls.keyOf(turn));
    }
    var next = new LinkedHashMap<String, String>();
    for (var entry : memory.data().entrySet()) {
      if (!entry.getKey().startsWith(ToolCalls.PREFIX) || present.contains(entry.getKey())) {
        next.put(entry.getKey(), entry.getValue());
      }
    }
    ToolCalls.encode(message).ifPresent(value -> next.put(ToolCalls.keyOf(stored), value));
    return next;
  }

  @Override
  public List<ChatMessage> messages() {
    var session = provider.sessions().get(scope, provider.clock().instant());
    if (session.isEmpty()) {
      return new ArrayList<>(view().show(List.of(), Map.of()));
    }
    var memory = session.get();
    return new ArrayList<>(view().show(window(memory), memory.data()));
  }

  /** The turns {@link #messages()} hands over; see the class documentation. */
  private List<MemoryMessage> window(WorkingMemory memory) {
    var data = memory.data();
    var system = new ArrayList<MemoryMessage>();
    var rest = new ArrayList<MemoryMessage>();
    for (var turn : memory.contextMessages()) {
      (turn.role() == MemoryMessage.Role.SYSTEM ? system : rest).add(turn);
    }
    var current = provider.turns().currentQuestion(scope).orElse(null);
    var anchor = -1;
    for (var i = rest.size() - 1; i >= 0; i--) {
      var turn = rest.get(i);
      if (current != null ? turn.isSameTurnAs(current) : turn.role() == MemoryMessage.Role.USER) {
        anchor = i;
        break;
      }
    }
    if (anchor < 0 && current != null) {
      for (var i = rest.size() - 1; i >= 0 && anchor < 0; i--) {
        if (rest.get(i).role() == MemoryMessage.Role.USER) {
          anchor = i;
        }
      }
    }
    var exchange = anchor < 0 ? List.<MemoryMessage>of() : rest.subList(anchor, rest.size());
    var earlier = anchor < 0 ? rest : rest.subList(0, anchor);

    var budget = (long) memory.maxTokens() * 4;
    var limit = provider.maxMessages();
    long characters = 0;
    for (var turn : system) {
      characters += turn.content().length();
    }
    for (var turn : exchange) {
      characters += turn.content().length();
    }
    var count = system.size() + exchange.size();
    if (characters > budget || (limit > 0 && count > limit)) {
      provider.oversized();
    }
    var groups = groups(earlier, data);
    var chosen = new ArrayList<List<MemoryMessage>>();
    for (var g = groups.size() - 1; g >= 0; g--) {
      var group = groups.get(g);
      if (group.getFirst().role() == MemoryMessage.Role.TOOL) {
        break; // A tool result whose request is gone.
      }
      long size = 0;
      for (var turn : group) {
        size += turn.content().length();
      }
      if (characters + size > budget || (limit > 0 && count + group.size() > limit)) {
        break;
      }
      characters += size;
      count += group.size();
      chosen.add(group);
    }
    Collections.reverse(chosen);
    var window = new ArrayList<MemoryMessage>(count);
    window.addAll(system);
    chosen.forEach(window::addAll);
    window.addAll(exchange);
    return window;
  }

  /** Turns grouped so a tool request stays with its results: each group starts a non-tool turn. */
  private static List<List<MemoryMessage>> groups(
      List<MemoryMessage> turns, Map<String, String> data) {
    var groups = new ArrayList<List<MemoryMessage>>();
    for (var turn : turns) {
      if (turn.role() == MemoryMessage.Role.TOOL && !groups.isEmpty()) {
        groups.getLast().add(turn);
      } else {
        var group = new ArrayList<MemoryMessage>();
        group.add(turn);
        groups.add(group);
      }
    }
    return groups;
  }

  /**
   * Takes the turns of the last view out of the conversation (LangChain4j reads {@link
   * #messages()}, clears and adds back what it keeps). Turns outside the view stay, and so do
   * staged memories; adding back an instance the view handed out puts its turn back as it was. To
   * erase the conversation, use {@link #forget()}.
   */
  @Override
  public void clear() {
    var view = view();
    var last = view.last();
    if (last == null) {
      last = messages();
    }
    var turns = new ArrayList<MemoryMessage>();
    var byTurn = new IdentityHashMap<MemoryMessage, ChatMessage>();
    for (var message : last) {
      var turn = view.turnOf(message);
      if (turn != null && turn.role() != MemoryMessage.Role.SYSTEM) {
        turns.add(turn);
        byTurn.put(turn, message);
      }
    }
    var removed = provider.sessions().removeTurns(scope, turns, provider.clock().instant());
    var taken = new IdentityHashMap<ChatMessage, MemoryMessage>();
    for (var stored : removed) {
      for (var turn : turns) {
        if (stored.isSameTurnAs(turn)) {
          taken.put(byTurn.get(turn), stored);
        }
      }
    }
    view.cleared(taken);
  }

  /**
   * Erases the conversation: the session is deleted through the discard path (#294), and what was
   * staged from it is reported as cleared. Unlike {@link #clear()}, which LangChain4j calls to
   * rewrite what it was shown.
   */
  public void forget() {
    provider.sessions().delete(scope, provider.clock().instant());
    provider.forget(scope);
  }

  /**
   * Replaces the last view with {@code messages} (LangChain4j 1.17.0+ calls this to rewrite tool
   * results it compensated, on a copy of {@link #messages()}): instances of the view it is given
   * stay as they are, instances of the view it is not given are taken out, and new instances are
   * added. Turns outside the view, and staged memories, stay. No {@code @Override}: the method is
   * absent from 1.6.0's interface.
   */
  public void set(Iterable<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var view = view();
    var last = view.last();
    if (last == null) {
      last = messages();
    }
    var given = Collections.newSetFromMap(new IdentityHashMap<ChatMessage, Boolean>());
    var incoming = new ArrayList<ChatMessage>();
    for (var message : messages) {
      given.add(message);
      incoming.add(message);
    }
    var shown = new ArrayList<MemoryMessage>(last.size());
    var gone = new ArrayList<MemoryMessage>();
    var kept = Collections.newSetFromMap(new IdentityHashMap<ChatMessage, Boolean>());
    for (var message : last) {
      var turn = view.turnOf(message);
      shown.add(turn);
      if (given.contains(message)) {
        kept.add(message);
      } else if (turn != null && turn.role() != MemoryMessage.Role.SYSTEM) {
        gone.add(turn);
      }
    }
    var now = provider.clock().instant();
    provider.sessions().removeTurns(scope, gone, now);
    view.invalidate();
    for (var i = 0; i < incoming.size(); i++) {
      var message = incoming.get(i);
      if (kept.contains(message)) {
        continue;
      }
      // A message given where the view had one it was not given replaces it in place (a
      // compensated tool result keeps its place after its request); others are added.
      var replaced = i < last.size() && !given.contains(last.get(i)) ? shown.get(i) : null;
      if (replaced != null && replaced.role() != MemoryMessage.Role.SYSTEM) {
        replaceAt(message, replaced, now);
      } else {
        add(message);
      }
    }
  }

  /** Stores {@code message} in the place, and with the time, of the turn it replaces. */
  private void replaceAt(ChatMessage message, MemoryMessage replaced, java.time.Instant now) {
    var turn = ChatMessages.toTurn(message, replaced.createdAt());
    provider.sessions().restoreTurn(scope, turn, now);
    ToolCalls.encode(message)
        .ifPresent(
            value ->
                provider
                    .sessions()
                    .update(scope, now, memory -> memory.withData(ToolCalls.keyOf(turn), value)));
    view().stored(turn, message);
    if (turn.role() == MemoryMessage.Role.USER) {
      provider.turns().claimQuestion(scope, turn);
    } else {
      provider.turns().attribute(scope, turn);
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
