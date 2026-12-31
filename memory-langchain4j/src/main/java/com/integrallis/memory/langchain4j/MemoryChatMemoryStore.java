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
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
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
 * <p><b>Failed questions (#349).</b> LangChain4j's chat memory saves the user's message through
 * this store before the model is called and never takes it back when the call fails, and a store is
 * handed only a memory id and the whole window. So take the store from a {@link
 * MemoryChatMemoryProvider} ({@link MemoryChatMemoryProvider#chatMemoryStore()}) and register the
 * {@link ConversationCaptureListener} built on that provider ({@code chatMemory(provider)}) on the
 * same AI Service. A save then hands each new turn to the provider in the step that stores it,
 * under the session's lock: a user message saved on an invocation's thread is that invocation's
 * question, the other turns it saves on its thread are its own, and the listener marks them failed
 * if the model call fails, by identity, before LangChain4j hands the failure to the application
 * ({@link InvocationTurns}). No words are compared and no timing is guessed. The listener writes
 * none of those turns itself. A store built with a constructor here has no provider: nothing marks
 * a failed question it saved, and it must not be paired with a listener on the same session. As
 * with {@link MemoryChatMemory}, a save on a thread with no invocation on it (an asynchronous or
 * reactive service, whose chat memory saves off the calling thread, or the {@code *Async} methods
 * here) belongs to no invocation, so its failure is not marked; {@link
 * MemoryChatMemoryProvider#unattributedQuestions()} counts such questions.
 *
 * <p>Drop-in for any {@code MessageWindowChatMemory} or {@code TokenWindowChatMemory}: the
 * application keeps its own windowing policy and this becomes where the window lives — and, unlike
 * an in-memory or SQL store, what lands here is the working-memory tier, so it can be extracted and
 * promoted into long-term memory through admission.
 *
 * <p>LangChain4j identifies a conversation with an arbitrary {@code Object} id. This library scopes
 * memory by {@code (tenant, subject, session)}, so ids are mapped through a {@link
 * ConversationScope}. The default ({@link #defaultScopes}) treats the id as a session of a
 * configured tenant and subject, and accepts an id shaped {@code "tenant/subject/session"} only
 * when it names that tenant and subject: a store bound to one tenant and subject never resolves to
 * a scope outside them (#577). A multi-tenant application whose ids it builds itself opts into
 * {@link #trustedScopeIds}.
 *
 * <p>{@code updateMessages} replaces the stored transcript when the window is a change to a read
 * this store recognises, because that is the contract LangChain4j defines — it hands back the whole
 * window after eviction, and appending would accumulate what the framework already decided to drop.
 * Only the transcript is replaced ({@link WorkingMemorySessions#replaceMessages}): memories staged
 * from turns that have since left the window stay staged until they are promoted, the session is
 * cleared ({@code deleteMessages}), or it expires. A store bound to a provider never replaces on a
 * window in which it recognises no read: such a window is appended instead (see {@link
 * #updateMessages}), so a concurrent writer's turns are never lost.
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

  /** The trust recorded against each turn this store writes (#658). */
  private final com.integrallis.memory.api.provenance.Trust writerTrust;

  /** The provider whose invocations this store's saves are attributed to (#349), or null. */
  private final MemoryChatMemoryProvider provider;

  /**
   * Who a user turn is attributed to (#460); null: unstamped unless the provider declared {@code
   * subjectSpeaks}.
   */
  private final java.util.function.BiFunction<
          Object,
          dev.langchain4j.data.message.UserMessage,
          com.integrallis.memory.api.security.Principal>
      speaker;

  /** Each conversation is its scope subject's alone (#460), from the provider. */
  private final boolean subjectSpeaks;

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
    this(sessions, scopes, clock, executor, com.integrallis.memory.api.provenance.Trust.REPORTED);
  }

  /**
   * As above, recording {@code writerTrust}, the trust the source writing these conversations
   * earns, against each new turn a save stores ({@code WorkingMemorySessions.TURN_TRUST_PREFIX},
   * #658), as the facade's {@code Memory.append(Principal, ...)} records its writer's: what
   * extraction stages from a turn below {@code REPORTED} stays held at that level, whoever promotes
   * it. The other constructors pass {@code REPORTED}, which records nothing.
   */
  public MemoryChatMemoryStore(
      WorkingMemorySessions sessions,
      ConversationScope scopes,
      Clock clock,
      Executor executor,
      com.integrallis.memory.api.provenance.Trust writerTrust) {
    this(sessions, scopes, clock, executor, writerTrust, null);
  }

  /**
   * As above, attributing each new user turn a save stores to the principal {@code speaker} answers
   * for the memory id and the message (#460), in the conversation's tenant: the stamp author-scoped
   * erasure selects turns by. Give a speaker when a conversation is shared (a channel), or {@link
   * #speakerIsScopeSubject} when each is one person's. The other constructors leave user turns
   * unstamped, and author erasure refuses their partition. Only this hook decides the stamp: a
   * message cannot set it.
   */
  public MemoryChatMemoryStore(
      WorkingMemorySessions sessions,
      ConversationScope scopes,
      Clock clock,
      Executor executor,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      java.util.function.BiFunction<
              Object,
              dev.langchain4j.data.message.UserMessage,
              com.integrallis.memory.api.security.Principal>
          speaker) {
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.scopes = Objects.requireNonNull(scopes, "scopes");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.writerTrust = Objects.requireNonNull(writerTrust, "writerTrust");
    this.provider = null;
    this.speaker = speaker;
    this.subjectSpeaks = false;
  }

  /**
   * A speaker hook for a store whose conversations are each their scope subject's alone (#460):
   * every user turn is stamped as the subject's. Only for a scope that is one person's; a shared
   * scope (a channel) stamped this way would attribute every speaker's words to the channel. The
   * constructors without a speaker leave user turns unstamped, and author erasure refuses their
   * partition.
   */
  public static java.util.function.BiFunction<
          Object,
          dev.langchain4j.data.message.UserMessage,
          com.integrallis.memory.api.security.Principal>
      speakerIsScopeSubject(ConversationScope scopes) {
    Objects.requireNonNull(scopes, "scopes");
    return (memoryId, message) -> {
      var scope = scopes.resolve(memoryId);
      return com.integrallis.memory.api.security.Principal.user(scope.scopeId(), scope.tenantId());
    };
  }

  /** On {@code provider}'s sessions, scopes, clock and executor, attributing saves to it (#349). */
  MemoryChatMemoryStore(MemoryChatMemoryProvider provider) {
    this.provider = Objects.requireNonNull(provider, "provider");
    this.sessions = provider.sessions();
    this.scopes = provider.scopes();
    this.clock = provider.clock();
    this.executor = provider.executor();
    this.writerTrust = provider.writerTrust();
    this.speaker = provider.speaker();
    this.subjectSpeaks = provider.subjectSpeaks();
  }

  /**
   * Sessions of one tenant and subject, which nothing this resolves can leave (#577). A memory id
   * is the session of {@code tenant}/{@code subject}; an id shaped {@code "tenant/subject/session"}
   * is accepted only when it names this tenant and subject, and is then the same session as its
   * plain {@code session} part. An id of that shape naming any other tenant or subject is refused
   * with an {@link IllegalArgumentException}, so a memory id taken from an end user (a chat id,
   * say) cannot reach another tenant's or subject's conversation. An application that serves many
   * tenants through one store, from ids it builds itself, uses {@link #trustedScopeIds} instead.
   */
  public static ConversationScope defaultScopes(String tenant, String subject) {
    var bound = MemoryScope.of(tenant, subject);
    return memoryId -> {
      var id = String.valueOf(memoryId);
      var parts = id.split("/", 3);
      if (parts.length != 3) {
        return bound.withSession(id);
      }
      if (!parts[0].equals(bound.tenantId()) || !parts[1].equals(bound.scopeId())) {
        throw new IllegalArgumentException(
            "Memory id '"
                + id
                + "' names a conversation outside this store's tenant and subject ("
                + bound.tenantId()
                + "/"
                + bound.scopeId()
                + "). Use the session alone, or MemoryChatMemoryStore.trustedScopeIds when the"
                + " application, not an end user, builds every memory id (#577).");
      }
      return bound.withSession(parts[2]);
    };
  }

  /**
   * <b>Trusted ids only.</b> An explicit multi-tenant resolution: a memory id shaped {@code
   * "tenant/subject/session"} is that scope, <em>whatever tenant and subject it names</em>, and any
   * other id is a session of {@code defaultTenant}/{@code defaultSubject}. This is the resolution
   * {@link #defaultScopes} had before #577. Every id it is given must come from the application
   * itself, never from an end user or a request: whoever controls the id reads, overwrites and
   * deletes any tenant's conversation through every method of the store, chat memory or listener it
   * is given to. Opt-in only; nothing in this library uses it by default.
   */
  public static ConversationScope trustedScopeIds(String defaultTenant, String defaultSubject) {
    var fallback = MemoryScope.of(defaultTenant, defaultSubject);
    return memoryId -> {
      var id = String.valueOf(memoryId);
      var parts = id.split("/", 3);
      return parts.length == 3
          ? MemoryScope.of(parts[0], parts[1]).withSession(parts[2])
          : fallback.withSession(id);
    };
  }

  @Override
  public List<ChatMessage> getMessages(Object memoryId) {
    var scope = scopes.resolve(memoryId);
    if (provider != null) {
      SessionProviders.sweepAll(sessions);
    }
    var session = sessions.get(scope, clock.instant());
    // The history window the model is given: a turn whose model call failed (#296) or that was
    // hidden (#349) is left out, and a save keeps it in the transcript.
    var turns = session.map(WorkingMemory::contextMessages).orElse(List.of());
    var messages = new ArrayList<ChatMessage>(turns.size());
    var handed = new IdentityHashMap<ChatMessage, String>();
    for (var turn : turns) {
      var message = ChatMessages.toChatMessage(turn);
      messages.add(message);
      handed.put(message, turn.turnId());
    }
    if (provider != null) {
      provider.storeReads().read(scope, handed);
      var entry = provider.turns().innermost(scope);
      if (entry != null) {
        // A streaming invocation's model request is built from this read; the rest of it runs on
        // the model's callback thread, so it leaves the caller's thread now (#507 review), as
        // MemoryChatMemory's read does. LangChain4j 1.6.0 has no request-issued event for it.
        provider.turns().readForRequest(entry);
      }
    }
    return List.copyOf(messages);
  }

  /**
   * Saves LangChain4j's window. A store with no provider replaces the session's transcript with the
   * window ({@link WorkingMemorySessions#replaceMessages}).
   *
   * <p>A store from a provider saves the window as a change to the read it was computed from (#507
   * review): LangChain4j's {@code MessageWindowChatMemory} reads the window, adds to it and saves
   * it whole, and invocations sharing a conversation save windows computed from stale reads. Every
   * message object a read handed out is known, by identity and weakly held ({@link StoreReads}), on
   * whichever thread the read and the save run (an asynchronous memory reads and saves on pooled
   * threads). So a window's messages that a read handed out are those stored turns, and that read's
   * turns the window leaves out were evicted by this save; a message no read handed out is new.
   * Turns other invocations stored meanwhile are untouched, and a turn another save already dropped
   * is never brought back as new. A window none of whose messages a read handed out (computed from
   * an empty read, from a read whose objects are gone, or from none, which cannot be told apart) is
   * never saved as a replacement, which would delete turns other writers stored and this window was
   * never computed from (#539 reviews): it is appended, or, when it carries all of what is stored
   * and more (an application's own window, #524), only the rest is appended ({@link
   * WorkingMemorySessions#extendWindow}). The cost is a turn stored twice where the window repeats
   * stored turns without continuing them, for instance a window of new objects that slid past the
   * front of the conversation. So a {@code MessageWindowChatMemory.set} with new objects on a
   * conversation that already holds turns adds to them; to replace a conversation and keep its
   * staged memories, call {@link #replaceMessages}; clearing it first ({@link #deleteMessages})
   * also discards the session's staged memories. A window whose messages come from more than one
   * read is saved as a change to all of them (#555): the turns any of those reads handed out and
   * the window left out are evicted, and its new messages are appended. A turn another writer
   * stored after the newest of those reads stays; one stored between two of them is evicted when a
   * later read handed it out and the window left it out.
   */
  @Override
  public void updateMessages(Object memoryId, List<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var now = clock.instant();
    // The transcript only (#294): the staging area, summary and data stay, so a window slide does
    // not drop a staged candidate that was never promoted.
    var scope = scopes.resolve(memoryId);
    var origins = new IdentityHashMap<MemoryMessage, ChatMessage>();
    if (provider == null) {
      sessions.replaceMessages(
          scope,
          turnsOf(messages, now, origins),
          now,
          fresh -> {},
          writerTrust,
          authorship(memoryId, scope, origins));
      return;
    }
    SessionProviders.sweepAll(sessions);
    // Each new turn is claimed or attributed in the step that stores it, under the session's lock
    // and before it is written, so no extraction pass reads it before it is held as its
    // invocation's (#349); a system message belongs to no invocation.
    var attribute = attribution(scope);
    var reads = provider.storeReads();
    var keptIds = new HashSet<String>();
    var addedMessages = new ArrayList<ChatMessage>();
    var added = new ArrayList<MemoryMessage>();
    var from = Collections.newSetFromMap(new IdentityHashMap<StoreReads.Read, Boolean>());
    for (var message : messages) {
      var handed = reads.recognise(scope, message);
      if (handed.isPresent()) {
        keptIds.add(handed.get().turnId());
        from.add(handed.get().read());
      } else {
        addedMessages.add(message);
        var turn = ChatMessages.toTurn(message, now);
        origins.put(turn, message);
        added.add(turn);
      }
    }
    if (from.isEmpty()) {
      // No read is recognised in the window (#524, #539 reviews): it was computed from an empty
      // read, from a read whose objects are gone, or from no read at all, and those cannot be told
      // apart. Whatever other writers stored is kept; the window is appended, or, when it continues
      // all of what is stored, only its remaining messages. At worst a turn is stored twice; a
      // replacement would delete turns this window was never computed from.
      var window = new IdentityHashMap<MemoryMessage, ChatMessage>();
      sessions.extendWindow(
          scope,
          turnsOf(messages, now, window),
          now,
          attribute,
          writerTrust,
          authorship(memoryId, scope, window));
      return;
    }
    // The new turns come back from the save with any system message first, as it stores them.
    var inStoredOrder = new ArrayList<ChatMessage>(addedMessages.size());
    addedMessages.stream()
        .filter(m -> ChatMessages.roleOf(m) == MemoryMessage.Role.SYSTEM)
        .forEach(inStoredOrder::add);
    addedMessages.stream()
        .filter(m -> ChatMessages.roleOf(m) != MemoryMessage.Role.SYSTEM)
        .forEach(inStoredOrder::add);
    // Evicted: the turns a read this window came from handed out and the window left out. A window
    // mixing the objects of several reads (#555) evicts what any of them handed out and it dropped,
    // and nothing else: a turn another writer stored after those reads was never in this window.
    var evicted = new HashSet<String>();
    for (var read : from) {
      evicted.addAll(StoreReads.evicted(read, keptIds));
    }
    sessions.saveWindowChange(
        scope,
        evicted,
        added,
        now,
        fresh -> {
          attribute.accept(fresh);
          // The objects this save stored stand for their new turns, for a later save computed from
          // the same reads (a set after a read, or an application's own window).
          for (var read : from) {
            for (var i = 0; i < fresh.size() && i < inStoredOrder.size(); i++) {
              reads.stored(read, inStoredOrder.get(i), fresh.get(i).turnId());
            }
          }
        },
        writerTrust,
        authorship(memoryId, scope, origins));
  }

  /**
   * The step that claims or attributes each new turn a save stores to the invocation on this thread
   * (#349), under the session's lock and before it is written; a system message belongs to no
   * invocation.
   */
  private java.util.function.Consumer<List<MemoryMessage>> attribution(MemoryScope scope) {
    var turns = provider.turns();
    return fresh -> {
      for (var turn : fresh) {
        if (turn.role() == MemoryMessage.Role.USER) {
          turns.claimQuestion(scope, turn);
        } else if (turn.role() != MemoryMessage.Role.SYSTEM) {
          turns.attribute(scope, turn);
        }
      }
      if (turns.tracks(scope)) {
        provider.busy(scope);
      }
    };
  }

  /**
   * Replaces the conversation's transcript with {@code messages} and keeps the session's staged
   * memories, its summary and its data (#555; what a save did before #539, #294). This is the way
   * to replace a conversation: {@link #updateMessages} with a window of new objects adds to what is
   * stored, and clearing first ({@link #deleteMessages}) also discards the staged memories, which
   * otherwise leave working memory only through promotion or expiry.
   *
   * <p><b>Concurrent writers.</b> This is an explicit replacement, not a change to a read: every
   * turn stored at the moment it runs, including turns other writers or invocations stored after
   * the caller last read the conversation, is replaced by {@code messages}. Call it when the
   * application means to discard the conversation's current turns, not to save a window computed
   * from an earlier read; {@link #updateMessages} keeps other writers' turns. An invocation running
   * across a replacement may append its answer to the new window: its question was replaced, but
   * its answer is saved after the replacement and lands after the new turns (#577 review: {@code
   * [U:replaced q, A:replaced a, A:answer B]}).
   *
   * <p>The memory id resolves through this store's {@link ConversationScope}, as on every method: a
   * store bound to a tenant and subject refuses an id naming another ({@link #defaultScopes}).
   *
   * <p>A message equal in role and words to a stored turn keeps that turn, with its timestamp and
   * its extraction mark ({@link WorkingMemorySessions#replaceMessages}); every other message is a
   * new turn. A failed or hidden turn stays in the transcript, out of the window LangChain4j reads,
   * as it does on every save. On a store from a provider, a new turn saved on an invocation's
   * thread is attributed to that invocation, as {@link #updateMessages} attributes one.
   *
   * @param memoryId the conversation, as LangChain4j names it
   * @param messages the conversation's new window, in order
   */
  public void replaceMessages(Object memoryId, List<ChatMessage> messages) {
    Objects.requireNonNull(messages, "messages");
    var now = clock.instant();
    var scope = scopes.resolve(memoryId);
    var origins = new IdentityHashMap<MemoryMessage, ChatMessage>();
    var window = turnsOf(messages, now, origins);
    if (provider == null) {
      sessions.replaceMessages(
          scope, window, now, fresh -> {}, writerTrust, authorship(memoryId, scope, origins));
      return;
    }
    SessionProviders.sweepAll(sessions);
    sessions.replaceMessages(
        scope, window, now, attribution(scope), writerTrust, authorship(memoryId, scope, origins));
  }

  /** The turns of {@code messages}, each recorded in {@code origins} against its message. */
  private static List<MemoryMessage> turnsOf(
      List<ChatMessage> messages,
      java.time.Instant now,
      IdentityHashMap<MemoryMessage, ChatMessage> origins) {
    var window = new ArrayList<MemoryMessage>(messages.size());
    for (var message : messages) {
      var turn = ChatMessages.toTurn(message, now);
      origins.put(turn, message);
      window.add(turn);
    }
    return window;
  }

  /**
   * The authorship of each new turn a save stores (#460), from this store's speaker hook or the
   * conversation's subject ({@link Speakers}), looked up by the turn's own message; never from it.
   */
  private java.util.function.Function<MemoryMessage, java.util.Map<String, String>> authorship(
      Object memoryId, MemoryScope scope, IdentityHashMap<MemoryMessage, ChatMessage> origins) {
    return turn -> {
      var message = origins.get(turn);
      return message == null
          ? java.util.Map.of()
          : Speakers.authorship(speaker, subjectSpeaks, memoryId, scope, message);
    };
  }

  @Override
  public void deleteMessages(Object memoryId) {
    var scope = scopes.resolve(memoryId);
    sessions.delete(scope, clock.instant());
    if (provider != null) {
      provider.forget(scope);
    }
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
}
