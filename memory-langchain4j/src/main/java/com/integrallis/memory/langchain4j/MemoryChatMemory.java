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
import com.integrallis.memory.core.WorkingMemorySessions;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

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
 * as one new turn. What a turn's text cannot hold is kept with it in the session: a tool request's
 * ids, names and arguments and a tool result's id and tool name ({@link ToolCalls}), and a user
 * message's name and parts, images, audio, video and PDF files included ({@link ContentParts}),
 * large data as session attachments; a part of any other type is refused when the message is added,
 * not dropped. So a message is rebuilt as it was, after a restart too. What is kept for a turn
 * stays as long as the turn does, hidden or not.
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
 * turns are never handed back, without the turns hidden from LangChain4j (below), windowed by this
 * library: the system message first, then, when compaction has folded earlier turns, a system note
 * with the session's summary (so that context is not lost to the model), then the turns of the
 * current exchange (the current invocation's question, else the newest question, and everything
 * added since, its tool rounds included), always, then the newest earlier turns that fit the
 * session's token budget and the provider's message limit, whole tool groups only (a tool request
 * with its results), as LangChain4j's {@code MessageWindowChatMemory} evicts them (1.6.0 {@code
 * :77-94}, 1.17.2 {@code :122-139}, 1.23.0 {@code :174-192}). A message's parts count toward the
 * budget at their stored size. When the current exchange alone exceeds the limits it is handed over
 * whole, and {@link MemoryChatMemoryProvider#oversizedWindows()} counts it: the model is never sent
 * a request without the question. Turns outside the view stay in working memory.
 *
 * <p><b>Nothing is ever removed from working memory by {@code clear()} or {@code set}.</b> Each
 * call of {@link #messages()} hands out new message objects. A turn LangChain4j takes out is
 * <em>hidden</em> ({@link WorkingMemory#HIDDEN_PREFIX}): it takes the failed turns' path, left out
 * of {@code contextMessages()} and of extraction, still in the transcript for erasure and audit
 * (compaction may fold it, and leaves it out of the summary), and shown again if one of its objects
 * is added back. An answer an output guardrail rejected is hidden at its invocation's outcome too,
 * whatever the outcome: LangChain4j keeps it in memory when the reprompt that follows succeeds.
 *
 * <ul>
 *   <li>{@link #clear()} on an invocation's thread (LangChain4j's output guardrail reads, clears
 *       and adds back what it keeps) records that the invocation cleared the view it last read, and
 *       stores nothing; objects of that view added back are kept, by identity. At the invocation's
 *       outcome, reported by its id, the view's turns not added back are hidden. Until then only
 *       that invocation's own reads leave them out, so a concurrent invocation on the same
 *       conversation is never affected by a clear in progress.
 *   <li>{@link #clear()} with no invocation on the thread (an application's own call) hides every
 *       turn of the conversation but its system message, at once, whichever thread read it last;
 *       LangChain4j sets the system message at every call. To erase the conversation, staged
 *       memories included, use {@link #forget()}.
 *   <li>{@code set} acts on the view that issued the objects it is given: it keeps that view's
 *       objects it is given, hides the ones it is not, puts a replacement right after the message
 *       it replaces (which is hidden), and adds new ones. Given objects of no kept view, it hides
 *       the conversation as {@code clear()} does and adds them.
 * </ul>
 *
 * <p>A wrapper that copies the messages it is handed defeats identity. Inside an invocation's own
 * clear and re-add, a copy equal to an object of the cleared view is taken as that object, counted
 * ({@link MemoryChatMemoryProvider#copiedMessages()}) and reported once; a copy of the summary note
 * is recognised by its {@value #SUMMARY_NOTE_MARKER} start and never stored. Equality is used
 * nowhere else: a message from another invocation is always a new turn. A copy is attributed to no
 * invocation and never marked failed.
 *
 * <p><b>One lock.</b> Every operation runs inside {@code WorkingMemorySessions.serialized} for the
 * conversation's session, and takes no other lock that it would wait for while holding it. An
 * application may call this memory inside {@code serialized} for the same session: the lock is
 * reentrant, and no order can be inverted.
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

  /** How the summary of folded turns starts in the view; a system message starting so is a note. */
  static final String SUMMARY_NOTE_MARKER = "Summary of the earlier conversation:";

  /** How the summary of folded turns is introduced in the view. */
  static final String SUMMARY_NOTE = SUMMARY_NOTE_MARKER + "\n";

  /** Session data marking a turn hidden, keyed by the turn's time: the core's marker. */
  static final String HIDDEN = WorkingMemory.HIDDEN_PREFIX;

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

  private InvocationTurns turns() {
    return provider.turns();
  }

  private WorkingMemorySessions sessions() {
    return provider.sessions();
  }

  /** Runs {@code body} under the session's lock, the only lock this memory holds while working. */
  private <T> T locked(Supplier<T> body) {
    return sessions().serialized(scope, body);
  }

  private void locked(Runnable body) {
    locked(
        () -> {
          body.run();
          return null;
        });
  }

  // --- add -----------------------------------------------------------------------

  @Override
  public void add(ChatMessage message) {
    Objects.requireNonNull(message, "message");
    SessionProviders.sweepAll(provider.sessions());
    locked(() -> addLocked(message));
  }

  private void addLocked(ChatMessage message) {
    var now = provider.clock().instant();
    var entry = turns().innermost(scope);
    if (isSummaryNote(message)) {
      if (!handedOut(message, entry)) {
        provider.copied(); // A copy of the note: never stored.
      }
      return;
    }
    if (entry != null) {
      if (turns().readd(entry, message)) {
        unhide(shownBy(message, entry), shownTurn(message, entry), now);
        return;
      }
      var original = turns().readdCopy(entry, message);
      if (original != null) {
        provider.copied();
        unhide(shownBy(original, entry), shownTurn(original, entry), now);
        return;
      }
    }
    var shown = shownTurn(message, entry);
    if (shown != null) {
      // An object handed out or stored before: its turn is stored already.
      unhide(shownBy(message, entry), shown, now);
      return;
    }
    append(message, now);
  }

  /**
   * A user message's kept parts; refuses a part that cannot be rebuilt. Data to keep as attachments
   * is collected in {@code attachments}, for the caller to write in its own step.
   */
  private static Optional<String> encodeParts(ChatMessage message, List<String> attachments) {
    if (!(message instanceof UserMessage user)) {
      return Optional.empty();
    }
    return ContentParts.encode(
        user,
        data -> {
          attachments.add(data);
          return WorkingMemorySessions.attachmentId(data);
        });
  }

  private static boolean isSummaryNote(ChatMessage message) {
    return message instanceof SystemMessage system
        && system.text() != null
        && system.text().startsWith(SUMMARY_NOTE_MARKER);
  }

  /** The view that handed {@code message} out, or null. */
  private ChatView.View shownBy(ChatMessage message, InvocationTurns.Entry entry) {
    var last = entry == null ? null : turns().lastView(entry);
    if (last != null && last.holds(message)) {
      return last;
    }
    return views().viewOf(message);
  }

  /** Whether this memory handed {@code message} out in a view it still knows. */
  private boolean handedOut(ChatMessage message, InvocationTurns.Entry entry) {
    var last = entry == null ? null : turns().lastView(entry);
    return (last != null && last.holds(message)) || views().viewOf(message) != null;
  }

  /**
   * The turn {@code message} shows when this memory handed it out or stored it: in the views of the
   * running invocation, then the conversation's kept views, then the objects adds stored. Null when
   * it is new, or when it is a summary note this memory handed out (a note has no turn).
   */
  private MemoryMessage shownTurn(ChatMessage message, InvocationTurns.Entry entry) {
    if (entry != null) {
      var last = turns().lastView(entry);
      if (last != null && last.holds(message)) {
        return last.turns.get(message);
      }
    }
    var view = views().viewOf(message);
    if (view != null) {
      return view.turns.get(message);
    }
    return views().storedAs(message);
  }

  /** Stores a new message as a new turn, with what its text cannot hold, and attributes it. */
  private void append(ChatMessage message, Instant now) {
    var turn = ChatMessages.toTurn(message, now);
    if (turn.role() == MemoryMessage.Role.SYSTEM) {
      sessions().setSystemMessage(scope, turn, now, provider.writerTrust());
      return;
    }
    var attachments = new ArrayList<String>();
    var parts = encodeParts(message, attachments);
    var tools = ToolCalls.encode(message);
    // The attachments are written in the append's own step, after it has expired a lapsed session
    // (whose discard deletes that session's attachments), so the turn never refers to a deleted
    // one. The turn is claimed or attributed in that step too, under the session's lock and before
    // it is written: no extraction pass can read it before it is held as its invocation's.
    // A failed acknowledgement does not prove the turn was not stored. Keep its ownership
    // until the invocation outcome is persisted; marking a turn that was never stored is a no-op.
    var stored =
        sessions()
            .appendTurn(
                scope,
                turn,
                now,
                (s, memory) -> {
                  // Each linked to the turn it is kept for, so author erasure can tell whose it is.
                  attachments.forEach(data -> sessions().putAttachment(scope, s.turnId(), data));
                  var data = dataWith(memory, s, tools, parts);
                  if (s.role() == MemoryMessage.Role.USER) {
                    turns().claimQuestion(scope, s);
                  } else {
                    turns().attribute(scope, s);
                  }
                  if (turns().tracks(scope)) {
                    provider.busy(scope);
                  }
                  return data;
                },
                provider.writerTrust(),
                Speakers.authorship(
                    provider.speaker(), provider.subjectSpeaks(), id, scope, message));
    views().stored(message, stored);
  }

  /**
   * The session's data with the new turn's kept parts. What is kept for a turn goes only when the
   * turn itself is gone from the session (folded by compaction): a hidden or failed turn keeps it.
   */
  private static Map<String, String> dataWith(
      WorkingMemory memory, MemoryMessage stored, Optional<String> tools, Optional<String> parts) {
    var next = pruned(memory);
    tools.ifPresent(value -> next.put(ToolCalls.keyOf(stored), value));
    parts.ifPresent(value -> next.put(ContentParts.keyOf(stored), value));
    return next;
  }

  /** The session's data without what was kept for turns no longer in the session. */
  private static LinkedHashMap<String, String> pruned(WorkingMemory memory) {
    var present = new HashSet<String>();
    for (var turn : memory.messages()) {
      present.add(turn.turnId());
    }
    var next = new LinkedHashMap<String, String>();
    for (var entry : memory.data().entrySet()) {
      var key = entry.getKey();
      var at = keptFor(key);
      if (at == null || present.contains(at)) {
        next.put(key, entry.getValue());
      }
    }
    return next;
  }

  /** The turn id a data key is kept for, or null for a key that is not this memory's. */
  private static String keptFor(String key) {
    for (var prefix : List.of(ToolCalls.PREFIX, ContentParts.PREFIX, HIDDEN)) {
      if (key.startsWith(prefix)) {
        return key.substring(prefix.length());
      }
    }
    return null;
  }

  // --- hiding --------------------------------------------------------------------

  /** Hides these turns from LangChain4j's views; nothing is removed. */
  static void hide(
      MemoryChatMemoryProvider provider,
      MemoryScope scope,
      Collection<MemoryMessage> turns,
      Instant now) {
    if (turns.isEmpty()) {
      return;
    }
    var sessions = provider.sessions();
    sessions.serialized(
        scope,
        () -> {
          var views = provider.existingView(scope);
          if (views != null) {
            views.hid();
          }
          return sessions.hideTurns(scope, turns, false, now);
        });
  }

  /** Hides every turn of the conversation but its system message. */
  private void hideAll(Instant now) {
    var memory = sessions().get(scope, now).orElse(null);
    if (memory != null) {
      hide(provider, scope, memory.messages(), now);
    }
  }

  /**
   * Shows a hidden turn again, when one of its objects is added back. {@code view} is the view that
   * handed the object out, or null: when nothing was hidden since that view was read, its turn is
   * not hidden, and the session is not read again (LangChain4j adds a whole view back).
   */
  private void unhide(ChatView.View view, MemoryMessage turn, Instant now) {
    if (turn == null || (view != null && view.hides == views().hides())) {
      return;
    }
    var entry = turns().innermost(scope);
    if (entry != null && turns().isRejected(entry, turn)) {
      return; // An answer this invocation's guardrail rejected is never shown again by it.
    }
    sessions().showTurn(scope, turn, now);
  }

  private static WorkingMemory withData(WorkingMemory memory, Map<String, String> data) {
    return new WorkingMemory(
        memory.scope(),
        memory.messages(),
        memory.summary(),
        memory.staged(),
        data,
        memory.maxTokens(),
        memory.ttl(),
        memory.createdAt(),
        memory.lastAccessedAt());
  }

  // --- messages ------------------------------------------------------------------

  @Override
  public List<ChatMessage> messages() {
    SessionProviders.sweepAll(provider.sessions());
    return locked(this::read);
  }

  private List<ChatMessage> read() {
    var entry = turns().innermost(scope);
    var pending = entry == null ? List.<MemoryMessage>of() : turns().pendingHide(entry);
    var view = new ChatView.View();
    var session = sessions().get(scope, provider.clock().instant());
    if (session.isPresent()) {
      var memory = session.get();
      var data = memory.data();
      var context = new HashSet<String>();
      memory.contextMessages().forEach(turn -> context.add(turn.turnId()));
      var visible = new ArrayList<MemoryMessage>();
      for (var turn : memory.messages()) {
        var shown =
            context.contains(turn.turnId()) && pending.stream().noneMatch(turn::isSameTurnAs);
        // An answer this invocation's guardrail rejected is hidden from everyone else at once;
        // the invocation's own reads still show it until its outcome, as LangChain4j's reprompt and
        // its removal by position expect.
        var rejected = entry != null && !turn.isFailed() && turns().isRejected(entry, turn);
        // A question decided without an outcome (marked failed on a guess) stays in its own
        // invocation's view: if the invocation is alive after all, its requests are unchanged.
        var decided = entry != null && turns().isDecided(entry, turn);
        if (shown || rejected || decided) {
          visible.add(turn);
        }
      }
      var window = window(memory, visible);
      var system = 0;
      while (system < window.size() && window.get(system).role() == MemoryMessage.Role.SYSTEM) {
        system++;
      }
      for (var i = 0; i <= window.size(); i++) {
        if (i == system && memory.summary().isPresent()) {
          var note = SystemMessage.from(SUMMARY_NOTE + memory.summary().get());
          view.messages.add(note);
          view.turns.put(note, null);
        }
        if (i == window.size()) {
          break;
        }
        var turn = window.get(i);
        var message = rebuild(turn, data);
        view.messages.add(message);
        view.turns.put(message, turn);
      }
    }
    views().register(view);
    if (entry != null) {
      turns().viewed(entry, view);
      // A streaming invocation's model request is built from this read; the rest of it (its answer,
      // its tool rounds, its guardrails) runs on the model's callback thread, so it leaves the
      // caller's thread now, and a later call on that thread is never taken for it.
      turns().readForRequest(entry);
    }
    return new ArrayList<>(view.messages);
  }

  private ChatMessage rebuild(MemoryMessage turn, Map<String, String> data) {
    return ContentParts.rebuild(turn, data, attachment -> sessions().attachment(scope, attachment))
        .map(ChatMessage.class::cast)
        .orElseGet(() -> ToolCalls.rebuild(turn, data));
  }

  /** The turns {@link #messages()} hands over; see the class documentation. */
  private List<MemoryMessage> window(WorkingMemory memory, List<MemoryMessage> visible) {
    var data = memory.data();
    var system = new ArrayList<MemoryMessage>();
    var rest = new ArrayList<MemoryMessage>();
    for (var turn : visible) {
      (turn.role() == MemoryMessage.Role.SYSTEM ? system : rest).add(turn);
    }
    var current = turns().currentQuestion(scope).orElse(null);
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
      characters += size(turn, data);
    }
    for (var turn : exchange) {
      characters += size(turn, data);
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
        size += size(turn, data);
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

  /** A turn's size toward the budget: its text and its kept parts. */
  private static long size(MemoryMessage turn, Map<String, String> data) {
    return turn.content().length() + ContentParts.characters(turn, data);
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

  // --- clear, forget, set ----------------------------------------------------------

  /**
   * Removes nothing from working memory. On an invocation's thread, records that the invocation
   * cleared the view it last read: objects of that view added back are kept, and at the
   * invocation's outcome the view's turns not added back are hidden. With no invocation on the
   * thread, hides every turn of the conversation but its system message, at once. A hidden turn is
   * left out of every later view, stays in working memory, and is shown again if one of its objects
   * is added back. To erase the conversation, use {@link #forget()}.
   */
  @Override
  public void clear() {
    SessionProviders.sweepAll(provider.sessions());
    locked(
        () -> {
          var entry = turns().innermost(scope);
          // An invocation that is stale or decided is a guess that it is gone: a clear on its
          // thread is the application's, for every thread.
          if (entry != null && !turns().isDoubtful(entry) && turns().openClear(entry)) {
            return;
          }
          hideAll(provider.clock().instant());
        });
  }

  /**
   * Erases the conversation: the session is deleted through the discard path (#294), with its
   * attachments, and what was staged from it is reported as cleared. Unlike {@link #clear()}, which
   * LangChain4j calls to rewrite what it was shown.
   */
  public void forget() {
    sessions().delete(scope, provider.clock().instant());
    provider.forget(scope);
  }

  /**
   * Rewrites the view that issued {@code messages}' objects (LangChain4j 1.17.0+ calls this to
   * rewrite tool results it compensated, on a copy of {@link #messages()}): the view's objects it
   * is given stay as they are, the view's objects it is not given are hidden, a message given where
   * the view had one it was not given goes right after it, and other new messages are added. Given
   * objects of no kept view, hides the conversation as {@link #clear()} with no invocation does and
   * adds them. Nothing is removed. No {@code @Override}: the method is absent from 1.6.0's
   * interface.
   */
  public void set(Iterable<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    SessionProviders.sweepAll(provider.sessions());
    var incoming = new ArrayList<ChatMessage>();
    messages.forEach(incoming::add);
    locked(() -> setLocked(incoming));
  }

  private void setLocked(List<ChatMessage> incoming) {
    var now = provider.clock().instant();
    var entry = turns().innermost(scope);
    var last = entry == null ? null : turns().lastView(entry);
    ChatView.View view = null;
    if (last != null && incoming.stream().anyMatch(last::holds)) {
      view = last;
    }
    for (var i = 0; view == null && i < incoming.size(); i++) {
      view = views().viewOf(incoming.get(i));
    }
    // A wrapper that copies: equality, only against the invocation's own view.
    var copies = false;
    if (view == null && last != null && incoming.stream().anyMatch(last.messages::contains)) {
      view = last;
      copies = true;
      provider.copied();
    }
    if (view == null) {
      hideAll(now);
      incoming.forEach(this::addLocked);
      return;
    }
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
    var gone = new ArrayList<MemoryMessage>();
    for (var shown : view.messages) {
      var turn = view.turns.get(shown);
      if (turn != null && !taken.contains(shown) && turn.role() != MemoryMessage.Role.SYSTEM) {
        gone.add(turn);
      }
    }
    hide(provider, scope, gone, now);
    for (var shown : taken) {
      unhide(view, view.turns.get(shown), now);
    }
    for (var i = 0; i < incoming.size(); i++) {
      var message = incoming.get(i);
      if (keeps.containsKey(message)) {
        continue;
      }
      var at = i < view.messages.size() ? view.messages.get(i) : null;
      var replaced = at != null && !taken.contains(at) ? view.turns.get(at) : null;
      if (replaced != null
          && replaced.role() != MemoryMessage.Role.SYSTEM
          && !isSummaryNote(message)) {
        insertAfter(replaced, message, now);
      } else {
        addLocked(message);
      }
    }
  }

  /** Stores {@code message} right after the (hidden) turn it replaces, with a time of its own. */
  private void insertAfter(MemoryMessage replaced, ChatMessage message, Instant now) {
    var attachments = new ArrayList<String>();
    var parts = encodeParts(message, attachments);
    var tools = ToolCalls.encode(message);
    var stored = new MemoryMessage[1];
    sessions()
        .update(
            scope,
            now,
            memory -> {
              var list = new ArrayList<>(memory.messages());
              var at = list.size();
              var times = new HashSet<Instant>();
              for (var i = 0; i < list.size(); i++) {
                times.add(list.get(i).createdAt());
                if (list.get(i).isSameTurnAs(replaced)) {
                  at = i + 1;
                }
              }
              var time = replaced.createdAt().plusNanos(1);
              while (times.contains(time)) {
                time = time.plusNanos(1);
              }
              list.add(Math.min(at, list.size()), ChatMessages.toTurn(message, time));
              var next = memory.withMessages(list);
              stored[0] = next.messages().get(Math.min(at, list.size() - 1));
              var turnId = stored[0].turnId();
              attachments.forEach(data -> sessions().putAttachment(scope, turnId, data));
              var data = dataWith(next, stored[0], tools, parts);
              // Its writer's trust, as every other turn this memory appends records it (#658).
              if (provider
                      .writerTrust()
                      .compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED)
                  < 0) {
                data.put(
                    com.integrallis.memory.core.WorkingMemorySessions.TURN_TRUST_PREFIX
                        + stored[0].turnId(),
                    provider.writerTrust().declared());
              }
              return withData(next, data);
            },
            // The inserted turn's speaker (#460), as an appended turn records it.
            next ->
                stored[0] == null
                    ? Map.<String, Map<String, String>>of()
                    : Map.of(
                        stored[0].turnId(),
                        Speakers.authorship(
                            provider.speaker(), provider.subjectSpeaks(), id, scope, message)));
    if (stored[0] == null) {
      return; // The session is gone.
    }
    views().stored(message, stored[0]);
    if (stored[0].role() == MemoryMessage.Role.USER) {
      turns().claimQuestion(scope, stored[0]);
    } else {
      turns().attribute(scope, stored[0]);
    }
  }

  // --- asynchronous ----------------------------------------------------------------

  /**
   * {@link #add(ChatMessage)} for each message, on the provider's executor (1.20.0+). An invocation
   * on the calling thread is carried to the executor for the call, as the asynchronous methods are
   * called from within its guardrail's continuation.
   */
  public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
    var copy = List.copyOf(Objects.requireNonNull(messages, "messages"));
    var entry = turns().innermost(scope);
    return CompletableFuture.runAsync(
        () -> turns().runAs(entry, () -> copy.forEach(this::add)), provider.executor());
  }

  /** {@link #set(Iterable)} on the provider's executor (1.20.0+), as {@link #addAsync} does. */
  public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
    var copy = List.copyOf(Objects.requireNonNull(messages, "messages"));
    var entry = turns().innermost(scope);
    return CompletableFuture.runAsync(
        () -> turns().runAs(entry, () -> set(copy)), provider.executor());
  }

  /** {@link #messages()} on the provider's executor (1.20.0+), as {@link #addAsync} does. */
  public CompletableFuture<List<ChatMessage>> messagesAsync() {
    var entry = turns().innermost(scope);
    return CompletableFuture.supplyAsync(
        () -> {
          var out = new ArrayList<ChatMessage>();
          turns().runAs(entry, () -> out.addAll(messages()));
          return (List<ChatMessage>) out;
        },
        provider.executor());
  }
}
