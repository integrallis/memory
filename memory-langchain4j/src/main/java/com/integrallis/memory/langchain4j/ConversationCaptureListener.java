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
import dev.langchain4j.observability.api.event.InputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.event.OutputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.AiServiceStartedListener;
import dev.langchain4j.observability.api.listener.InputGuardrailExecutedListener;
import dev.langchain4j.observability.api.listener.OutputGuardrailExecutedListener;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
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
 * <p><b>Built on a chat memory (#349).</b> When the AI Service keeps its conversation in a {@link
 * MemoryChatMemory} ({@link MemoryChatMemoryProvider}), build this listener with {@link
 * Builder#chatMemory}. The memory then writes every turn as LangChain4j adds it, and this listener
 * writes none of them: it puts each invocation on its thread at the started event, the memory's
 * next user-message add on that thread is that invocation's question, and a failure marks that
 * exact turn, synchronously, before LangChain4j hands the failure to the application. No words are
 * compared ({@link InvocationTurns}). An invocation that did not add its question through the
 * memory (a service without chat memory, or with another) is written by this listener as an unbound
 * one would write it, in the words an input guardrail left, counted in {@link
 * #unclaimedInvocations()} and reported once. An asynchronous or reactive method (LangChain4j
 * 1.23.0) adds its question off its thread and LangChain4j names no invocation to a chat memory, so
 * its failure is not marked ({@link #unmarkedFailures()} counts that) until LangChain4j names the
 * invocation to a chat memory, as langchain4j/langchain4j#7047 proposes.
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
 * <p><b>Nothing blocks the model's thread, and nothing thrown reaches it.</b> LangChain4j
 * dispatches listeners synchronously on the invocation's thread and rethrows a listener's exception
 * when its registrar is configured to. So the listener resolves the scope, stamps the time and
 * hands the write to an executor (one virtual thread per write unless another is given); a failure
 * anywhere, including a rejected hand-off, is logged and counted in {@link #failures()} rather than
 * thrown. Writes to one session are chained, so its turns land in the order they happened however
 * the executor schedules them. {@link #idle()} completes when every write handed off so far has
 * landed.
 *
 * <p>Which session a turn lands in is resolved from the memory id with a {@link
 * MemoryChatMemoryStore.ConversationScope}. The default treats it as the session of a configured
 * tenant and subject, and accepts an id shaped {@code tenant/subject/session} only when it names
 * that tenant and subject; a turn whose id names another is not written and is counted in {@link
 * #failures()} (#577, {@link MemoryChatMemoryStore#defaultScopes}); an invocation without a
 * {@code @MemoryId} is LangChain4j's {@value #DEFAULT_CONVERSATION_ID} conversation, the same
 * default the Spring AI adapter assumes.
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
  private static final String REQUEST_ISSUED_EVENT =
      "dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent";

  private static final String SUMMARY_EVENT =
      "dev.langchain4j.observability.api.event.AiServiceInvocationSummaryEvent";

  private static final Optional<SummaryTypes> SUMMARY = SummaryTypes.load();

  private final WorkingMemorySessions sessions;
  private final MemoryChatMemoryStore.ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;
  private final Mode mode;

  /** The trust recorded against each turn this listener appends (#658). */
  private final com.integrallis.memory.api.provenance.Trust writerTrust;

  /** Who a user turn is attributed to (#460); null: see {@link #subjectSpeaks}. */
  private final java.util.function.BiFunction<
          Object, UserMessage, com.integrallis.memory.api.security.Principal>
      speaker;

  /** Each conversation is its scope subject's alone: a user turn is the subject's (#460). */
  private final boolean subjectSpeaks;

  private final List<AiServiceListener<?>> listeners;

  /** The newest write per session; each write starts when the one before it has finished. */
  private final Map<MemoryScope, CompletableFuture<Void>> tails = new ConcurrentHashMap<>();

  /** Per-event mode only: the answer an invocation produced, held until it completes or fails. */
  private final Map<UUID, String> answers = new ConcurrentHashMap<>();

  /**
   * Per-event mode only: the user's turn, written marked failed when the invocation started, held
   * until it completes (to unmark it) or fails. An invocation whose failure LangChain4j never
   * reports leaves its entry here; its turn is already stored, marked failed.
   */
  private final Map<UUID, MemoryMessage> questions = new ConcurrentHashMap<>();

  /** Per-event mode only: the authorship of each held question (#460). */
  private final Map<UUID, Map<String, String>> askers = new ConcurrentHashMap<>();

  private final AtomicLong failures = new AtomicLong();
  private final AtomicLong unclaimed = new AtomicLong();
  private final AtomicLong unmarked = new AtomicLong();
  private final java.util.concurrent.atomic.AtomicBoolean unclaimedWarning =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Built on a {@link MemoryChatMemoryProvider} (#349): its invocations' turns, or null. */
  private final InvocationTurns turns;

  /** The provider this listener is built on (#349), or null. */
  private final MemoryChatMemoryProvider memory;

  private ConversationCaptureListener(Builder builder) {
    if (builder.memory != null) {
      if (builder.sessions != null
          || builder.scopes != null
          || builder.writerTrust != null
          || builder.speaker != null
          || builder.subjectSpeaks) {
        throw new IllegalStateException(
            "A listener built on a MemoryChatMemoryProvider takes its sessions, scope"
                + " resolution and writer trust from that provider; do not also set sessions,"
                + " scopes, writerTrust, speaker or speakerIsScopeSubject");
      }
      this.sessions = builder.memory.sessions();
      this.scopes = builder.memory.scopes();
      this.turns = builder.memory.turns();
      this.memory = builder.memory;
      this.writerTrust = builder.memory.writerTrust();
      // The provider's speaker setting, as for the turns its memory writes (#460).
      this.speaker = builder.memory.speaker();
      this.subjectSpeaks = builder.memory.subjectSpeaks();
    } else {
      this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
      this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
      this.turns = null;
      this.memory = null;
      Speakers.requireOneSource(builder.speaker, builder.subjectSpeaks);
      this.speaker = builder.speaker;
      this.subjectSpeaks = builder.subjectSpeaks;
      this.writerTrust =
          builder.writerTrust == null
              ? com.integrallis.memory.api.provenance.Trust.REPORTED
              : builder.writerTrust;
    }
    this.clock = Objects.requireNonNull(builder.clock, "clock");
    this.executor = Objects.requireNonNull(builder.executor, "executor");
    this.mode = builder.mode == null ? availableMode() : builder.mode;
    if (mode == Mode.INVOCATION_SUMMARY && SUMMARY.isEmpty()) {
      throw new IllegalStateException(
          SUMMARY_LISTENER
              + " is not on the classpath (it arrived in LangChain4j 1.23.0); use Mode.PER_EVENT");
    }
    var registered = new ArrayList<AiServiceListener<?>>();
    if (mode == Mode.INVOCATION_SUMMARY) {
      registered.add(summaryListener(SUMMARY.orElseThrow()));
      if (turns != null) {
        // The summary arrives when the invocation has ended; the memory needs to know of it when
        // it starts, before LangChain4j adds the user's message.
        registered.add((AiServiceStartedListener) this::onMemoryStarted);
      }
    } else {
      registered.add((AiServiceStartedListener) this::onStarted);
      registered.add((AiServiceResponseReceivedListener) this::onResponse);
      registered.add((AiServiceCompletedListener) this::onCompleted);
      registered.add((AiServiceErrorListener) this::onError);
    }
    if (turns != null) {
      registered.add((InputGuardrailExecutedListener) this::onInputGuardrail);
      registered.add((OutputGuardrailExecutedListener) this::onOutputGuardrail);
      requestIssuedListener().ifPresent(registered::add);
    }
    this.listeners = List.copyOf(registered);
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

  /**
   * Built on a {@link MemoryChatMemoryProvider}: how many invocations did not add their question
   * through that provider's memory, and were written by this listener instead (#349).
   */
  public long unclaimedInvocations() {
    return unclaimed.get();
  }

  /**
   * Built on a {@link MemoryChatMemoryProvider}: how many failed invocations of asynchronous or
   * reactive AI Service methods (LangChain4j 1.23.0) left their question unmarked, because the
   * memory added it off the invocation's thread and LangChain4j names no invocation to a chat
   * memory (#349).
   */
  public long unmarkedFailures() {
    return unmarked.get();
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
      UserMessage asked = null;
      String answer = null;
      var completed = false;
      for (var event : (List<?>) types.events().invoke(summary)) {
        if (event instanceof AiServiceStartedEvent started) {
          user = userText(started.userMessage());
          asked = started.userMessage();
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
      if (turns != null) {
        var settled = settle((AiServiceEvent) summary);
        if (!writesItself(settled, (AiServiceEvent) summary, completed, now)) {
          return;
        }
        if (!java.util.Objects.equals(user, settled.text())) {
          asked = null;
        }
        user = settled.text();
      }
      var question = user == null ? null : MemoryMessage.of(MemoryMessage.Role.USER, user, now);
      var asker = user == null ? Map.<String, String>of() : askerOf(memoryId, asked, user);
      var reply =
          completed && answer != null
              ? MemoryMessage.of(MemoryMessage.Role.ASSISTANT, answer, now)
              : null;
      if (completed) {
        recordExchange(memoryId, question, reply, now, asker);
      } else if (question != null) {
        record(memoryId, List.of(question.markFailed()), now, asker);
      }
    } catch (ReflectiveOperationException | RuntimeException failure) {
      failed(failure);
    }
  }

  // --- Per event (every 1.x line) -------------------------------------

  private void onStarted(AiServiceStartedEvent event) {
    if (turns != null) {
      onMemoryStarted(event);
      return;
    }
    try {
      var text = userText(event.userMessage());
      if (text != null) {
        var now = clock.instant();
        var question = MemoryMessage.of(MemoryMessage.Role.USER, text, now);
        var asker = askerOf(memoryIdOf(event), event.userMessage(), text);
        var id = invocationIdOf(event);
        if (id == null) {
          // Nothing to correlate an outcome with: record the turn as it arrives.
          record(memoryIdOf(event), List.of(question), now, asker);
        } else {
          // Marked failed until a completion says otherwise: a failure may never be reported.
          questions.put(id, question);
          askers.put(id, asker);
          record(memoryIdOf(event), List.of(question.markFailed()), now, asker);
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
      var asker = askers.remove(id);
      var text = answers.remove(id);
      var now = clock.instant();
      if (turns != null) {
        var settled = settle(event);
        if (!writesItself(settled, event, true, now)) {
          return;
        }
        question =
            settled.text() == null
                ? null
                : MemoryMessage.of(MemoryMessage.Role.USER, settled.text(), now);
        asker =
            settled.text() == null ? Map.of() : askerOf(memoryIdOf(event), null, settled.text());
      }
      var reply = text == null ? null : MemoryMessage.of(MemoryMessage.Role.ASSISTANT, text, now);
      recordExchange(memoryIdOf(event), question, reply, now, asker == null ? Map.of() : asker);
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
      askers.remove(id);
      if (turns != null) {
        var now = clock.instant();
        var settled = settle(event);
        if (writesItself(settled, event, false, now) && settled.text() != null) {
          var question = MemoryMessage.of(MemoryMessage.Role.USER, settled.text(), now);
          record(
              memoryIdOf(event),
              List.of(question.markFailed()),
              now,
              askerOf(memoryIdOf(event), null, settled.text()));
        }
      }
      // Unbound, the turn was written marked failed when the invocation started; it stays so.
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  // --- Built on a MemoryChatMemoryProvider (#349) ------------------------

  /** Puts the invocation on this thread, unless its method adds its question off the thread. */
  private void onMemoryStarted(AiServiceStartedEvent event) {
    try {
      var id = invocationIdOf(event);
      if (id != null) {
        turns.started(
            scopeOf(memoryIdOf(event)),
            id,
            userText(event.userMessage()),
            !AsyncServices.isAsynchronous(event.invocationContext()),
            AsyncServices.isStreaming(event.invocationContext()));
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  /** What an input guardrail made of the question, for an invocation the memory never saw. */
  private void onInputGuardrail(InputGuardrailExecutedEvent event) {
    try {
      var id = invocationIdOf(event);
      var result = event.result();
      if (id == null || result == null) {
        return;
      }
      switch (result.result()) {
        case FAILURE, FATAL -> turns.refused(id);
        case SUCCESS_WITH_RESULT -> turns.rewrote(id, userText(event.rewrittenUserMessage()));
        default -> {}
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  /**
   * An output guardrail rejected an answer (owner decision 2026-11-10, #349): the answer's turn,
   * found by the identity of the message LangChain4j added, is hidden at the invocation's outcome,
   * whatever the outcome. LangChain4j keeps a rejected answer in the chat memory when the reprompt
   * that follows succeeds ({@code OutputGuardrailExecutor} 1.17.2 {@code :80-96}), and it must not
   * be extracted or handed back as conversation.
   */
  private void onOutputGuardrail(OutputGuardrailExecutedEvent event) {
    try {
      var id = invocationIdOf(event);
      var result = event.result();
      var request = event.request();
      if (id == null || result == null || request == null || request.responseFromLLM() == null) {
        return;
      }
      memory.revive(id); // an event carrying its id: it is alive
      if (result.isSuccess()) {
        memory.accepted(id, request.responseFromLLM().aiMessage());
        return;
      }
      // A streaming invocation's guardrail runs here, on the model's callback thread, and removes
      // the answer on it synchronously: the invocation is put on this thread until its outcome.
      turns.adopt(id);
      memory.rejected(id, request.responseFromLLM().aiMessage());
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  /**
   * The request-issued event fires after the AI Service added the question and before it calls the
   * model (LangChain4j 1.17.0+). An invocation still on the thread then has not added a question
   * through this memory. 1.6.0 has no such event type ({@code
   * dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent} is absent from its
   * langchain4j-core), so the listener is created by name, and only where the type exists.
   */
  private Optional<AiServiceListener<?>> requestIssuedListener() {
    final Class<?> type;
    try {
      type = Class.forName(REQUEST_ISSUED_EVENT, false, AiServiceListener.class.getClassLoader());
    } catch (ClassNotFoundException | LinkageError absent) {
      return Optional.empty();
    }
    return Optional.of(
        new AiServiceListener<AiServiceEvent>() {
          @Override
          @SuppressWarnings("unchecked")
          public Class<AiServiceEvent> getEventClass() {
            return (Class<AiServiceEvent>) type;
          }

          @Override
          public void onEvent(AiServiceEvent event) {
            try {
              var id = invocationIdOf(event);
              if (id != null) {
                memory.revive(id); // an event carrying its id: it is alive
                turns.requestIssued(id);
              }
            } catch (RuntimeException failure) {
              failed(failure);
            }
          }
        });
  }

  /** The session a memory id names. */
  private MemoryScope scopeOf(Object memoryId) {
    var scope = scopes.resolve(memoryId == null ? DEFAULT_CONVERSATION_ID : memoryId);
    return Objects.requireNonNull(scope, "scope resolved for " + memoryId);
  }

  /** What was recorded of the invocation, which is forgotten and taken off this thread. */
  private InvocationTurns.Settled settle(AiServiceEvent event) {
    var id = invocationIdOf(event);
    if (id == null) {
      return InvocationTurns.Settled.unknown();
    }
    var settled = memory == null ? turns.settle(id) : memory.settle(id);
    if (memory != null) {
      memory.releaseIfIdle();
    }
    return settled;
  }

  /**
   * Settles an invocation's question in the memory: on a failure its exact turn is marked, on the
   * reporting thread, before LangChain4j hands the failure to the application. Answers whether this
   * listener must write the invocation itself: when the memory never had its question on the
   * invocation's thread. A synchronous invocation in that state did not add its question through
   * this memory (a service without chat memory, one with another memory, a failure before the add);
   * it is written as an unbound listener writes one, in the words an input guardrail left, not at
   * all when a guardrail refused it, counted, and reported once. An asynchronous one (1.23.0) added
   * its question off its thread, so its turn cannot be named: it is not written again, and a
   * failure of it is counted, unmarked.
   */
  private boolean writesItself(
      InvocationTurns.Settled settled, AiServiceEvent event, boolean completed, Instant now) {
    if (!settled.known()) {
      return false;
    }
    try {
      memory.complete(settled, completed, now);
    } catch (RuntimeException failure) {
      failed(failure); // the provider retains the hold and retries the outcome on its next sweep
    }
    if (settled.claimed()) {
      return false;
    }
    if (!settled.onThread()) {
      if (!completed) {
        unmarked.incrementAndGet();
      }
      return false;
    }
    if (settled.refused()) {
      return false; // A guardrail kept it out of memory on purpose: nothing missing, nothing
      // written.
    }
    unclaimed.incrementAndGet();
    if (unclaimedWarning.compareAndSet(false, true)) {
      var context = event.invocationContext();
      LOG.log(
          System.Logger.Level.WARNING,
          "ConversationCaptureListener is built on a MemoryChatMemoryProvider, but "
              + (context == null
                  ? "an AI service"
                  : context.interfaceName() + "." + context.methodName())
              + " did not add its question through that provider's memory (a service without"
              + " chat memory, one with another memory, or a failure before the add). The listener"
              + " wrote the turn itself; unclaimedInvocations() counts these (#349). Logged once"
              + " per listener.");
    }
    return true;
  }

  private void recordAnswer(AiServiceEvent event, String text) {
    var now = clock.instant();
    record(
        memoryIdOf(event),
        List.of(MemoryMessage.of(MemoryMessage.Role.ASSISTANT, text, now)),
        now,
        Map.of());
  }

  // --- Writing ---------------------------------------------------------

  /**
   * The authorship of a user turn (#460), from this listener's speaker hook or the scope's subject
   * ({@link Speakers}); never from the message. Where LangChain4j hands this listener only the
   * question's text (a provider-bound invocation's settled question), the hook is given a message
   * rebuilt from that text.
   */
  private Map<String, String> askerOf(Object memoryId, UserMessage asked, String text) {
    return Speakers.authorship(
        speaker,
        subjectSpeaks,
        memoryId,
        scopes.resolve(memoryId),
        asked == null ? UserMessage.from(text) : asked);
  }

  /** Appends turns, in one step under the session's lock, through the per-session chain. */
  private void record(
      Object memoryId, List<MemoryMessage> turns, Instant now, Map<String, String> asker) {
    if (turns.isEmpty()) {
      return;
    }
    enqueue(
        memoryId,
        scope ->
            sessions.serialized(
                scope,
                () -> {
                  for (var turn : turns) {
                    sessions.append(
                        scope,
                        turn,
                        now,
                        writerTrust,
                        turn.role() == MemoryMessage.Role.USER ? asker : Map.of());
                  }
                  return null;
                }));
  }

  /** A completed exchange, through {@link WorkingMemorySessions#recordExchange}. */
  private void recordExchange(
      Object memoryId,
      MemoryMessage question,
      MemoryMessage answer,
      Instant now,
      Map<String, String> asker) {
    if (question == null) {
      record(memoryId, answer == null ? List.of() : List.of(answer), now, Map.of());
      return;
    }
    enqueue(
        memoryId,
        scope -> sessions.recordExchange(scope, question, answer, now, writerTrust, asker));
  }

  /** Resolves the session on the caller's thread and hands the write to the executor. */
  private void enqueue(Object memoryId, java.util.function.Consumer<MemoryScope> body) {
    var scope = scopes.resolve(memoryId == null ? DEFAULT_CONVERSATION_ID : memoryId);
    Objects.requireNonNull(scope, "scope resolved for " + memoryId);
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
    private MemoryChatMemoryProvider memory;
    private com.integrallis.memory.api.provenance.Trust writerTrust;
    private java.util.function.BiFunction<
            Object, UserMessage, com.integrallis.memory.api.security.Principal>
        speaker;
    private boolean subjectSpeaks;

    /**
     * Builds this listener on the {@link MemoryChatMemoryProvider} its AI Service keeps its chat
     * memory in (#349). The memory writes the conversation; this listener marks a question failed
     * when the model call fails, by identity, and writes none of the memory's turns again. Sessions
     * and scope resolution are taken from the provider, so do not also set them. Register this
     * listener's {@link ConversationCaptureListener#listeners()} on the same AI Service.
     */
    public Builder chatMemory(MemoryChatMemoryProvider memory) {
      this.memory = Objects.requireNonNull(memory, "memory");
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

    /**
     * The trust the source writing these conversations earns (#658), recorded against each turn
     * this listener appends ({@code WorkingMemorySessions.TURN_TRUST_PREFIX}), as the facade's
     * {@code Memory.append(Principal, ...)} records its writer's: what extraction stages from a
     * turn below {@code REPORTED} stays held at that level, whoever promotes it. {@code REPORTED}
     * by default, which records nothing. A listener built on a {@link MemoryChatMemoryProvider}
     * takes the provider's ({@link MemoryChatMemoryProvider.Builder#writerTrust}) instead.
     */
    public Builder writerTrust(com.integrallis.memory.api.provenance.Trust writerTrust) {
      this.writerTrust = Objects.requireNonNull(writerTrust, "writerTrust");
      return this;
    }

    /**
     * Who each user turn this listener appends is attributed to (#460): given the memory id and the
     * user message, the principal whose words it is, in the conversation's tenant. Author-scoped
     * erasure selects turns by this stamp. Set it when a conversation is shared (a channel), so
     * each turn names its real speaker. Only this hook decides the stamp: a message cannot set it.
     * Without it, or {@link #speakerIsScopeSubject()}, user turns are not stamped and author
     * erasure refuses their partition. A listener built on a {@link MemoryChatMemoryProvider} takes
     * the provider's setting instead.
     */
    public Builder speaker(
        java.util.function.BiFunction<
                Object, UserMessage, com.integrallis.memory.api.security.Principal>
            speaker) {
      this.speaker = Objects.requireNonNull(speaker, "speaker");
      return this;
    }

    /**
     * Declares that every conversation this listener captures is its scope subject's alone (#460):
     * each user turn is stamped as the subject's, so author-scoped erasure of that person selects
     * it. Only for a scope that is one person's; a shared scope (a channel) stamped this way would
     * attribute every speaker's words to the channel, so use {@link #speaker} there. Without
     * either, user turns are not stamped and author erasure refuses their partition.
     */
    public Builder speakerIsScopeSubject() {
      this.subjectSpeaks = true;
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
