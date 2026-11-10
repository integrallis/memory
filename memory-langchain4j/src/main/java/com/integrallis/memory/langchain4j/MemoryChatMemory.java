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
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * as one new turn, under the session's lock. What a turn's text cannot hold is kept with it in the
 * session: a tool request's ids, names and arguments and a tool result's id and tool name ({@link
 * ToolCalls}), and a user message's name and parts, images, audio, video and PDF files included
 * ({@link ContentParts}); a part of any other type is refused when the message is added, not
 * dropped. So a message is rebuilt as it was, after a restart too.
 *
 * <p><b>Failed questions are marked by identity.</b> With a {@link ConversationCaptureListener}
 * built on the same {@link MemoryChatMemoryProvider}, the user message added on an invocation's
 * thread is that invocation's question, the other turns it adds on its thread are its own too, and
 * the listener marks them all failed if the model call fails ({@link InvocationTurns}). A turn
 * added on a thread with no invocation on it (a streaming response, an asynchronous service's add,
 * an application's own add) belongs to no invocation and is never marked by another's failure. No
 * words are compared.
 *
 * <p><b>{@link #messages()} is a view.</b> It is the session's {@code contextMessages()}, so failed
 * turns are never handed back, windowed by this library: the system message first, then, when
 * compaction has folded earlier turns, a system note with the session's summary (so that context is
 * not lost to the model), then the turns of the current exchange (the current invocation's
 * question, else the newest question, and everything added since, its tool rounds included),
 * always, then the newest earlier turns that fit the session's token budget and the provider's
 * message limit, whole tool groups only (a tool request with its results), as LangChain4j's {@code
 * MessageWindowChatMemory} evicts them (1.6.0 {@code :77-94}, 1.17.2 {@code :122-139}, 1.23.0
 * {@code :174-192}). When the current exchange alone exceeds the limits it is handed over whole,
 * and {@link MemoryChatMemoryProvider#oversizedWindows()} counts it: the model is never sent a
 * request without the question. Turns outside the view stay in working memory.
 *
 * <p><b>{@code clear()} and {@code set} act on the view they were given ({@link ChatView}).</b>
 * Each call of {@link #messages()} hands out new message objects; {@link #clear()} removes the
 * turns of the view whose objects are added back, those not added back, and no others. It is
 * deferred: the objects added back name the view (else the view the clearing thread last read), and
 * it completes at the next read, new add, {@code set} or {@code clear}. A conversation's operations
 * are serialized, so a clear completing on one thread cannot race another adding back. {@code set}
 * keeps the objects of its view it is given, removes the others, puts a replacement in its place
 * and adds new ones. Turns of another reader's view, turns outside the view and staged memories
 * stay. To erase a conversation, staged memories and all, use {@link #forget()}. A wrapper that
 * copies the messages it is handed defeats this: a copy is recognised by being equal to an object
 * of the view, counted ({@link MemoryChatMemoryProvider#copiedMessages()}) and reported once; it is
 * treated as the object it copies, is attributed to no invocation and is never marked failed.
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

  /** How the summary of folded turns is introduced in the view. */
  static final String SUMMARY_NOTE = "Summary of the earlier conversation:\n";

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

  private ChatView views() {
    return provider.view(scope);
  }

  @Override
  public void add(ChatMessage message) {
    Objects.requireNonNull(message, "message");
    var views = views();
    synchronized (views) {
      add(views, message);
    }
  }

  private void add(ChatView views, ChatMessage message) {
    var now = provider.clock().instant();
    var restored = views.takeRemoved(message);
    if (restored != null) {
      provider.sessions().restoreTurn(scope, restored, now);
      var view = views.viewOf(message);
      if (view != null) {
        views.readded(view, message);
      }
      return;
    }
    var view = views.viewOf(message);
    if (view != null) {
      views.readded(view, message); // An object a view handed out: its turn is stored already.
      return;
    }
    if (views.alreadyStored(message)) {
      return;
    }
    if (views.clearPending()) {
      var copied = views.readdedCopy(message);
      if (copied != null) {
        provider.copied();
        var turn = views.takeRemoved(copied);
        if (turn != null) {
          provider.sessions().restoreTurn(scope, turn, now);
        }
        return;
      }
    }
    completePendingClear();
    append(message, now);
  }

  /** Stores a new message as a new turn, with what its text cannot hold, and attributes it. */
  private void append(ChatMessage message, Instant now) {
    var turn = ChatMessages.toTurn(message, now);
    if (turn.role() == MemoryMessage.Role.SYSTEM) {
      provider.sessions().setSystemMessage(scope, turn, now);
      return;
    }
    var parts =
        message instanceof UserMessage user ? ContentParts.encode(user) : Optional.<String>empty();
    var tools = ToolCalls.encode(message);
    var stored =
        provider
            .sessions()
            .appendTurn(scope, turn, now, (s, memory) -> dataWith(memory, s, tools, parts));
    views().stored(message, stored);
    if (stored.role() == MemoryMessage.Role.USER) {
      provider.turns().claimQuestion(scope, stored);
    } else {
      provider.turns().attribute(scope, stored);
    }
  }

  /** The session's data with the new turn's kept parts, and none for turns no longer in it. */
  private static Map<String, String> dataWith(
      WorkingMemory memory, MemoryMessage stored, Optional<String> tools, Optional<String> parts) {
    var present = new HashSet<String>();
    for (var turn : memory.contextMessages()) {
      present.add(ToolCalls.keyOf(turn));
      present.add(ContentParts.keyOf(turn));
    }
    var next = new LinkedHashMap<String, String>();
    for (var entry : memory.data().entrySet()) {
      var key = entry.getKey();
      var kept = !key.startsWith(ToolCalls.PREFIX) && !key.startsWith(ContentParts.PREFIX);
      if (kept || present.contains(key)) {
        next.put(key, entry.getValue());
      }
    }
    tools.ifPresent(value -> next.put(ToolCalls.keyOf(stored), value));
    parts.ifPresent(value -> next.put(ContentParts.keyOf(stored), value));
    return next;
  }

  /** Completes a pending {@code clear()}: removes its view's turns that were not added back. */
  private void completePendingClear() {
    var views = views();
    var gone = views.completeClear();
    if (gone.isEmpty()) {
      return;
    }
    var turns = gone.stream().map(ChatView.Gone::turn).toList();
    var removed = provider.sessions().removeTurns(scope, turns, provider.clock().instant());
    for (var entry : gone) {
      for (var stored : removed) {
        if (stored.isSameTurnAs(entry.turn())) {
          views.removed(entry.message(), stored);
        }
      }
    }
  }

  @Override
  public List<ChatMessage> messages() {
    synchronized (views()) {
      return read();
    }
  }

  private List<ChatMessage> read() {
    completePendingClear();
    var view = new ChatView.View();
    var session = provider.sessions().get(scope, provider.clock().instant());
    if (session.isPresent()) {
      var memory = session.get();
      var data = memory.data();
      var window = window(memory);
      var system = 0;
      while (system < window.size() && window.get(system).role() == MemoryMessage.Role.SYSTEM) {
        system++;
      }
      for (var i = 0; i < window.size(); i++) {
        if (i == system && memory.summary().isPresent()) {
          var note = SystemMessage.from(SUMMARY_NOTE + memory.summary().get());
          view.messages.add(note);
          view.turns.put(note, null);
        }
        var turn = window.get(i);
        var message = rebuild(turn, data);
        view.messages.add(message);
        view.turns.put(message, turn);
      }
      if (system == window.size() && memory.summary().isPresent()) {
        var note = SystemMessage.from(SUMMARY_NOTE + memory.summary().get());
        view.messages.add(note);
        view.turns.put(note, null);
      }
    }
    views().register(view);
    return new ArrayList<>(view.messages);
  }

  private static ChatMessage rebuild(MemoryMessage turn, Map<String, String> data) {
    return ContentParts.rebuild(turn, data)
        .map(ChatMessage.class::cast)
        .orElseGet(() -> ToolCalls.rebuild(turn, data));
  }

  /** The turns {@link #messages()} hands over; see the class documentation. */
  private List<MemoryMessage> window(WorkingMemory memory) {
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
    long characters = memory.summary().map(String::length).orElse(0);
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
    var groups = groups(earlier);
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
  private static List<List<MemoryMessage>> groups(List<MemoryMessage> turns) {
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
   * Removes, from the conversation, the turns of the view whose objects are added back next that
   * are not added back (LangChain4j reads {@link #messages()}, clears and adds back what it keeps),
   * and no others: other readers' turns, turns outside the view and staged memories stay. The
   * removal happens when the clear completes: at the next read, the next new message, or the next
   * {@code set} or {@code clear}; a clear nothing was added back to removes the view last read on
   * the clearing thread. To erase the conversation, use {@link #forget()}.
   */
  @Override
  public void clear() {
    var views = views();
    synchronized (views) {
      completePendingClear();
      views.openClear();
    }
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
   * Replaces the view that issued {@code messages}' objects (LangChain4j 1.17.0+ calls this to
   * rewrite tool results it compensated, on a copy of {@link #messages()}): the view's objects it
   * is given stay as they are, the view's objects it is not given are removed, a message given
   * where the view had one it was not given replaces it in place, and other new messages are added.
   * Turns of other views and outside the view, and staged memories, stay. No {@code @Override}: the
   * method is absent from 1.6.0's interface.
   */
  public void set(Iterable<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var views = views();
    synchronized (views) {
      set(views, messages);
    }
  }

  private void set(ChatView views, Iterable<ChatMessage> messages) {
    completePendingClear();
    var incoming = new ArrayList<ChatMessage>();
    messages.forEach(incoming::add);
    ChatView.View view = null;
    for (var message : incoming) {
      view = views.viewOf(message);
      if (view != null) {
        break;
      }
    }
    var copies = false;
    if (view == null) {
      var here = views.lastReadHere();
      if (here != null && incoming.stream().anyMatch(here.messages::contains)) {
        view = here;
        copies = true;
        provider.copied();
      }
    }
    if (view == null) {
      incoming.forEach(this::add);
      return;
    }
    // Which of the view's objects each given message keeps: itself, or, from a wrapper that copies,
    // the first equal object not yet taken.
    var keeps = new IdentityHashMap<ChatMessage, ChatMessage>();
    var taken = Collections.newSetFromMap(new IdentityHashMap<ChatMessage, Boolean>());
    for (var message : incoming) {
      if (view.holds(message)) {
        keeps.put(message, message);
        taken.add(message);
      }
    }
    if (copies) {
      for (var message : incoming) {
        if (keeps.containsKey(message)) {
          continue;
        }
        for (var shown : view.messages) {
          if (!taken.contains(shown) && shown.equals(message)) {
            keeps.put(message, shown);
            taken.add(shown);
            break;
          }
        }
      }
    }
    var now = provider.clock().instant();
    var gone = new ArrayList<MemoryMessage>();
    for (var shown : view.messages) {
      var turn = view.turns.get(shown);
      if (turn != null && !taken.contains(shown) && turn.role() != MemoryMessage.Role.SYSTEM) {
        gone.add(turn);
      }
    }
    var removed = provider.sessions().removeTurns(scope, gone, now);
    for (var shown : view.messages) {
      for (var stored : removed) {
        var turn = view.turns.get(shown);
        if (turn != null && stored.isSameTurnAs(turn)) {
          views.removed(shown, stored);
        }
      }
    }
    for (var i = 0; i < incoming.size(); i++) {
      var message = incoming.get(i);
      if (keeps.containsKey(message)) {
        continue;
      }
      var at = i < view.messages.size() ? view.messages.get(i) : null;
      var replaced = at != null && !taken.contains(at) ? view.turns.get(at) : null;
      if (replaced != null && replaced.role() != MemoryMessage.Role.SYSTEM) {
        views.takeRemoved(at);
        replaceAt(message, replaced, now);
      } else {
        add(message);
      }
    }
  }

  /** Stores {@code message} in the place, and with the time, of the turn it replaces. */
  private void replaceAt(ChatMessage message, MemoryMessage replaced, Instant now) {
    var turn = ChatMessages.toTurn(message, replaced.createdAt());
    var parts =
        message instanceof UserMessage user ? ContentParts.encode(user) : Optional.<String>empty();
    provider.sessions().restoreTurn(scope, turn, now);
    ToolCalls.encode(message)
        .ifPresent(
            value ->
                provider
                    .sessions()
                    .update(scope, now, memory -> memory.withData(ToolCalls.keyOf(turn), value)));
    parts.ifPresent(
        value ->
            provider
                .sessions()
                .update(scope, now, memory -> memory.withData(ContentParts.keyOf(turn), value)));
    views().stored(message, turn);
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
