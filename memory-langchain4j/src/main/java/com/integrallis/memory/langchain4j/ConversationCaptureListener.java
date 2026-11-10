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
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.AiServiceStartedListener;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Feeds each AI Service invocation into this library's working memory, so that admission can later
 * decide what in it is worth keeping. The LangChain4j counterpart of the Spring AI adapter's {@code
 * ConversationCaptureAdvisor}.
 *
 * <p>This listener observes a conversation; it does not own it. Conversation history, meaning what
 * the model sees of earlier turns, stays with LangChain4j's own {@code ChatMemory} and whatever
 * {@code ChatMemoryStore} the application already uses. That is the short-term layer. This library
 * is the long-term layer: the turns captured here are the working-memory tier that {@link
 * WorkingMemorySessions} extracts, deduplicates, checks for contradiction and promotes. {@link
 * MemoryChatMemoryStore} remains for an application that also wants the history window to live
 * here, but it is optional; this listener is the write path.
 *
 * <p><b>Paired with that store (#349).</b> When the AI Service keeps its history in {@link
 * MemoryChatMemoryStore}, build this listener with {@link Builder#pairedWith}. LangChain4j's {@code
 * ChatMemory} then writes the turns through the store, and this listener writes none of them: it
 * puts each invocation on its thread as it starts, and the store gives the question it saves on
 * that thread to that invocation, whatever its words (rewritten by an input guardrail, augmented,
 * or equal to another invocation's); on a failure this listener marks that turn failed,
 * synchronously, before LangChain4j hands the failure to the application. A completed invocation
 * needs nothing more, because LangChain4j adds the answer through the store. A paired listener
 * writes no turn of its own: an invocation the store never saved (a service without chat memory, a
 * failure before the save) leaves nothing, because the words the listener heard are the question
 * before guardrails that may have kept them out of memory. Where the save runs on another thread
 * (1.23.0's asynchronous AI services) the store falls back to matching by text ({@link
 * StorePairing}). What the pairing holds is bounded. Below LangChain4j 1.23.0 a stream started with
 * {@code ignoreErrors()} reports no failure, and paired, its turn stays unmarked: the store's copy
 * is the one LangChain4j reads back as history, so it cannot be written marked failed while the
 * call runs as unpaired capture does.
 *
 * <p>Register it on the AI Service: {@code AiServices.builder(...).registerListeners(
 * capture.listeners())}. It reads the user's message from the invocation's started event (the
 * message as the method and its template produced it, before retrieval augmentation, so recalled
 * memories are never captured as the user's words), the assistant's answer from the last model
 * response that requested no tools (a tool-call loop's intermediate messages belong to the history
 * layer, and working memory stores what was said), and the conversation from the invocation's
 * memory id. Only text is kept.
 *
 * <p><b>A failed invocation (#296).</b> A user turn whose invocation fails is kept in working
 * memory marked failed ({@code MemoryMessage.isFailed()}): visible in the transcript, left out of
 * extraction and of everything that hands earlier turns to a model. A completed invocation is
 * recorded through {@link WorkingMemorySessions#recordExchange}, the user's turn and the answer in
 * one step under the session's lock. Text a stream produced before it failed is never written: it
 * is not an answer, and LangChain4j's own chat memory adds the answer only on completion too. The
 * listener only observes, so it neither sees nor changes the exception the application gets.
 *
 * <p>In summary mode (1.23.0+) the outcome is known when the turn is written: the summary arrives
 * on completion, error or cancellation. In per-event mode it is not always known, because below
 * 1.23.0 a streaming invocation started with {@code ignoreErrors()} fires no error event at all
 * (its streaming handler fires one only when an error handler is set; {@code ignoreErrors()} sets
 * none), and per-event mode has no cancellation listener. So in per-event mode the user's turn is
 * written as the invocation starts, already marked failed, and unmarked when the invocation
 * completes. A failure that is never reported therefore leaves the turn exactly as a reported one
 * does. While an invocation is still running, its turn reads as failed in the transcript.
 *
 * <p><b>Two capture modes, chosen from the classpath and reported by {@link #mode()}.</b> On
 * LangChain4j 1.23.0 and later the listener is one {@code AiServiceInvocationSummaryListener},
 * fired once per invocation with every event in order, so an exchange is one write. Below 1.23.0
 * that type does not exist and the listener is four per-event listeners (started, response
 * received, completed, error) that carry the same information; the answer is held per invocation id
 * until the invocation completes or fails. The summary listener is created through a {@link Proxy}
 * because this class must also compile against 1.17.2, where its interface is absent. Asking for
 * {@link Mode#INVOCATION_SUMMARY} where it is absent is refused, not silently downgraded.
 *
 * <p><b>Writes leave the model's thread, and nothing thrown reaches it.</b> LangChain4j dispatches
 * listeners synchronously on the invocation's thread and rethrows a listener's exception when its
 * registrar is configured to. So the listener resolves the scope, stamps the time and hands the
 * write to an executor (one virtual thread per write unless another is given); a failure anywhere,
 * including a rejected hand-off, is logged and counted in {@link #failures()} rather than thrown.
 * One write is the exception: paired with a store, marking a failed invocation's turn is done on
 * the reporting thread, a small write under the session's lock, so it has landed before the
 * application sees the failure and can ask again. Writes to one session are chained, so its turns
 * land in the order they happened however the executor schedules them. {@link #idle()} completes
 * when every write handed off so far has landed.
 *
 * <p>Which session a turn lands in is resolved from the memory id with a {@link
 * MemoryChatMemoryStore.ConversationScope}. The default reads {@code tenant/subject/session} when
 * the id has that shape and otherwise treats it as the session of a configured tenant and subject;
 * an invocation without a {@code @MemoryId} is LangChain4j's {@value #DEFAULT_CONVERSATION_ID}
 * conversation, the same default the Spring AI adapter assumes.
 */
public final class ConversationCaptureListener {

  /** How the listener observes an invocation. */
  public enum Mode {
    /** One {@code AiServiceInvocationSummaryListener} per invocation (LangChain4j 1.23.0+). */
    INVOCATION_SUMMARY,
    /** Started, response-received, completed and error listeners (every 1.x line). */
    PER_EVENT
  }

  /**
   * The conversation assumed when an invocation names none: the value LangChain4j's AI Services
   * assign without a {@code @MemoryId}, and the default the Spring AI adapter uses.
   */
  public static final String DEFAULT_CONVERSATION_ID = "default";

  private static final System.Logger LOG =
      System.getLogger(ConversationCaptureListener.class.getName());

  private static final String SUMMARY_LISTENER =
      "dev.langchain4j.observability.api.listener.AiServiceInvocationSummaryListener";
  private static final String SUMMARY_EVENT =
      "dev.langchain4j.observability.api.event.AiServiceInvocationSummaryEvent";

  private static final Optional<SummaryTypes> SUMMARY = SummaryTypes.load();

  private final WorkingMemorySessions sessions;
  private final MemoryChatMemoryStore.ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;
  private final Mode mode;
  private final List<AiServiceListener<?>> listeners;

  /** The newest write per session; each write starts when the one before it has finished. */
  private final Map<MemoryScope, CompletableFuture<Void>> tails = new ConcurrentHashMap<>();

  /** Invocations whose held question or answer the bounds below forgot. */
  private final AtomicLong forgotten = new AtomicLong();

  /**
   * Per-event mode only: the answer an invocation produced, held until it completes or fails. At
   * most {@link StorePairing#TOTAL} are held (configurable for tests); past that the oldest is
   * forgotten and counted in {@link #forgottenInvocations()}.
   */
  private final Bounded<UUID, String> answers;

  /**
   * Per-event mode, unpaired only: the user's turn, written marked failed when the invocation
   * started, held until it completes (to unmark it) or fails. An invocation whose failure
   * LangChain4j never reports would leave its entry here for good, so at most {@link
   * StorePairing#TOTAL} are held; a forgotten one's turn stays as stored, marked failed, and is
   * counted in {@link #forgottenInvocations()}. Paired, the question is held by the store's pairing
   * instead.
   */
  private final Bounded<UUID, MemoryMessage> questions;

  private final AtomicLong failures = new AtomicLong();

  /** The store this listener is paired with (#349), or null. */
  private final StorePairing pairing;

  private final MemoryChatMemoryStore pairedStore;

  private ConversationCaptureListener(Builder builder) {
    this.answers = new Bounded<>(builder.stateLimit, forgotten);
    this.questions = new Bounded<>(builder.stateLimit, forgotten);
    if (builder.store != null) {
      if (builder.scopes != null
          || (builder.sessions != null && builder.sessions != builder.store.sessions())) {
        throw new IllegalStateException(
            "A listener paired with a MemoryChatMemoryStore takes its sessions and scope"
                + " resolution from that store; do not also set sessions or scopes");
      }
      this.sessions = builder.store.sessions();
      this.scopes = builder.store.scopes();
      this.pairing = builder.store.pairing();
      this.pairedStore = builder.store;
    } else {
      this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
      this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
      this.pairing = null;
      this.pairedStore = null;
    }
    this.clock = Objects.requireNonNull(builder.clock, "clock");
    this.executor = Objects.requireNonNull(builder.executor, "executor");
    this.mode = builder.mode == null ? availableMode() : builder.mode;
    if (mode == Mode.INVOCATION_SUMMARY && SUMMARY.isEmpty()) {
      throw new IllegalStateException(
          SUMMARY_LISTENER
              + " is not on the classpath (it arrived in LangChain4j 1.23.0); use Mode.PER_EVENT");
    }
    this.listeners =
        mode == Mode.INVOCATION_SUMMARY
            ? (pairing == null
                ? List.of(summaryListener(SUMMARY.orElseThrow()))
                // The summary arrives when the invocation has ended; the store needs to know of it
                // when it starts, before LangChain4j's ChatMemory adds the user's message.
                : List.of(
                    summaryListener(SUMMARY.orElseThrow()),
                    (AiServiceStartedListener) this::onPairedStarted))
            : List.of(
                (AiServiceStartedListener) this::onStarted,
                (AiServiceResponseReceivedListener) this::onResponse,
                (AiServiceCompletedListener) this::onCompleted,
                (AiServiceErrorListener) this::onError);
  }

  public static Builder builder() {
    return new Builder();
  }

  /** The best mode the LangChain4j on the classpath offers. */
  public static Mode availableMode() {
    return SUMMARY.isPresent() ? Mode.INVOCATION_SUMMARY : Mode.PER_EVENT;
  }

  /** The mode this listener runs in, so a deployment can record which path captured its turns. */
  public Mode mode() {
    return mode;
  }

  /** The listeners to register with {@code AiServices.registerListeners(...)}. */
  public List<AiServiceListener<?>> listeners() {
    return listeners;
  }

  /** How many invocations this listener holds state for (questions and answers not settled). */
  int outstanding() {
    return questions.size() + answers.size();
  }

  /**
   * How many invocations this listener lost track of while they may still have been running,
   * because more were unsettled than it holds state for: its own per-event state ({@value
   * StorePairing#TOTAL} invocations), and, paired, the store's pairing ({@link
   * MemoryChatMemoryStore#forgottenInvocations()}, shared by every listener paired with that
   * store). A forgotten invocation's failure is not marked (#349).
   */
  public long forgottenInvocations() {
    return forgotten.get() + (pairedStore == null ? 0 : pairedStore.forgottenInvocations());
  }

  /** How many turns were not captured because resolving, handing off or writing them failed. */
  public long failures() {
    return failures.get();
  }

  /** Completes when every write handed off before this call has landed (or failed). */
  public CompletableFuture<Void> idle() {
    return CompletableFuture.allOf(tails.values().toArray(CompletableFuture[]::new));
  }

  // --- Invocation summary (1.23.0+) -----------------------------------

  private AiServiceListener<?> summaryListener(SummaryTypes types) {
    InvocationHandler handler =
        (proxy, method, args) ->
            switch (method.getName()) {
              case "getEventClass" -> types.event();
              case "onEvent" -> {
                onSummary(types, args[0]);
                yield null;
              }
              case "equals" -> proxy == args[0];
              case "hashCode" -> System.identityHashCode(proxy);
              case "toString" -> "ConversationCaptureListener[" + Mode.INVOCATION_SUMMARY + "]";
              default -> throw new UnsupportedOperationException(method.toString());
            };
    return (AiServiceListener<?>)
        Proxy.newProxyInstance(
            types.listener().getClassLoader(), new Class<?>[] {types.listener()}, handler);
  }

  private void onSummary(SummaryTypes types, Object summary) {
    try {
      String user = null;
      String answer = null;
      var completed = false;
      for (var event : (List<?>) types.events().invoke(summary)) {
        if (event instanceof AiServiceStartedEvent started) {
          user = userText(started.userMessage());
        } else if (event instanceof AiServiceResponseReceivedEvent response) {
          var text = finalAnswer(response);
          if (text != null) {
            answer = text;
          }
        } else if (event instanceof AiServiceCompletedEvent) {
          completed = true;
        }
      }
      var now = clock.instant();
      var memoryId = memoryIdOf((AiServiceEvent) summary);
      if (pairing != null) {
        var settled = settle((AiServiceEvent) summary);
        if (settled.claimed()) {
          // Paired (#349): the store wrote the user's turn, and LangChain4j adds the answer through
          // it on completion. Only a failure is this listener's to record.
          if (!completed) {
            markFailedNow(settled, now);
          }
          return;
        }
        // Never saved by the store (no chat memory, a failure before the save) or forgotten by
        // the bounds: a paired listener writes no turn of its own. The words it heard are the
        // question before input guardrails, which may have rewritten them (redaction) before
        // memory; writing them would store what the application kept out.
        return;
      }
      var question = user == null ? null : MemoryMessage.of(MemoryMessage.Role.USER, user, now);
      var reply =
          completed && answer != null
              ? MemoryMessage.of(MemoryMessage.Role.ASSISTANT, answer, now)
              : null;
      if (completed) {
        recordExchange(memoryId, question, reply, now);
      } else if (question != null) {
        record(memoryId, List.of(question.markFailed()), now);
      }
    } catch (ReflectiveOperationException | RuntimeException failure) {
      failed(failure);
    }
  }

  // --- Per event (every 1.x line) -------------------------------------

  private void onStarted(AiServiceStartedEvent event) {
    try {
      if (pairing != null && invocationIdOf(event) != null) {
        // Paired (#349): the store writes the turn, unmarked, when LangChain4j's ChatMemory adds
        // it; the pairing holds the question for an invocation that never reaches the store.
        onPairedStarted(event);
        return;
      }
      var text = userText(event.userMessage());
      if (text != null) {
        var now = clock.instant();
        var question = MemoryMessage.of(MemoryMessage.Role.USER, text, now);
        var id = invocationIdOf(event);
        if (id == null) {
          // Nothing to correlate an outcome with: record the turn as it arrives.
          record(memoryIdOf(event), List.of(question), now);
        } else {
          // Marked failed until a completion says otherwise: a failure may never be reported.
          questions.put(id, question);
          record(memoryIdOf(event), List.of(question.markFailed()), now);
        }
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  private void onResponse(AiServiceResponseReceivedEvent event) {
    try {
      var text = finalAnswer(event);
      if (text == null) {
        return;
      }
      var id = invocationIdOf(event);
      if (id == null) {
        // Nothing to correlate a completion with: record the answer as it arrives.
        recordAnswer(event, text);
      } else {
        answers.put(id, text);
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  private void onCompleted(AiServiceCompletedEvent event) {
    try {
      var id = invocationIdOf(event);
      if (id == null) {
        return;
      }
      var question = questions.remove(id);
      var text = answers.remove(id);
      var now = clock.instant();
      if (pairing != null) {
        // Paired (#349): the store holds the turn, and LangChain4j adds the answer through it.
        // An invocation the store never saved gets no turn from this listener (see onSummary).
        settle(event);
        return;
      }
      var reply = text == null ? null : MemoryMessage.of(MemoryMessage.Role.ASSISTANT, text, now);
      recordExchange(memoryIdOf(event), question, reply, now);
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  private void onError(AiServiceErrorEvent event) {
    try {
      var id = invocationIdOf(event);
      if (id == null) {
        return;
      }
      answers.remove(id);
      questions.remove(id);
      if (pairing == null) {
        return; // The turn was written marked failed when the invocation started; it stays so.
      }
      var settled = settle(event);
      if (settled.claimed()) {
        // Paired (#349): mark the turn the store saved for this invocation, whatever its words.
        markFailedNow(settled, clock.instant());
      }
      // Never saved by the store: a paired listener writes no turn of its own (see onSummary).
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  /** Paired: announces the invocation and its question to the store as it starts (#349). */
  private void onPairedStarted(AiServiceStartedEvent event) {
    try {
      var id = invocationIdOf(event);
      if (id != null) {
        pairing.expect(scopeOf(memoryIdOf(event)), id, userText(event.userMessage()));
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  /**
   * Paired: what the store saved for this invocation, which the pairing then forgets; the
   * invocation is also cleared from this thread when it is still there (a blocking call ends on the
   * thread it started on; a stream's thread was cleared when the store saved its question).
   */
  private StorePairing.Settled settle(AiServiceEvent event) {
    var id = invocationIdOf(event);
    if (id == null) {
      return StorePairing.Settled.forgotten();
    }
    pairing.release(id);
    return pairing.settle(id);
  }

  /**
   * Marks the exact turn the store saved failed, on the thread that reports the failure.
   * LangChain4j fires the error event before the failure reaches the application (blocking: 1.6.0
   * {@code DefaultAiServices.java:229} fires it, then rethrows; streaming: it precedes the
   * application's error handler, 1.6.0 {@code AiServiceStreamingResponseHandler.java:368}, 1.17.2
   * {@code :534}, 1.23.0 {@code :591}). So the mark has landed before the application can ask
   * again, and the next request's history leaves the question out. It is one small write under the
   * session's lock; a failure in it is counted, not thrown.
   */
  private void markFailedNow(StorePairing.Settled settled, Instant now) {
    try {
      sessions.markTurnFailed(settled.scope(), settled.turn(), now);
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  private void recordAnswer(AiServiceEvent event, String text) {
    var now = clock.instant();
    record(
        memoryIdOf(event), List.of(MemoryMessage.of(MemoryMessage.Role.ASSISTANT, text, now)), now);
  }

  // --- Writing ---------------------------------------------------------

  /** Appends turns, in one step under the session's lock, through the per-session chain. */
  private void record(Object memoryId, List<MemoryMessage> turns, Instant now) {
    if (turns.isEmpty()) {
      return;
    }
    enqueue(
        scopeOf(memoryId),
        scope ->
            sessions.serialized(
                scope,
                () -> {
                  for (var turn : turns) {
                    sessions.append(scope, turn, now);
                  }
                  return null;
                }));
  }

  /** A completed exchange, through {@link WorkingMemorySessions#recordExchange}. */
  private void recordExchange(
      Object memoryId, MemoryMessage question, MemoryMessage answer, Instant now) {
    if (question == null) {
      record(memoryId, answer == null ? List.of() : List.of(answer), now);
      return;
    }
    enqueue(scopeOf(memoryId), scope -> sessions.recordExchange(scope, question, answer, now));
  }

  /** The session a memory id names, resolved on the caller's thread. */
  private MemoryScope scopeOf(Object memoryId) {
    var scope = scopes.resolve(memoryId == null ? DEFAULT_CONVERSATION_ID : memoryId);
    return Objects.requireNonNull(scope, "scope resolved for " + memoryId);
  }

  /** Hands a write to the session's chain on the executor. */
  private void enqueue(MemoryScope scope, java.util.function.Consumer<MemoryScope> body) {
    var written = new CompletableFuture<Void>();
    var previous = tails.put(scope, written);
    written.whenComplete(
        (ignored, failure) -> {
          if (failure != null) {
            failed(failure);
          }
          tails.remove(scope, written);
        });
    Runnable write =
        () -> {
          try {
            body.accept(scope);
            written.complete(null);
          } catch (RuntimeException failure) {
            written.completeExceptionally(failure);
          }
        };
    Runnable handOff =
        () -> {
          try {
            executor.execute(write);
          } catch (RuntimeException rejected) {
            written.completeExceptionally(rejected);
          }
        };
    if (previous == null) {
      handOff.run();
    } else {
      previous.whenComplete((ignored, failure) -> handOff.run());
    }
  }

  private void failed(Throwable failure) {
    failures.incrementAndGet();
    LOG.log(System.Logger.Level.WARNING, "A conversation turn was not captured", failure);
  }

  private static Object memoryIdOf(AiServiceEvent event) {
    var context = event.invocationContext();
    return context == null ? null : context.chatMemoryId();
  }

  private static UUID invocationIdOf(AiServiceEvent event) {
    var context = event.invocationContext();
    return context == null ? null : context.invocationId();
  }

  /** The message's text, or null when it carries none (an image-only message, say). */
  private static String userText(UserMessage message) {
    if (message == null) {
      return null;
    }
    var text = new StringBuilder();
    for (var content : message.contents()) {
      if (content instanceof TextContent part && part.text() != null) {
        if (!text.isEmpty()) {
          text.append('\n');
        }
        text.append(part.text());
      }
    }
    return text.toString().isBlank() ? null : text.toString();
  }

  /** The answer's text when this response is final (requested no tools), else null. */
  private static String finalAnswer(AiServiceResponseReceivedEvent event) {
    var response = event.response();
    AiMessage message = response == null ? null : response.aiMessage();
    if (message == null || message.hasToolExecutionRequests()) {
      return null;
    }
    var text = message.text();
    return text == null || text.isBlank() ? null : text;
  }

  /** The summary listener's types, present on LangChain4j 1.23.0 and later. */
  private record SummaryTypes(Class<?> listener, Class<?> event, Method events) {
    static Optional<SummaryTypes> load() {
      try {
        var loader = AiServiceListener.class.getClassLoader();
        var listener = Class.forName(SUMMARY_LISTENER, false, loader);
        var event = Class.forName(SUMMARY_EVENT, false, loader);
        return Optional.of(new SummaryTypes(listener, event, event.getMethod("events")));
      } catch (ReflectiveOperationException | LinkageError absent) {
        return Optional.empty();
      }
    }
  }

  /** Assembly; the sessions and a scope resolution are required. */
  public static final class Builder {
    private WorkingMemorySessions sessions;
    private MemoryChatMemoryStore.ConversationScope scopes;
    private Clock clock = Clock.systemUTC();
    private Executor executor = VirtualThreads.EXECUTOR;
    private Mode mode;
    private MemoryChatMemoryStore store;

    private int stateLimit = StorePairing.TOTAL;

    /** How many invocations' per-event state is held; for tests of the bound. */
    Builder stateLimit(int limit) {
      this.stateLimit = limit;
      return this;
    }

    /**
     * Pairs this listener with the {@link MemoryChatMemoryStore} its AI Service keeps LangChain4j's
     * history window in (#349). The store writes the turns; the listener marks the user's turn
     * failed when the model call fails, and writes no second copy of anything the store wrote.
     * Sessions and scope resolution are taken from the store, so do not also set them. Register
     * this listener's {@link ConversationCaptureListener#listeners()} on the same AI Service: the
     * store recognises an invocation only from a paired listener that saw it start.
     */
    public Builder pairedWith(MemoryChatMemoryStore store) {
      this.store = Objects.requireNonNull(store, "store");
      return this;
    }

    public Builder sessions(WorkingMemorySessions sessions) {
      this.sessions = sessions;
      return this;
    }

    /** How an invocation's memory id names the session its turns belong to. */
    public Builder scopes(MemoryChatMemoryStore.ConversationScope scopes) {
      this.scopes = scopes;
      return this;
    }

    /** The default resolution, see {@link MemoryChatMemoryStore#defaultScopes(String, String)}. */
    public Builder conversationScoped(String tenant, String subject) {
      this.scopes = MemoryChatMemoryStore.defaultScopes(tenant, subject);
      return this;
    }

    /** One fixed session, for single-conversation applications and tests. */
    public Builder session(MemoryScope scope) {
      Objects.requireNonNull(scope, "scope");
      this.scopes = memoryId -> scope;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
      return this;
    }

    /** Where writes run; one virtual thread per write unless given another. */
    public Builder executor(Executor executor) {
      this.executor = Objects.requireNonNull(executor, "executor");
      return this;
    }

    /** Forces a capture mode; by default the best the classpath offers ({@link #availableMode}). */
    public Builder mode(Mode mode) {
      this.mode = Objects.requireNonNull(mode, "mode");
      return this;
    }

    public ConversationCaptureListener build() {
      return new ConversationCaptureListener(this);
    }
  }
}
