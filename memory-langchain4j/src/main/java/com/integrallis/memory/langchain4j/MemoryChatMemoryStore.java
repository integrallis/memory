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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LangChain4j's {@link ChatMemoryStore} over this library's working memory.
 *
 * <p><b>Optional.</b> The write path into working memory is {@link ConversationCaptureListener},
 * which observes each AI Service invocation and leaves history with whatever store the application
 * already uses, the same layering the Spring AI adapter has. This store is for an application that
 * also wants the history window itself to live here.
 *
 * <p><b>Pair it with the listener (#349).</b> LangChain4j's own {@code ChatMemory} adds the user's
 * message through this store before the model is called, and nothing on that path is told when the
 * call fails, so on its own this store leaves the unanswered question in working memory as if it
 * were conversation. Build the listener with {@code
 * ConversationCaptureListener.builder().pairedWith(store)} and register its {@code listeners()} on
 * the same AI Service: the store then writes the turns, and the listener marks the user's turn
 * failed (#296) when the call fails and writes no second copy of anything. The store cannot see
 * which listeners an AI Service has (LangChain4j hands a {@code ChatMemoryStore} only a memory id
 * and the messages), so pairing is explicit. The store logs one warning when it saves a user turn
 * that no paired listener saw start: the listener is missing, built unpaired, or registered on
 * another service. One case stays uncovered: below LangChain4j 1.23.0 a stream started with {@code
 * ignoreErrors()} reports no failure to any listener, and that turn stays unmarked.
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

  private static final System.Logger LOG = System.getLogger(MemoryChatMemoryStore.class.getName());

  private final WorkingMemorySessions sessions;
  private final ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;
  private final AtomicBoolean warnedUnpaired = new AtomicBoolean();
  private final AtomicLong textMatched = new AtomicLong();
  private final RateLimit byText = new RateLimit();
  private final RateLimit ambiguous = new RateLimit();
  private final RateLimit forgetting = new RateLimit();
  private final StorePairing pairing =
      new StorePairing(
          StorePairing.PER_SESSION, StorePairing.TOTAL, System::nanoTime, this::warnForgotten);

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

  WorkingMemorySessions sessions() {
    return sessions;
  }

  ConversationScope scopes() {
    return scopes;
  }

  StorePairing pairing() {
    return pairing;
  }

  /**
   * How many saved questions were given to an invocation by their text, because the save ran on a
   * thread with no paired invocation on it (#349): LangChain4j 1.23.0's asynchronous and reactive
   * AI services save through {@link #updateMessagesAsync} on this store's executor. On the
   * synchronous paths of every supported line the save runs on the invocation's own thread and is
   * given to it directly. Counted so a deployment can see whether the fallback happens.
   */
  public long textMatchedClaims() {
    return textMatched.get();
  }

  /**
   * How many invocations the pairing with {@link ConversationCaptureListener} forgot while they
   * were still running, because a conversation had more than {@value StorePairing#PER_SESSION}
   * unsettled invocations or all conversations more than {@value StorePairing#TOTAL} (#349). A
   * forgotten invocation's failure is not marked. Zero when the store is not paired.
   */
  public long forgottenInvocations() {
    return pairing.forgotten();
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
    var scope = scopes.resolve(memoryId);
    var last = window.isEmpty() ? null : window.getLast();
    var question = last != null && last.role() == MemoryMessage.Role.USER;
    // The invocation running on this thread (#349): a paired listener put it there at the started
    // event, and LangChain4j saves the question on the same thread on its synchronous paths. Its
    // question is this save's last message, just added, whatever its words, unless the save brings
    // a new system message (replaceMessages then ignores the claim; see its documentation).
    var running = question ? pairing.current(scope) : Optional.<UUID>empty();
    WorkingMemory saved;
    try {
      saved = sessions.replaceMessages(scope, window, now, running.isPresent());
    } catch (RuntimeException failure) {
      running.ifPresent(pairing::release);
      throw failure;
    }
    if (question) {
      // LangChain4j's ChatMemory saves a window ending with the user's message when it adds it,
      // before the model is called. Only a save that added that message as a new turn is a
      // question: replaceMessages stores a new turn as the instance it was given, and puts only
      // failed turns around the window, so the window's last message is new exactly when it is the
      // last turn of the saved conversation. A save that ends with an earlier question (a changed
      // system message saved while another invocation runs) adds none.
      if (saved.contextMessages().getLast() == last) {
        if (running.isPresent()) {
          pairing.claimCurrent(running.get(), last);
        } else {
          claimByText(scope, last);
        }
      }
    }
  }

  /**
   * No paired invocation on this thread: the text rules decide ({@link StorePairing}), and a claim
   * made that way is counted and reported, so it shows whether the fallback happens in practice.
   */
  private void claimByText(MemoryScope scope, MemoryMessage turn) {
    switch (pairing.claim(scope, turn)) {
      case CLAIMED -> {
        textMatched.incrementAndGet();
        if (byText.due()) {
          LOG.log(
              System.Logger.Level.INFO,
              "MemoryChatMemoryStore gave a saved question to an invocation by its text, because"
                  + " the save ran on a thread with no paired invocation on it (an asynchronous"
                  + " save, #349). textMatchedClaims() counts these. Logged at most every "
                  + RateLimit.PERIOD.toMinutes()
                  + " minutes.");
        }
      }
      case NONE -> warnUnpaired();
      case AMBIGUOUS -> warnAmbiguous();
    }
  }

  private void warnUnpaired() {
    if (warnedUnpaired.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "MemoryChatMemoryStore saved a user turn that no ConversationCaptureListener paired with"
              + " it saw start, so if that model call fails the question stays in working memory"
              + " as if it were part of the conversation (#349). Build the listener with"
              + " ConversationCaptureListener.builder().pairedWith(store) and register its"
              + " listeners() on the same AI service. Logged once per store.");
    }
  }

  /**
   * Two running invocations with different questions could equally own this turn; it was given to
   * neither (#349).
   */
  private void warnAmbiguous() {
    if (ambiguous.due()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "MemoryChatMemoryStore saved a user turn that two running invocations on one conversation,"
              + " asking different questions, could each own; it was given to neither, so if either model call fails the"
              + " turn is not marked failed (#349). Logged at most every "
              + RateLimit.PERIOD.toMinutes()
              + " minutes.");
    }
  }

  /** The pairing's bounds forgot an invocation that was still running (#349). */
  private void warnForgotten(int perSession, int total) {
    if (forgetting.due()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "MemoryChatMemoryStore's pairing forgot a running invocation: it keeps at most "
              + perSession
              + " unsettled invocations per conversation and "
              + total
              + " in all, so if that model call fails its turn is not marked failed (#349)."
              + " forgottenInvocations() counts them. Logged at most every "
              + RateLimit.PERIOD.toMinutes()
              + " minutes.");
    }
  }

  /** At most one log line per {@link #PERIOD}. */
  static final class RateLimit {
    static final java.time.Duration PERIOD = java.time.Duration.ofMinutes(10);
    private final java.util.concurrent.atomic.AtomicLong next =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

    boolean due() {
      var now = System.nanoTime();
      var at = next.get();
      return (at == Long.MIN_VALUE || now - at >= 0)
          && next.compareAndSet(at, now + PERIOD.toNanos());
    }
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
