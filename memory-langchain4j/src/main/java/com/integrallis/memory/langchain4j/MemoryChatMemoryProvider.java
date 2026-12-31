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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.WorkingMemorySessions;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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

  private final WorkingMemorySessions sessions;
  private final MemoryChatMemoryStore.ConversationScope scopes;
  private final Clock clock;
  private final Executor executor;
  private final int maxMessages;
  private final com.integrallis.memory.api.provenance.Trust writerTrust;

  /** Who a user turn is attributed to (#460); null: see {@link #subjectSpeaks}. */
  private final java.util.function.BiFunction<
          Object,
          dev.langchain4j.data.message.UserMessage,
          com.integrallis.memory.api.security.Principal>
      speaker;

  /** Each conversation is its scope subject's alone: a user turn is the subject's (#460). */
  private final boolean subjectSpeaks;

  private final InvocationTurns turns = new InvocationTurns();

  /**
   * The conversations' views, most recently used last, at most {@value #CONVERSATIONS} (a
   * conversation with a running invocation is pinned and never dropped for the bound); a
   * conversation's are dropped when its session leaves working memory. Guarded by itself; nothing
   * but {@link InvocationTurns}' leaf monitor is taken inside.
   */
  private final LinkedHashMap<MemoryScope, ChatView> views = new LinkedHashMap<>(16, 0.75f, true);

  private final AtomicLong oversized = new AtomicLong();
  private final AtomicLong copied = new AtomicLong();
  private final AtomicBoolean copiedWarning = new AtomicBoolean();

  /** How many conversations' views are kept. */
  static final int CONVERSATIONS = 1024;

  private static final System.Logger LOG =
      System.getLogger(MemoryChatMemoryProvider.class.getName());

  private MemoryChatMemoryProvider(Builder builder) {
    this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.clock = builder.clock;
    this.executor = builder.executor;
    this.maxMessages = builder.maxMessages;
    this.writerTrust = builder.writerTrust;
    Speakers.requireOneSource(builder.speaker, builder.subjectSpeaks);
    this.speaker = builder.speaker;
    this.subjectSpeaks = builder.subjectSpeaks;
    // One gate and one session-gone callback per sessions instance, consulting live providers
    // weakly (SessionProviders): a session that leaves working memory takes its views with it;
    // what is kept for a turn goes with it when compaction folds it; an invocation's turns wait for
    // its outcome (or its guardrails' acceptance) before extraction is offered them, because
    // LangChain4j stores an answer before its output guardrails judge it.
    SessionProviders.register(this, sessions);
  }

  private final AtomicLong decided = new AtomicLong();
  private final AtomicLong lastSweep = new AtomicLong(Long.MIN_VALUE);
  private final java.util.concurrent.ConcurrentHashMap<InvocationTurns.Settled, Boolean> outcomes =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Settle under the same session lock as a sweep's decision, retaining the extraction hold. */
  InvocationTurns.Settled settle(java.util.UUID id) {
    var scope = turns.scopeOf(id);
    return scope == null
        ? InvocationTurns.Settled.unknown()
        : sessions.serialized(scope, () -> turns.settle(id));
  }

  /** Persist an outcome before releasing its turns; a failed write is retried by a sweep. */
  void complete(InvocationTurns.Settled outcome, boolean succeeded, java.time.Instant at) {
    outcomes.put(outcome, succeeded);
    persistOutcome(outcome, at);
    releaseIfIdle();
  }

  private void persistOutcome(InvocationTurns.Settled outcome, java.time.Instant at) {
    sessions.serialized(
        outcome.scope(),
        () -> {
          var succeeded = outcomes.get(outcome);
          if (succeeded == null) {
            return null;
          }
          if (outcome.turn() != null) {
            if (succeeded) {
              sessions.unmarkTurnFailed(outcome.scope(), outcome.turn(), at);
            } else {
              sessions.markTurnFailed(outcome.scope(), outcome.turn(), at);
            }
          }
          if (!succeeded && outcome.claimed()) {
            for (var turn : outcome.added()) {
              sessions.markTurnFailed(outcome.scope(), turn, at);
            }
          }
          if (!outcome.hide().isEmpty()) {
            MemoryChatMemory.hide(this, outcome.scope(), outcome.hide(), at);
          }
          if (succeeded && outcome.wasDecided()) {
            turns.countRevived();
          }
          turns.finished(outcome);
          outcomes.remove(outcome);
          return null;
        });
  }

  private static final long SWEEP_EVERY_NANOS = 1_000_000_000L;

  /**
   * Decides the turns of invocations that may not report an outcome (owner decision of #296: an
   * unanswered question is kept, marked failed): an invocation silent for {@code
   * InvocationTurns.STALE_AFTER} (30 minutes), or whose session would otherwise expire first (at
   * its expiry less a margin of a tenth of its TTL, at most five minutes), has its question marked
   * failed, and is counted ({@link #decidedWithoutOutcome()}). A time-based decision is a guess, so
   * it does the least: the turns the invocation added are released to extraction as conversation,
   * nothing is hidden or withdrawn (those are for a rejection or a reported failure), and the
   * invocation's own view is unchanged, so one that is alive after all is never damaged. A success
   * reported later takes the failed mark off. A tombstone is forgotten two hours after its
   * decision; forgetting is final, and a clear it was taken for takes effect then.
   *
   * <p>Each decision is one step under the conversation's session lock, re-checked there against a
   * revival that raced it (a generation number), and counted only once its failed mark is stored: a
   * store failure leaves it undecided, retried by the next sweep. Runs at every extraction pass and
   * every chat-memory operation over the sessions, and when the application schedules it ({@link
   * #sweep()}, {@link #sweepEvery}), at most once a second. Called holding no session lock.
   */
  void sweepOwn() {
    var now = turns.now();
    var previous = lastSweep.get();
    if ((previous != Long.MIN_VALUE && now - previous < SWEEP_EVERY_NANOS)
        || !lastSweep.compareAndSet(previous, now)) {
      return; // swept within the second, or another thread is sweeping this provider now
    }
    var expiring = new java.util.HashSet<MemoryScope>();
    var at = clock.instant();
    for (var scope : turns.undecidedScopes()) {
      try {
        if (expiring(scope, at)) {
          expiring.add(scope);
        }
      } catch (Throwable failure) {
        // One unreadable session: not taken as expiring; the staleness rule still applies to it,
        // and every other conversation is swept.
        LOG.log(
            System.Logger.Level.WARNING,
            "could not read a session to check its expiry; it is decided by staleness only (#349)",
            failure);
      }
    }
    for (var outcome : outcomes.keySet()) {
      try {
        persistOutcome(outcome, at);
      } catch (Throwable failure) {
        LOG.log(
            System.Logger.Level.WARNING,
            "could not persist an invocation outcome; its turns remain held for retry (#349)",
            failure);
      }
    }
    var due = turns.due(expiring::contains);
    for (var last : due.finals()) {
      finish(last, at);
    }
    for (var candidate : due.candidates()) {
      try {
        var counted =
            sessions.serialized(
                candidate.scope(),
                () -> {
                  if (!turns.stillDue(candidate)) {
                    return false; // revived (or settled) since the sweep prepared it
                  }
                  // Stored first: a failure leaves it undecided, so the next sweep retries it.
                  sessions.markTurnFailed(candidate.scope(), candidate.question(), at);
                  return turns.decide(candidate);
                });
        if (counted) {
          decided.incrementAndGet();
        }
      } catch (Throwable failure) {
        LOG.log(
            System.Logger.Level.WARNING,
            "could not decide the turns of an invocation without an outcome; retried at the next"
                + " sweep (#349)",
            failure);
      }
    }
    releaseIfIdle();
  }

  /** Whether {@code scope}'s session would expire before the next chance to decide its turns. */
  private boolean expiring(MemoryScope scope, java.time.Instant at) {
    var session = sessions.get(scope, at).orElse(null);
    if (session == null) {
      return false;
    }
    var margin = session.ttl().dividedBy(10);
    if (margin.compareTo(java.time.Duration.ofMinutes(5)) > 0) {
      margin = java.time.Duration.ofMinutes(5);
    }
    var deadline = session.lastAccessedAt().plus(session.ttl()).minus(margin);
    return !at.isBefore(deadline);
  }

  /**
   * Forgotten for good: an undecided question is marked failed, and a clear it was taken for takes
   * effect, withdrawing anything staged from the cleared turns. Its question and cleared turns are
   * held from extraction from the moment it is forgotten until this has persisted them ({@link
   * InvocationTurns#finished}); a failed step is retried by the next sweep, still held.
   */
  private void finish(InvocationTurns.Final last, java.time.Instant at) {
    var scope = last.scope();
    if (last.question() != null) {
      try {
        sessions.markTurnFailed(scope, last.question(), at);
        decided.incrementAndGet();
      } catch (Throwable failure) {
        turns.retry(last);
        LOG.log(
            System.Logger.Level.WARNING,
            "could not mark the question of a forgotten invocation; retried at the next sweep"
                + " (#349)",
            failure);
        return;
      }
    }
    if (!last.hide().isEmpty()) {
      try {
        var views = existingView(scope);
        if (views != null) {
          views.hid();
        }
        sessions.hideTurns(scope, last.hide(), true, at);
      } catch (Throwable failure) {
        turns.retry(last, new InvocationTurns.Final(scope, null, last.hide()));
        LOG.log(
            System.Logger.Level.WARNING,
            "could not apply the clear of a forgotten invocation; retried at the next sweep (#349)",
            failure);
        return;
      }
    }
    turns.finished(last);
  }

  /**
   * Sweeps now every provider over this provider's {@link WorkingMemorySessions} that has an
   * invocation not yet settled or forgotten, each at most once a second: decides the questions of
   * invocations that will report no outcome, and finishes forgotten ones. Sweeps also run at every
   * extraction pass and chat-memory operation, so an application calls this (or {@link
   * #sweepEvery}) only to have them decided while its conversations are idle. A failure of one
   * provider is logged and the rest are swept; this method never throws.
   */
  public void sweep() {
    SessionProviders.sweepAll(sessions);
  }

  /**
   * Schedules {@link #sweep()} on the application's {@code scheduler} every {@code period}. This
   * library starts no thread of its own: the application owns the scheduler, its threads and its
   * shutdown, and cancels the returned future (or shuts the scheduler down) when it is done with
   * the provider. The scheduled task refers to the provider weakly: a provider the application
   * dropped without cancelling is still collected, and the task cancels itself at its next run.
   */
  public java.util.concurrent.ScheduledFuture<?> sweepEvery(
      java.util.concurrent.ScheduledExecutorService scheduler, java.time.Duration period) {
    Objects.requireNonNull(scheduler, "scheduler");
    Objects.requireNonNull(period, "period");
    if (period.isNegative() || period.isZero()) {
      throw new IllegalArgumentException("period must be positive: " + period);
    }
    var nanos = period.toNanos();
    var task = new WeakSweep(new java.lang.ref.WeakReference<>(this));
    var future =
        scheduler.scheduleWithFixedDelay(
            task, nanos, nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    task.future.set(future);
    return future;
  }

  /** A scheduled sweep that holds its provider weakly and cancels itself once it is collected. */
  private static final class WeakSweep implements Runnable {
    private final java.lang.ref.WeakReference<MemoryChatMemoryProvider> provider;
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>
        future = new java.util.concurrent.atomic.AtomicReference<>();

    WeakSweep(java.lang.ref.WeakReference<MemoryChatMemoryProvider> provider) {
      this.provider = provider;
    }

    @Override
    public void run() {
      var alive = provider.get();
      if (alive == null) {
        var scheduled = future.get();
        if (scheduled != null) {
          scheduled.cancel(false); // not rescheduled: the scheduler drops the task
        }
        return;
      }
      alive.sweep();
    }
  }

  /**
   * An invocation claimed its question through this provider: the provider is held strongly until
   * every invocation it tracks with a question has settled or been forgotten, so an application
   * that drops a per-request provider mid-stream still has its question decided. A listener whose
   * service has no chat memory never claims, so it never holds a provider.
   */
  void busy(MemoryScope scope) {
    SessionProviders.hold(this, scope);
  }

  /**
   * An event carrying invocation {@code id} arrived: it is alive. A decided invocation is revived:
   * its question's failed mark comes off, and the turns its thread added meanwhile are its own,
   * held until its outcome. One step under the conversation's session lock, so a sweep deciding it
   * concurrently either sees the revival or is undone by it.
   */
  void revive(java.util.UUID id) {
    var scope = turns.scopeOf(id);
    if (scope == null) {
      return;
    }
    sessions.serialized(
        scope,
        () -> {
          var question = turns.revive(id);
          if (question != null) {
            sessions.unmarkTurnFailed(scope, question, clock.instant());
          }
          return null;
        });
  }

  /**
   * How many decided invocations turned out alive: revived by an event carrying their id, or
   * succeeding after the decision. Counted the same on every LangChain4j line.
   */
  public long revivedInvocations() {
    return turns.revived();
  }

  /**
   * Re-indexes the provider to the conversations it may still hold turns of; it can be collected
   * again once it holds none.
   */
  void releaseIfIdle() {
    SessionProviders.reindex(this);
  }

  /** Guards this provider's entry in the gate's index: holds and re-indexes never interleave. */
  final Object indexLock = new Object();

  /** Conversations in the shared gate index; guarded by {@link #indexLock} (#726). */
  final java.util.Set<MemoryScope> indexedScopes = new java.util.HashSet<>();

  /**
   * An invocation whose turns were decided without an outcome succeeded after all: its question is
   * unmarked (the decision hid nothing).
   */
  void undecide(InvocationTurns.Settled settled) {
    succeeded(settled);
  }

  /**
   * An invocation succeeded: its question's failed mark comes off, whatever this provider recorded
   * of a decision (a sweep and a revival may have interleaved). Idempotent; nothing when the
   * invocation carries no question.
   */
  void succeeded(InvocationTurns.Settled settled) {
    complete(settled, true, clock.instant());
  }

  /**
   * How many invocations had their turns decided without an outcome: silent for 30 minutes, or
   * about to lose their session (their question marked failed).
   */
  public long decidedWithoutOutcome() {
    return decided.get();
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Every message a store from {@link #chatMemoryStore()} handed out, by identity (#507 review).
   */
  private final StoreReads storeReads = new StoreReads();

  StoreReads storeReads() {
    return storeReads;
  }

  /**
   * A {@link MemoryChatMemoryStore} on this provider's sessions, for an application that keeps
   * LangChain4j's own chat memory (a {@code MessageWindowChatMemory}, say) over this library's
   * working memory (#349). Its saves are attributed to this provider's invocations as this
   * provider's memories' adds are, so a {@link ConversationCaptureListener} built on this provider
   * marks a question the store saved failed when its model call fails.
   */
  public MemoryChatMemoryStore chatMemoryStore() {
    return new MemoryChatMemoryStore(this);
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

  /**
   * How many messages arrived that were copies of messages a view handed out (equal, not the same
   * object) inside an invocation's own clear and re-add, or copies of the summary note: the memory
   * is wrapped by something that copies messages, which defeats failure marking for them (#349).
   */
  public long copiedMessages() {
    return copied.get();
  }

  /**
   * How many views handed the model more than the session's token budget or {@code maxMessages},
   * because the current exchange alone (the question and its tool rounds) exceeded them: it is
   * always handed over whole, so the model is never sent a request without the question.
   */
  public long oversizedWindows() {
    return oversized.get();
  }

  /**
   * How many invocations were settled as stale: running longer than {@code
   * InvocationTurns.STALE_AFTER} (30 minutes) without an outcome, as a stream started with {@code
   * ignoreErrors()} below LangChain4j 1.23.0 can.
   */
  public long staleInvocations() {
    return turns.stale();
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

  /** The trust recorded against every turn this provider's memories and store write (#658). */
  com.integrallis.memory.api.provenance.Trust writerTrust() {
    return writerTrust;
  }

  /** Who the user turns this provider's memories, store and listener write are attributed to. */
  java.util.function.BiFunction<
          Object,
          dev.langchain4j.data.message.UserMessage,
          com.integrallis.memory.api.security.Principal>
      speaker() {
    return speaker;
  }

  /** Whether this provider declared each conversation its scope subject's alone (#460). */
  boolean subjectSpeaks() {
    return subjectSpeaks;
  }

  int maxMessages() {
    return maxMessages;
  }

  InvocationTurns turns() {
    return turns;
  }

  /** The conversation's views, as handed to LangChain4j. */
  ChatView view(MemoryScope scope) {
    synchronized (views) {
      var view = views.computeIfAbsent(scope, key -> new ChatView());
      var oldest = views.keySet().iterator();
      while (views.size() > CONVERSATIONS && oldest.hasNext()) {
        var candidate = oldest.next();
        if (!candidate.equals(scope) && !turns.hasRunning(candidate)) {
          oldest.remove();
        }
      }
      return view;
    }
  }

  void forget(MemoryScope scope) {
    synchronized (views) {
      views.remove(scope);
    }
  }

  /**
   * An output guardrail of invocation {@code id} rejected {@code answer}: the turn this memory
   * stored it as, by identity, is hidden at the invocation's outcome. Nothing when this memory did
   * not store it.
   */
  void rejected(java.util.UUID id, dev.langchain4j.data.message.ChatMessage answer) {
    var scope = turns.scopeOf(id);
    if (scope == null || answer == null) {
      return;
    }
    sessions.serialized(
        scope,
        () -> {
          var views = existingView(scope);
          var turn = views == null ? null : views.storedAs(answer);
          if (turn == null) {
            if (turns.addedAnswerWithText(id, ChatMessages.textOf(answer))) {
              copied(); // A wrapper copied the answer on its way in: it cannot be named.
            }
            return null;
          }
          turns.rejected(id, turn);
          // Hidden now, persisted: out of extraction and of every other reader's view at once, and
          // what an extraction pass already staged from it is discarded. The rejecting
          // invocation's own reads still show it until its outcome.
          views.hid();
          sessions.hideTurns(scope, java.util.List.of(turn), true, clock.instant());
          return null;
        });
  }

  /**
   * An output guardrail of invocation {@code id} accepted {@code answer}: the turn this memory
   * stored it as may be extracted before the invocation's outcome.
   */
  void accepted(java.util.UUID id, dev.langchain4j.data.message.ChatMessage answer) {
    var scope = turns.scopeOf(id);
    if (scope == null || answer == null) {
      return;
    }
    sessions.serialized(
        scope,
        () -> {
          var views = existingView(scope);
          var turn = views == null ? null : views.storedAs(answer);
          if (turn != null) {
            turns.accepted(id, turn);
          }
          return null;
        });
  }

  void oversized() {
    oversized.incrementAndGet();
  }

  /** A message that copies one a view handed out arrived: counted, and reported once. */
  void copied() {
    copied.incrementAndGet();
    if (copiedWarning.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "MemoryChatMemory was handed a copy of a message it handed out: the memory is wrapped by"
              + " something that copies messages. Failure marking and hiding a rejected answer"
              + " need the original instances; a copy is attributed to no invocation, never"
              + " marked failed, and a copied rejected answer is not hidden."
              + " copiedMessages() counts these (#349). Logged once per provider.");
    }
  }

  /** How many conversations' views are kept now (at most {@value #CONVERSATIONS}). */
  int conversationsViewed() {
    synchronized (views) {
      return views.size();
    }
  }

  /** The conversation's views if any are kept, without creating them. */
  ChatView existingView(MemoryScope scope) {
    synchronized (views) {
      return views.get(scope);
    }
  }

  /** Assembly; the sessions and a scope resolution are required. */
  public static final class Builder {
    private WorkingMemorySessions sessions;
    private MemoryChatMemoryStore.ConversationScope scopes;
    private Clock clock = Clock.systemUTC();
    private Executor executor = VirtualThreads.EXECUTOR;
    private int maxMessages;
    private com.integrallis.memory.api.provenance.Trust writerTrust =
        com.integrallis.memory.api.provenance.Trust.REPORTED;
    private java.util.function.BiFunction<
            Object,
            dev.langchain4j.data.message.UserMessage,
            com.integrallis.memory.api.security.Principal>
        speaker;
    private boolean subjectSpeaks;

    private Builder() {}

    /**
     * Who each user turn this provider's chat memories and store write is attributed to (#460):
     * given the memory id and the user message, the principal whose words it is, in the
     * conversation's tenant. Author-scoped erasure selects turns by this stamp. Set it when a
     * conversation is shared (a channel), so each turn names its real speaker. Only this hook
     * decides the stamp: a message cannot set it. Without it, or {@link #speakerIsScopeSubject()},
     * user turns are not stamped and author erasure refuses their partition. A capture listener
     * built on this provider uses the same setting.
     */
    public Builder speaker(
        java.util.function.BiFunction<
                Object,
                dev.langchain4j.data.message.UserMessage,
                com.integrallis.memory.api.security.Principal>
            speaker) {
      this.speaker = Objects.requireNonNull(speaker, "speaker");
      return this;
    }

    /**
     * Declares that every conversation of this provider is its scope subject's alone (#460): each
     * user turn its chat memories and store write is stamped as the subject's, so author-scoped
     * erasure of that person selects it. Only for a scope that is one person's; a shared scope (a
     * channel) stamped this way would attribute every speaker's words to the channel, so use {@link
     * #speaker} there. Without either, user turns are not stamped and author erasure refuses their
     * partition.
     */
    public Builder speakerIsScopeSubject() {
      this.subjectSpeaks = true;
      return this;
    }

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

    /**
     * The trust the source writing these conversations earns (#658), recorded against each turn the
     * memories and the store write ({@code WorkingMemorySessions.TURN_TRUST_PREFIX}), as the
     * facade's {@code Memory.append(Principal, ...)} records its writer's: what extraction stages
     * from a turn below {@code REPORTED} stays held at that level, whoever promotes it. {@code
     * REPORTED} by default, which records nothing.
     */
    public Builder writerTrust(com.integrallis.memory.api.provenance.Trust writerTrust) {
      this.writerTrust = Objects.requireNonNull(writerTrust, "writerTrust");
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
