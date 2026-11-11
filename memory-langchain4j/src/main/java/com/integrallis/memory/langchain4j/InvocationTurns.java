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
import dev.langchain4j.data.message.ChatMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Which AI Service invocation added which turns to a {@link MemoryChatMemory} (#349), by identity:
 * no words are compared.
 *
 * <p>LangChain4j hands a {@code ChatMemory} no invocation id: {@code ChatMemoryProvider.get(Object
 * memoryId)} and {@code ChatMemory.add(ChatMessage)} are all it calls ({@code
 * ChatMemoryProvider.java:23}, {@code ChatMemory.java} 1.6.0 {@code :26}, 1.17.2 {@code :29},
 * 1.23.0 {@code :34}); an upstream issue proposes that the invocation's identity reach chat-memory
 * operations (langchain4j/langchain4j#7047). What it does give is a thread: on every supported line
 * the AI Service fires the started event and then adds the user's message, augmented and passed
 * through input guardrails, in one call on the calling thread ({@code DefaultAiServices.java} 1.6.0
 * {@code :250}/{@code :311}, 1.17.2 {@code :209}/{@code :267}, 1.23.0 {@code :408}/{@code :1026}
 * for every return type that is neither asynchronous nor reactive), and listeners run synchronously
 * on the firing thread. So the capture listener puts the invocation on that thread's stack at its
 * started event ({@link #started}), and the memory's next user-message add on that thread, for that
 * conversation, is that invocation's question ({@link #claimQuestion}). The invocation stays on the
 * stack until its outcome, and every other turn added on that thread while it is innermost (model
 * answers, tool requests and results of a blocking call) is its own too ({@link #attribute}). A
 * turn added on a thread with no invocation on it (a streaming response, which arrives on the
 * model's thread; an asynchronous service's add; an application's own add) is no invocation's, full
 * stop, and counted: it is never marked by another invocation's failure. A stack, because an AI
 * service may run inside another's invocation (an input guardrail that asks a model): the inner one
 * is pushed above and leaves when it ends.
 *
 * <p>An invocation leaves its thread's stack on its outcome, reported on any thread, and, from
 * LangChain4j 1.17.0 on, when it issues its model request without having added a question here (its
 * service keeps its history elsewhere): {@code AiServiceRequestIssuedEvent} fires after the add and
 * before the model call ({@code AiServiceTokenStream.java} 1.17.2 {@code :252}, {@code
 * ToolService.java} {@code :819}; 1.23.0 {@code DefaultAiServices.java:876}, {@code
 * ToolService.java:1794}). 1.6.0 has no such event, so there an invocation whose service keeps its
 * history elsewhere stays on its thread until it ends, and a user message added on that thread to
 * the same conversation outside any invocation meanwhile would be taken for its question.
 *
 * <p>An asynchronous or reactive method (1.23.0) adds its question off the calling thread, through
 * {@code ChatMemory.addAsync}; the listener leaves such an invocation off the thread ({@link
 * AsyncServices}), so its question is claimed by no invocation and its failure is not marked, until
 * LangChain4j names the invocation to the chat memory (langchain4j/langchain4j#7047).
 *
 * <p><b>A clear within an invocation.</b> LangChain4j's output guardrail removes a message by
 * reading {@code messages()}, calling {@code clear()} and adding back what it keeps, all on the
 * invocation's thread. The invocation records the view it last read ({@link #viewed}); its {@code
 * clear()} records "this invocation cleared that view" and changes nothing stored ({@link
 * #openClear}); objects of that view added back are kept ({@link #readd}). At the invocation's
 * outcome, reported by its id, the view's turns that were not added back are answered for hiding
 * ({@link Settled#hide()}). Nothing is removed or hidden in between, so a concurrent invocation on
 * the same conversation is never affected by a clear in progress.
 *
 * <p>Bounded: at most {@value #LIMIT} invocations are tracked; one more forgets the oldest, and
 * {@link #forgotten()} counts it. The monitor of this object is a leaf: nothing is called while
 * holding it.
 */
final class InvocationTurns {

  static final int LIMIT = 4096;

  /** An invocation, from its started event to its outcome. */
  static final class Entry {
    final UUID id;
    final MemoryScope scope;
    final String question;
    final boolean onThread;
    final Thread thread;

    /** A streaming invocation (its method returns a {@code TokenStream}). */
    final boolean streaming;

    /** When it was last active (an event, an add or a read for it): the staleness clock. */
    long lastActivity;

    /**
     * Settled as stale: off every thread and unpinned, but still known (a tombstone), so a late
     * guardrail event or outcome is handled as its own. Active again, it is no longer stale.
     */
    boolean stale;

    /**
     * Its question, when its turns were decided without an outcome ({@link #due}): marked failed on
     * a guess. Any event carrying its id revives it (the mark comes off); a late success too.
     */
    final List<MemoryMessage> decided = new ArrayList<>();

    /** Bumped by every revival: a decision prepared before it no longer applies. */
    long generation;

    /** When it was decided, on the staleness clock: the tombstone's age counts from here. */
    long decidedAt;

    /**
     * Turns added on its thread after it went stale or was decided: attributed by thread alone, so
     * doubtful. Held from extraction until an event carrying its id revives it (they are then its
     * own) or it is finally forgotten (they are then released as ordinary turns).
     */
    final List<MemoryMessage> doubtful = new ArrayList<>();

    /**
     * Its turns not yet eligible for extraction (owner decision, round 5): its question and the
     * turns it added, until its outcome or a guardrail's success for that turn.
     */
    final List<MemoryMessage> pending = new ArrayList<>();

    /** Other threads it was put on: a streaming guardrail's callback thread ({@link #adopt}). */
    final List<Thread> adopted = new ArrayList<>();

    final List<String> rewrites = new ArrayList<>();
    final List<MemoryMessage> added = new ArrayList<>();
    boolean refused;
    MemoryMessage turn;

    /** The view this invocation last read of its conversation. */
    ChatView.View lastView;

    /** The view this invocation cleared, whose objects added back are kept; null when none. */
    ChatView.View cleared;

    final Set<ChatMessage> readded = Collections.newSetFromMap(new IdentityHashMap<>());

    /** Turns of an earlier clear of this invocation that were not added back. */
    final List<MemoryMessage> toHide = new ArrayList<>();

    /**
     * Answers an output guardrail of this invocation rejected: hidden at its outcome, and shown to
     * its own reads until then, as LangChain4j expects (its reprompt and its removal read them).
     */
    final List<MemoryMessage> rejected = new ArrayList<>();

    Entry(
        UUID id,
        MemoryScope scope,
        String question,
        boolean onThread,
        Thread thread,
        boolean streaming) {
      this.id = id;
      this.scope = scope;
      this.question = question;
      this.onThread = onThread;
      this.thread = thread;
      this.streaming = streaming;
    }

    /** The question as an input guardrail left it: its last rewrite, else the question. */
    String text() {
      return rewrites.isEmpty() ? question : rewrites.getLast();
    }
  }

  /**
   * The invocation on its outcome: what was recorded of it, or nothing if it was not tracked.
   * {@code added} is every other turn it added (answers, tool requests and results), in order.
   */
  record Settled(
      boolean known,
      MemoryScope scope,
      String text,
      boolean refused,
      boolean onThread,
      MemoryMessage turn,
      List<MemoryMessage> added,
      List<MemoryMessage> hide,
      List<MemoryMessage> decided,
      UUID invocationId) {
    static Settled unknown() {
      return new Settled(
          false, null, null, false, false, null, List.of(), List.of(), List.of(), null);
    }

    /** Whether its turns were decided without an outcome before this outcome came. */
    boolean wasDecided() {
      return !decided.isEmpty();
    }

    boolean claimed() {
      return turn != null;
    }
  }

  /** Each thread's running invocations, innermost last. Guarded by {@code this}. */
  private final Map<Thread, ArrayDeque<Entry>> stacks = new HashMap<>();

  /** Every tracked invocation, oldest first. Guarded by {@code this}. */
  private final LinkedHashMap<UUID, Entry> tracked = new LinkedHashMap<>();

  private final AtomicLong forgotten = new AtomicLong();
  private final AtomicLong stale = new AtomicLong();

  /**
   * How long an invocation may be silent (no event, add or read for it) before it is settled as
   * stale: taken off every thread and unpinned, its identity kept. A stream started with {@code
   * ignoreErrors()} below LangChain4j 1.23.0 reports no failure to any listener, so its outcome may
   * never come.
   */
  static final java.time.Duration STALE_AFTER = java.time.Duration.ofMinutes(30);

  /** How long a stale invocation's tombstone is kept before it is forgotten. */
  static final java.time.Duration TOMBSTONE_AFTER = java.time.Duration.ofHours(2);

  /** The staleness clock, in nanoseconds; replaced by tests that age invocations. */
  private java.util.function.LongSupplier ticker = System::nanoTime;

  synchronized void ticker(java.util.function.LongSupplier ticker) {
    this.ticker = java.util.Objects.requireNonNull(ticker, "ticker");
  }

  private void touch(Entry entry) {
    entry.lastActivity = ticker.getAsLong();
    entry.stale = false;
  }

  private final AtomicLong unattributed = new AtomicLong();
  private final AtomicLong unattributedTurns = new AtomicLong();

  /**
   * An invocation started on this conversation, asking {@code question}; {@code onThread} false for
   * one known to add its question off this thread, which is then not pushed.
   */
  synchronized void started(MemoryScope scope, UUID id, String question, boolean onThread) {
    started(scope, id, question, onThread, false);
  }

  /**
   * As {@link #started(MemoryScope, UUID, String, boolean)}, for a streaming invocation when {@code
   * streaming}. Invocations running longer than {@link #STALE_AFTER} without an outcome are settled
   * as stale first, and counted ({@link #stale()}).
   */
  synchronized void started(
      MemoryScope scope, UUID id, String question, boolean onThread, boolean streaming) {
    var entry = new Entry(id, scope, question, onThread, Thread.currentThread(), streaming);
    touch(entry);
    tracked.put(id, entry);
    var oldest = tracked.values().iterator();
    while (tracked.size() > LIMIT) {
      var gone = oldest.next();
      oldest.remove();
      unstack(gone);
      forgotten.incrementAndGet();
      // Forgotten all the same: its question is marked failed if undecided, and a clear it was
      // taken
      // for takes effect, at the next sweep.
      evicted.add(gone);
    }
    if (onThread) {
      stacks.computeIfAbsent(entry.thread, t -> new ArrayDeque<>()).addLast(entry);
    }
  }

  /** An input guardrail rewrote the invocation's question to {@code text}. */
  synchronized void rewrote(UUID id, String text) {
    var entry = tracked.get(id);
    if (entry != null && text != null) {
      touch(entry);
      entry.rewrites.add(text);
    }
  }

  /** An input guardrail refused the invocation's question. */
  synchronized void refused(UUID id) {
    var entry = tracked.get(id);
    if (entry != null) {
      touch(entry);
      entry.refused = true;
    }
  }

  /**
   * The memory stored a user message as {@code turn}: it is the question of the innermost
   * invocation on this thread, when that invocation is on this conversation and has none yet.
   * Answers that invocation; empty when there is none, which is counted.
   */
  synchronized Optional<UUID> claimQuestion(MemoryScope scope, MemoryMessage turn) {
    var top = top(scope);
    if (top != null && top.turn != null && doubtful(top)) {
      top.doubtful.add(turn); // held, not its own, unless an event with its id revives it
      return Optional.empty();
    }
    if (top != null && top.turn == null) {
      top.turn = turn;
      top.pending.add(turn);
      return Optional.of(top.id);
    }
    unattributed.incrementAndGet();
    return Optional.empty();
  }

  /**
   * The innermost invocation on this thread when it is on {@code scope}, touched; else null. A
   * stale invocation is never put back on a thread by the thread's activity (the thread may be a
   * pooled one serving the application now): only an event carrying its id makes it live again.
   */
  private Entry top(MemoryScope scope) {
    var stack = stacks.get(Thread.currentThread());
    if (stack == null || stack.isEmpty()) {
      return null;
    }
    var top = stack.peekLast();
    return top.scope.equals(scope) ? top : null;
  }

  /** Stale or decided: what its thread adds now is doubtful, not its own. */
  private static boolean doubtful(Entry entry) {
    return entry.stale || !entry.decided.isEmpty();
  }

  /** Whether the invocation is stale or decided (a guess that it is gone). */
  synchronized boolean isDoubtful(Entry entry) {
    return doubtful(entry);
  }

  /**
   * The memory stored another turn (an answer, a tool request or result): it is the innermost
   * claimed invocation's on this thread; else no invocation's, which is counted.
   */
  synchronized void attribute(MemoryScope scope, MemoryMessage turn) {
    var owner = owner(scope);
    if (owner == null) {
      unattributedTurns.incrementAndGet();
    } else if (doubtful(owner)) {
      owner.doubtful.add(turn); // held, not its own, unless an event with its id revives it
    } else {
      owner.added.add(turn);
      owner.pending.add(turn);
    }
  }

  /**
   * The innermost invocation on this thread, when it is on this conversation and has claimed its
   * question; else none. Nothing is inferred: a turn added on a thread with no invocation on it is
   * no invocation's.
   */
  private Entry owner(MemoryScope scope) {
    var top = top(scope);
    return top != null && top.turn != null ? top : null;
  }

  /**
   * The question of the innermost invocation on this thread, on this conversation, when it has
   * claimed one: the window the model is given must hold it and everything added after it.
   */
  synchronized Optional<MemoryMessage> currentQuestion(MemoryScope scope) {
    var top = top(scope);
    return top == null ? Optional.empty() : Optional.ofNullable(top.turn);
  }

  /**
   * The invocation issued its model request: if it is still on this thread without a question, its
   * service did not add one here, and it leaves the thread.
   */
  synchronized void requestIssued(UUID id) {
    var entry = tracked.get(id);
    if (entry != null) {
      touch(entry);
      if (entry.turn == null || entry.streaming) {
        leaveCallerThread(entry);
      }
    }
  }

  /**
   * The invocation read its conversation to build its model request: a streaming one, which has
   * claimed its question, leaves its caller's thread (its answer and guardrails run on the model's
   * callback thread), so that thread's later calls are never taken for it.
   */
  synchronized void readForRequest(Entry entry) {
    if (entry.streaming && entry.turn != null && Thread.currentThread() == entry.thread) {
      leaveCallerThread(entry);
    }
  }

  private void leaveCallerThread(Entry entry) {
    var stack = stacks.get(entry.thread);
    if (stack != null) {
      stack.remove(entry);
      if (stack.isEmpty()) {
        stacks.remove(entry.thread);
      }
    }
  }

  /**
   * An event of invocation {@code id} is being handled on this thread, which does not hold it: a
   * streaming invocation's output guardrail runs on the model's callback thread, and removes a
   * rejected answer there ({@code clear()} and re-adds), synchronously within the guardrail's event
   * dispatch. The invocation is put on this thread until its outcome, so that clear is its own.
   */
  synchronized void adopt(UUID id) {
    var entry = tracked.get(id);
    if (entry == null) {
      return;
    }
    touch(entry);
    var here = Thread.currentThread();
    var stack = stacks.computeIfAbsent(here, t -> new ArrayDeque<>());
    if (!stack.contains(entry)) {
      stack.addLast(entry);
      entry.adopted.add(here);
    }
  }

  /** The invocation ended: forgets it, takes it off its thread, and answers what was recorded. */
  synchronized Settled settle(UUID id) {
    var entry = tracked.remove(id);
    if (entry == null) {
      return Settled.unknown();
    }
    unstack(entry);
    var settled =
        new Settled(
            true,
            entry.scope,
            entry.text(),
            entry.refused,
            entry.onThread,
            entry.turn,
            withDoubtful(entry),
            hiddenAtOutcome(entry),
            List.copyOf(entry.decided),
            entry.id);
    settling.add(settled);
    return settled;
  }

  /** Outcomes remain held until their marks and clears have been persisted. */
  private final List<Settled> settling = new ArrayList<>();

  synchronized void finished(Settled outcome) {
    settling.remove(outcome);
  }

  /** Its added turns, and the doubtful ones: an outcome by its id makes those its own too. */
  private static List<MemoryMessage> withDoubtful(Entry entry) {
    var all = new ArrayList<>(entry.added);
    all.addAll(entry.doubtful);
    return List.copyOf(all);
  }

  /**
   * An event carrying the invocation's id arrived (request issued, guardrail executed): it is
   * alive. A decided one is revived: answers its question, whose failed mark the caller takes off;
   * its doubtful turns are its own again, held until its outcome. Answers null otherwise.
   */
  synchronized MemoryMessage revive(UUID id) {
    var entry = tracked.get(id);
    if (entry == null) {
      return null;
    }
    touch(entry);
    entry.generation++;
    entry.added.addAll(entry.doubtful);
    entry.pending.addAll(entry.doubtful);
    entry.doubtful.clear();
    if (entry.decided.isEmpty()) {
      return null;
    }
    entry.decided.clear();
    revived.incrementAndGet();
    return entry.turn;
  }

  /** A decided invocation's success undid its decision: counted as revived, on every line. */
  void countRevived() {
    revived.incrementAndGet();
  }

  private final AtomicLong revived = new AtomicLong();

  /** How many decided invocations an event carrying their id revived. */
  long revived() {
    return revived.get();
  }

  /**
   * The invocations whose turns are due to be decided without an outcome: silent longer than {@link
   * #STALE_AFTER}, or, when {@code expiring} answers true for their conversation, about to lose
   * their session. Each is settled as stale (off its threads, unpinned, still known) and answered
   * with its question and the turns it added, which the caller marks failed and hides. Tombstones
   * older than {@link #TOMBSTONE_AFTER} are forgotten. Runs whatever else is happening: no other
   * invocation needs to start.
   */
  synchronized Due due(java.util.function.Predicate<MemoryScope> expiring) {
    var now = ticker.getAsLong();
    var candidates = new ArrayList<Candidate>();
    var finals = new ArrayList<Final>();
    finals.addAll(queued);
    queued.clear();
    for (var gone : evicted) {
      finals.add(
          finalizing(
              new Final(gone.scope, undecided(gone) ? gone.turn : null, hiddenAtOutcome(gone))));
    }
    evicted.clear();
    for (var it = tracked.values().iterator(); it.hasNext(); ) {
      var entry = it.next();
      var silent = now - entry.lastActivity;
      // Decided first, forgotten two hours after the decision: a tombstone is never forgotten
      // undecided, whatever the gap since the last sweep. Forgotten is final: its held and doubtful
      // turns are released as ordinary turns, and a clear it was taken for takes effect.
      if (!entry.decided.isEmpty() && now - entry.decidedAt > TOMBSTONE_AFTER.toNanos()) {
        it.remove();
        unstack(entry);
        forgotten.incrementAndGet();
        finals.add(finalizing(new Final(entry.scope, null, hiddenAtOutcome(entry))));
        continue;
      }
      if (!entry.stale && silent > STALE_AFTER.toNanos()) {
        settleStale(entry);
      }
      if (undecided(entry) && (silent > STALE_AFTER.toNanos() || expiring.test(entry.scope))) {
        candidates.add(new Candidate(entry.id, entry.scope, entry.turn, entry.generation));
      }
    }
    return new Due(List.copyOf(candidates), List.copyOf(finals));
  }

  /**
   * Whether the candidate is still due, unchanged since {@link #due}: tracked, undecided, and not
   * revived since. Called under the conversation's session lock, before its question is marked.
   */
  synchronized boolean stillDue(Candidate candidate) {
    var entry = tracked.get(candidate.id());
    return entry != null && undecided(entry) && entry.generation == candidate.generation();
  }

  /**
   * The candidate's question has been marked failed: it is decided now. Weak evidence, the least
   * done, and reversible: its turns stay held until an event with its id revives it or it is
   * forgotten; its own view, should it be alive after all, is unchanged. Answers whether it was.
   */
  synchronized boolean decide(Candidate candidate) {
    if (!stillDue(candidate)) {
      return false;
    }
    var entry = tracked.get(candidate.id());
    entry.decided.add(entry.turn);
    entry.decidedAt = ticker.getAsLong();
    return true;
  }

  /**
   * An undecided invocation whose question is due to be marked failed: as prepared by {@link #due}.
   */
  record Candidate(UUID id, MemoryScope scope, MemoryMessage question, long generation) {}

  /**
   * A forgotten invocation, for good: its question to mark failed if it was never decided (null
   * otherwise), and the turns a clear it was taken for hides.
   */
  record Final(MemoryScope scope, MemoryMessage question, List<MemoryMessage> hide) {}

  /** What one sweep is to do. */
  record Due(List<Candidate> candidates, List<Final> finals) {}

  /** Entries the tracking bound dropped, still to be finalized by the next sweep. */
  private final List<Entry> evicted = new ArrayList<>();

  /**
   * Every forgotten invocation handed to a sweep and not yet persisted: from the moment {@link
   * #due} takes it out of tracking until {@link #finished}, its question and the turns its clear
   * hides stay held from extraction, so no pass in between can offer them.
   */
  private final List<Final> finalizing = new ArrayList<>();

  /** Finals a sweep could not persist, handed to the next sweep (still in {@link #finalizing}). */
  private final List<Final> queued = new ArrayList<>();

  private Final finalizing(Final last) {
    finalizing.add(last);
    return last;
  }

  /**
   * {@code last} is persisted: its question marked and its clear hidden. Its turns are released.
   */
  synchronized void finished(Final last) {
    finalizing.remove(last);
  }

  /**
   * Applying {@code last} failed (a store failure): it is retried by the next sweep, and until then
   * its question and the turns it hides stay held from extraction, never released unmarked.
   */
  synchronized void retry(Final last) {
    queued.add(last);
  }

  /** Part of {@code last} was persisted; {@code rest} is what remains, held and retried. */
  synchronized void retry(Final last, Final rest) {
    finalizing.remove(last);
    finalizing.add(rest);
    queued.add(rest);
  }

  private static boolean undecided(Entry entry) {
    return entry.turn != null && entry.decided.isEmpty();
  }

  /**
   * Settled as stale: unpinned, and taken off the threads it was put on for a guardrail event. A
   * synchronous invocation stays on its own thread (its thread is inside it until it returns), so
   * its own reads and adds stay its own if it is alive after all.
   */
  private void settleStale(Entry entry) {
    entry.stale = true;
    stale.incrementAndGet();
    for (var thread : entry.adopted) {
      var stack = stacks.get(thread);
      if (stack != null) {
        stack.remove(entry);
        if (stack.isEmpty()) {
          stacks.remove(thread);
        }
      }
    }
    entry.adopted.clear();
  }

  /**
   * Whether an invocation on the provider has claimed its question and is neither settled nor
   * forgotten: its provider must stay reachable, to decide it and release its turns.
   */
  synchronized boolean hasUndecided() {
    if (!evicted.isEmpty() || !finalizing.isEmpty() || !settling.isEmpty()) {
      return true;
    }
    for (var entry : tracked.values()) {
      if (entry.turn != null) {
        return true;
      }
    }
    return false;
  }

  /** The scopes of the tracked invocations not yet decided, for the expiry check. */
  synchronized java.util.Set<MemoryScope> undecidedScopes() {
    var scopes = new java.util.HashSet<MemoryScope>();
    for (var entry : tracked.values()) {
      if (undecided(entry)) {
        scopes.add(entry.scope);
      }
    }
    return scopes;
  }

  /** The staleness clock now, in nanoseconds. */
  synchronized long now() {
    return ticker.getAsLong();
  }

  // --- Views and clears within an invocation --------------------------------------

  /** The innermost invocation on this thread when it is on {@code scope}; else null. */
  synchronized Entry innermost(MemoryScope scope) {
    return top(scope);
  }

  /** The invocation read {@code view}. */
  synchronized void viewed(Entry entry, ChatView.View view) {
    entry.lastView = view;
  }

  /** The view the invocation last read, or null. */
  synchronized ChatView.View lastView(Entry entry) {
    return entry.lastView;
  }

  /**
   * The invocation cleared the view it last read: records it, stores nothing. Answers false when it
   * has read none, which the caller treats as a clear with no invocation.
   */
  synchronized boolean openClear(Entry entry) {
    if (entry.lastView == null) {
      return false;
    }
    if (entry.cleared != null) {
      entry.toHide.addAll(notReadded(entry));
    }
    entry.cleared = entry.lastView;
    entry.readded.clear();
    return true;
  }

  /** An object of the cleared view was added back: kept. Answers whether it was one. */
  synchronized boolean readd(Entry entry, ChatMessage message) {
    if (entry.cleared != null && entry.cleared.holds(message)) {
      entry.readded.add(message);
      return true;
    }
    return false;
  }

  /**
   * A copy of an object of the cleared view (equal, not the same) was added back, as a wrapper that
   * copies messages does: answers the object it copies, counted as added back; null when it copies
   * none. Equality is used only here, inside the invocation's own clear and re-add.
   */
  synchronized ChatMessage readdCopy(Entry entry, ChatMessage copy) {
    if (entry.cleared == null) {
      return null;
    }
    for (var message : entry.cleared.messages) {
      if (!entry.readded.contains(message) && message.equals(copy)) {
        entry.readded.add(message);
        return message;
      }
    }
    return null;
  }

  /** What is hidden at the invocation's outcome: what its clears took out, and rejected answers. */
  private static List<MemoryMessage> hiddenAtOutcome(Entry entry) {
    var hide = new ArrayList<>(entry.toHide);
    hide.addAll(notReadded(entry));
    for (var turn : entry.rejected) {
      if (hide.stream().noneMatch(turn::isSameTurnAs)) {
        hide.add(turn);
      }
    }
    return List.copyOf(hide);
  }

  /** The turns the invocation's clears took out of its view so far, hidden at its outcome. */
  synchronized List<MemoryMessage> pendingHide(Entry entry) {
    var hide = new ArrayList<>(entry.toHide);
    hide.addAll(notReadded(entry));
    return List.copyOf(hide);
  }

  private static List<MemoryMessage> notReadded(Entry entry) {
    if (entry.cleared == null) {
      return List.of();
    }
    var out = new ArrayList<MemoryMessage>();
    for (var message : entry.cleared.messages) {
      var turn = entry.cleared.turns.get(message);
      if (turn != null
          && turn.role() != MemoryMessage.Role.SYSTEM
          && !entry.readded.contains(message)) {
        out.add(turn);
      }
    }
    return out;
  }

  /** The conversation of a tracked invocation, or null. */
  synchronized MemoryScope scopeOf(UUID id) {
    var entry = tracked.get(id);
    return entry == null ? null : entry.scope;
  }

  /**
   * Runs {@code body} with {@code entry} on this thread, when it is given and still tracked: an
   * asynchronous chat-memory call made from within the invocation runs on the provider's executor.
   */
  void runAs(Entry entry, Runnable body) {
    var pushed = false;
    if (entry != null) {
      synchronized (this) {
        if (tracked.containsValue(entry)) {
          var stack = stacks.computeIfAbsent(Thread.currentThread(), t -> new ArrayDeque<>());
          if (!stack.contains(entry)) {
            stack.addLast(entry);
            pushed = true;
          }
        }
      }
    }
    try {
      body.run();
    } finally {
      if (pushed) {
        synchronized (this) {
          var stack = stacks.get(Thread.currentThread());
          if (stack != null) {
            stack.remove(entry);
            if (stack.isEmpty()) {
              stacks.remove(Thread.currentThread());
            }
          }
        }
      }
    }
  }

  /** Whether the invocation's turns were decided without an outcome and {@code turn} is one. */
  synchronized boolean isDecided(Entry entry, MemoryMessage turn) {
    return entry.decided.stream().anyMatch(turn::isSameTurnAs);
  }

  /** Whether an output guardrail of the invocation rejected the answer stored as {@code turn}. */
  synchronized boolean isRejected(Entry entry, MemoryMessage turn) {
    return entry.rejected.stream().anyMatch(turn::isSameTurnAs);
  }

  /**
   * Whether the invocation added, on its thread, an answer with these words: when the rejected
   * answer's own object was never stored, a wrapper copied it on its way to the memory.
   */
  synchronized boolean addedAnswerWithText(UUID id, String text) {
    var entry = tracked.get(id);
    return entry != null
        && entry.added.stream()
            .anyMatch(
                turn -> turn.role() == MemoryMessage.Role.ASSISTANT && turn.content().equals(text));
  }

  /** How many invocations were settled as stale, with no outcome after {@link #STALE_AFTER}. */
  long stale() {
    return stale.get();
  }

  /** An output guardrail of the invocation rejected the answer stored as {@code turn}. */
  synchronized void rejected(UUID id, MemoryMessage turn) {
    var entry = tracked.get(id);
    if (entry != null && entry.rejected.stream().noneMatch(turn::isSameTurnAs)) {
      touch(entry);
      entry.rejected.add(turn);
      // Found by identity, it is this invocation's answer, wherever it was added.
      if (entry.added.stream().noneMatch(turn::isSameTurnAs)) {
        entry.added.add(turn);
      }
    }
  }

  /** The conversations of the claimed invocations tracked: where this provider may hold turns. */
  synchronized java.util.Set<MemoryScope> scopesInUse() {
    var scopes = new java.util.HashSet<MemoryScope>();
    for (var entry : tracked.values()) {
      if (entry.turn != null) {
        scopes.add(entry.scope);
      }
    }
    for (var entry : evicted) {
      scopes.add(entry.scope);
    }
    for (var last : finalizing) {
      scopes.add(last.scope());
    }
    settling.forEach(outcome -> scopes.add(outcome.scope()));
    return scopes;
  }

  /** Whether this provider may hold turns of {@code scope}: one of {@link #scopesInUse}. */
  synchronized boolean tracks(MemoryScope scope) {
    for (var entry : tracked.values()) {
      if (entry.turn != null && entry.scope.equals(scope)) {
        return true;
      }
    }
    for (var entry : evicted) {
      if (entry.scope.equals(scope)) {
        return true;
      }
    }
    for (var last : finalizing) {
      if (last.scope().equals(scope)) {
        return true;
      }
    }
    return settling.stream().anyMatch(outcome -> outcome.scope().equals(scope));
  }

  /** Whether a live (not stale) invocation on {@code scope} runs: its views are then pinned. */
  synchronized boolean hasRunning(MemoryScope scope) {
    for (var entry : tracked.values()) {
      if (entry.scope.equals(scope) && !entry.stale) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code turn} is the question, or a turn added, of an invocation that has no outcome yet
   * and whose guardrails have not accepted that turn: it is not offered to extraction.
   */
  synchronized boolean isPending(MemoryScope scope, MemoryMessage turn) {
    for (var entry : tracked.values()) {
      if (holds(entry, scope, turn)) {
        return true;
      }
    }
    for (var outcome : settling) {
      if (outcome.scope().equals(scope)
          && ((outcome.turn() != null && turn.isSameTurnAs(outcome.turn()))
              || outcome.added().stream().anyMatch(turn::isSameTurnAs)
              || outcome.hide().stream().anyMatch(turn::isSameTurnAs))) {
        return true;
      }
    }
    // Forgotten, but not yet finalized (or its finalizing failed): still held.
    for (var entry : evicted) {
      if (holds(entry, scope, turn)) {
        return true;
      }
    }
    for (var last : finalizing) {
      if (last.scope().equals(scope)
          && ((last.question() != null && turn.isSameTurnAs(last.question()))
              || last.hide().stream().anyMatch(turn::isSameTurnAs))) {
        return true;
      }
    }
    return false;
  }

  private boolean holds(Entry entry, MemoryScope scope, MemoryMessage turn) {
    return entry.scope.equals(scope)
        && (entry.pending.stream().anyMatch(turn::isSameTurnAs)
            || entry.doubtful.stream().anyMatch(turn::isSameTurnAs)
            // What a clear took out is never extractable, whether it is applied yet or not.
            || notReadded(entry).stream().anyMatch(turn::isSameTurnAs)
            || entry.toHide.stream().anyMatch(turn::isSameTurnAs));
  }

  /** An output guardrail of the invocation accepted the answer stored as {@code turn}. */
  synchronized void accepted(UUID id, MemoryMessage turn) {
    var entry = tracked.get(id);
    if (entry != null) {
      touch(entry);
      entry.pending.removeIf(turn::isSameTurnAs);
    }
  }

  private void unstack(Entry entry) {
    var threads = new ArrayList<Thread>(entry.adopted);
    threads.add(entry.thread);
    for (var thread : threads) {
      var stack = stacks.get(thread);
      if (stack != null) {
        stack.remove(entry);
        if (stack.isEmpty()) {
          stacks.remove(thread);
        }
      }
    }
  }

  /** What this thread's stack holds, raw, for tests of what is left on a thread. */
  synchronized List<UUID> onThisThread() {
    var stack = stacks.get(Thread.currentThread());
    return stack == null ? List.of() : stack.stream().map(entry -> entry.id).toList();
  }

  /** How many invocations the bound forgot while tracked. */
  long forgotten() {
    return forgotten.get();
  }

  /** How many user messages were added with no invocation on the thread to own them. */
  long unattributed() {
    return unattributed.get();
  }

  /** How many other turns were added with no invocation to own them. */
  long unattributedTurns() {
    return unattributedTurns.get();
  }
}
