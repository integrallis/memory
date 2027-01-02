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
package com.integrallis.memory.core;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Sessions of working memory, and the promotion boundary into long-term memory.
 *
 * <p>Promotion routes every staged memory through {@link MemoryStore#admit admission} rather than
 * writing directly. The reference system promoted by blind store, so a staged duplicate landed
 * twice and a staged contradiction silently coexisted with the memory it contradicted; here a
 * promoted memory meets the same dedup and contradiction discipline as any other write, and the
 * result reports what actually happened to each one.
 *
 * <p>Sessions expire from inactivity, and this class owns the expiry rather than the document
 * store's TTL (#294). A store TTL hides the entry the moment it lapses, so its staged memories —
 * candidates extracted but never promoted — vanished with no journal line, no event and no count,
 * and "never extracted" could not be told from "extracted, then expired". Sessions are therefore
 * written without a store TTL; an expired session is found on read, or by {@link #expireIdle} for
 * one nobody reads again, and is removed through one chokepoint that journals each staged memory
 * {@code RETIRED}, tells the listener and counts it. A clear and a save that replaces the staging
 * area pass through the same chokepoint, so no path drops a staged memory unobserved; promotion
 * empties it without, because admission journals each candidate itself.
 *
 * <p><b>Concurrent writers (#305).</b> Every read-modify-write of a session (append, stage,
 * promote, {@link #replaceMessages}, {@link #update}, {@link #save}, a delete, a move, compaction,
 * extraction and expiry) runs through one helper, {@link #serialized}, which holds a lock striped
 * by session key for the read and the write together. Two writers on one session therefore apply
 * one after the other, and neither erases what the other added. The private write and remove paths
 * refuse to run without that lock, so a new method cannot skip it. Listener calls are held back
 * until the calling thread holds no session lock, so a listener (dreaming's turn trigger, which
 * reads other sessions) never runs inside one. Summarization and extraction call a model outside
 * the lock and commit under it only what is still current.
 *
 * <p>Each session call also holds its segment's read lock, and {@link #exclusive} its write lock,
 * so a segment erasure never runs between two of a promotion's admissions from one of the segment's
 * sessions.
 *
 * <p>The locks are in-process. They serialize every thread of one JVM using one instance over a
 * store, which is how the server, the facade and the CLI open it; they do not serialize two
 * processes writing one file store, nor two instances over one store in one process. The embedded
 * CLI's store lock (#199) is what keeps a second process out of a file store.
 */
public final class WorkingMemorySessions {

  /** Distinguishes session keys from memory-record keys sharing a document store. */
  private static final String KEY_KIND = "wm";

  private static final char SEP = (char) 0x1F;

  /**
   * Present once a store's sessions have been re-saved without a store TTL. Outside the session key
   * space ({@code "wm" + SEP}), so no session listing or sweep sees it.
   */
  private static final String MIGRATION_MARKER = "wm-migration" + SEP + "no-store-ttl";

  /**
   * Prefix of the records that say how a removed session ended ({@link #recordSettled}). Outside
   * the session key space, like the migration marker.
   */
  private static final String SETTLED_KIND = "wm-settled";

  /**
   * Kind of a session's attachment entries (#349): large values kept out of the session's own
   * document, keyed by session and content hash, deleted with the session.
   */
  private static final String ATTACHMENT_KIND = "wm-attachment-epoch";

  /** Legacy attachments are raw caller text, never an internal epoch header. */
  private static final String LEGACY_ATTACHMENT_KIND = "wm-attachment";

  /**
   * Kind of an attachment linked to the turns it was put for ({@link #putAttachment(MemoryScope,
   * String, String)}, #460): its value names those turns ahead of the content, so a selected
   * erasure deletes it once no turn the session still holds links it.
   */
  private static final String LINKED_ATTACHMENT_KIND = "wm-attachment-turns";

  /**
   * How a selected-record (author) erasure treats each kind of document this class writes (#460).
   * Every {@code *_KIND} and {@code *_MARKER} constant above must be listed:
   * SelectedErasureCoverageTest fails for one that is not, so a new kind of session state cannot be
   * added without deciding what author erasure does with it. {@link #requireSelectedErasureSupport}
   * refuses, before anything is mutated, a partition holding any document of a {@code REFUSED}
   * kind.
   */
  enum SelectedErasureCoverage {
    /** Rewritten by the selection: the author's turns, their summaries and staged derivatives. */
    SELECTED,
    /** Holds no caller content. */
    NO_CONTENT,
    /** Holds caller content with no provenance naming its author: refused before mutation. */
    REFUSED
  }

  static final Map<String, SelectedErasureCoverage> SELECTED_ERASURE_COVERAGE =
      Map.of(
          KEY_KIND, SelectedErasureCoverage.SELECTED,
          MIGRATION_MARKER, SelectedErasureCoverage.NO_CONTENT,
          SETTLED_KIND, SelectedErasureCoverage.SELECTED,
          ATTACHMENT_KIND, SelectedErasureCoverage.REFUSED,
          LEGACY_ATTACHMENT_KIND, SelectedErasureCoverage.REFUSED,
          LINKED_ATTACHMENT_KIND, SelectedErasureCoverage.SELECTED);

  /** How many locks the sessions share; two sessions on one stripe wait for each other. */
  private static final int STRIPES = 64;

  private final DocumentStore documents;
  private final MemoryStore longTerm;
  private final WorkingMemoryListener listener;

  private final ReentrantLock[] stripes = new ReentrantLock[STRIPES];

  /**
   * Segment locks, striped by segment key: every session call holds its segment's read lock, and
   * {@link #exclusive} its write lock.
   */
  private final ReentrantReadWriteLock[] segmentLocks = new ReentrantReadWriteLock[STRIPES];

  /** Listener calls made under a session lock, run once the thread holds none. */
  private final ThreadLocal<ArrayDeque<Runnable>> heldBack =
      ThreadLocal.withInitial(ArrayDeque::new);

  /** How deeply the calling thread is nested in {@link #serialized}. */
  private final ThreadLocal<int[]> depth = ThreadLocal.withInitial(() -> new int[1]);

  private final AtomicLong sessionsExpired = new AtomicLong();
  private final AtomicLong stagedExpired = new AtomicLong();
  private final AtomicLong stagedCleared = new AtomicLong();
  private final AtomicLong stagedOverwritten = new AtomicLong();
  private final int storeTtlSessionsResaved;
  private final AtomicLong stagedFailed = new AtomicLong();
  private final AtomicLong stagedAbandoned = new AtomicLong();
  private final AtomicLong stagedUnverified = new AtomicLong();
  private final AtomicLong stagedErased = new AtomicLong();
  private final AtomicLong stagedFailedTurn = new AtomicLong();
  private final AtomicLong stagedHiddenTurn = new AtomicLong();
  private final AtomicLong stagedForgottenTurn = new AtomicLong();

  /**
   * Prefixes of session-data keys that hold something about one turn, followed by its turn id
   * (#349): removed with the turn when compaction folds it, so a mark never outlives its turn.
   */
  private final List<ExtractionGate> extractionGates =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * A gate extraction asks of every unconsumed turn (#349): {@link #beforePass} once per pass, then
   * {@link #eligible} per turn; a turn it answers false for is not offered and stays unconsumed.
   */
  @FunctionalInterface
  public interface ExtractionGate {

    /** Called once before a pass over {@code session}'s turns asks {@link #eligible}. */
    default void beforePass(MemoryScope session) {}

    /** Whether {@code turn} of {@code session} may be offered to extraction now. */
    boolean eligible(MemoryScope session, MemoryMessage turn);
  }

  private final java.util.Set<String> turnDataPrefixes =
      new java.util.concurrent.CopyOnWriteArraySet<>(List.of(WorkingMemory.HIDDEN_PREFIX));

  /** Session-data keys a component declared structural ({@link #registerSessionData}). */
  private final Map<String, java.util.function.Predicate<String>> structuralKeys =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Turn data an adapter registered as naming tool-call ids ({@link #registerToolCallIds}). */
  private final Map<String, java.util.function.Function<String, java.util.Set<String>>>
      toolCallIds = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * What working memory has dropped without promoting since this instance started (#294).
   *
   * @param sessionsExpired sessions removed for inactivity, staged memories or not
   * @param stagedExpired staged memories dropped with an expired session
   * @param stagedCleared staged memories dropped with a session deleted while live
   * @param stagedOverwritten staged memories dropped by a save that replaced the staging area
   * @param stagedFailed staged memories dropped by a task scope that failed (#292)
   * @param stagedAbandoned staged memories dropped by a task scope closed without an outcome
   * @param stagedUnverified staged memories dropped by a successful task scope the outcome gate
   *     refused to promote
   * @param stagedErased staged memories dropped by a segment erasure (#300)
   * @param stagedFailedTurn staged memories dropped because they were extracted from a turn whose
   *     model call then failed (#296)
   * @param stagedHiddenTurn staged memories dropped because they were extracted from a turn a
   *     framework then hid (#349)
   */
  public record Discards(
      long sessionsExpired,
      long stagedExpired,
      long stagedCleared,
      long stagedOverwritten,
      long stagedFailed,
      long stagedAbandoned,
      long stagedUnverified,
      long stagedErased,
      long stagedFailedTurn,
      long stagedHiddenTurn,
      long stagedForgottenTurn) {}

  /**
   * What one {@link #expireIdle} pass removed.
   *
   * @param sessions expired sessions removed
   * @param staged staged memories they held, each journalled
   */
  public record Sweep(int sessions, int staged) {}

  public WorkingMemorySessions(DocumentStore documents, MemoryStore longTerm) {
    this(documents, longTerm, WorkingMemoryListener.NONE);
  }

  /**
   * Called with each session that leaves: cleared, expired, erased, or ended with a task (#349).
   */
  private final List<java.util.function.Consumer<MemoryScope>> sessionGone =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * Registers {@code onGone}, called with each session that leaves working memory: deleted (a
   * clear, or a task scope that ended), expired, or erased with its segment (#349). An adapter that
   * keeps anything derived from a session (a framework's view of its messages) drops it here, so
   * erased text does not outlive the session. A failure in {@code onGone} is logged, not thrown.
   */
  public void onSessionGone(java.util.function.Consumer<MemoryScope> onGone) {
    sessionGone.add(Objects.requireNonNull(onGone, "onGone"));
  }

  /**
   * Rewrites the text of a turn, or of a staged memory, before it is stored (#463): the facade
   * installs secret redaction here, so a secret pasted into a conversation is replaced by a typed
   * placeholder before the transcript holds it. {@link #redact} answers the rewritten text and how
   * many secrets it replaced; {@link #counted} is told how many were replaced in text actually
   * written, once per turn: a turn a framework sends again in its next window is matched, not
   * counted again.
   */
  public interface TurnRedactor {
    /** Leaves every text as it is. */
    TurnRedactor NONE =
        new TurnRedactor() {
          @Override
          public Redacted redact(String text) {
            return new Redacted(text, 0);
          }

          @Override
          public void counted(int secrets) {}
        };

    /** A text as it will be stored, and how many secrets were replaced in it. */
    record Redacted(String text, int secrets) {}

    /** {@code text} with each secret replaced; idempotent, so stored text redacts to itself. */
    Redacted redact(String text);

    /**
     * A metadata or session-data value under {@code key}, as it will be stored: by default {@link
     * #redact}; an implementation leaves keys that name records by id, or that only the engine
     * writes, as they are (review of #591, round 2).
     */
    default Redacted redactValue(String key, String value) {
      return redact(value);
    }

    /** {@code secrets} were replaced in text that was written. */
    void counted(int secrets);
  }

  private volatile TurnRedactor turnRedactor = TurnRedactor.NONE;

  /**
   * Installs the rewrite every turn and staged memory passes before it is stored (#463). Every
   * public method that takes a turn or a staged memory applies it: the ones that write it, and the
   * ones that find a stored turn by its words (so a turn named by its unredacted words still finds
   * its stored, redacted copy). {@code SessionTurnRedactionConformanceTest} holds the list.
   */
  public void turnRedactor(TurnRedactor redactor) {
    this.turnRedactor = Objects.requireNonNull(redactor, "redactor");
  }

  /** A turn as it will be stored, its secrets counted. */
  private MemoryMessage written(MemoryMessage message) {
    var redacted = turnRedactor.redact(message.content());
    if (redacted.secrets() == 0) {
      return message;
    }
    turnRedactor.counted(redacted.secrets());
    return withContent(message, redacted.text());
  }

  /** A turn as it would be stored, to find its stored copy; nothing is counted. */
  private MemoryMessage matched(MemoryMessage message) {
    var redacted = turnRedactor.redact(message.content());
    return redacted.secrets() == 0 ? message : withContent(message, redacted.text());
  }

  /**
   * A window's turns as they would be stored, each with the secrets replaced in it, into {@code
   * found}: counted by {@link #saveWindow} for the turns the save actually adds.
   */
  private List<MemoryMessage> windowed(
      List<MemoryMessage> messages,
      Map<MemoryMessage, Integer> found,
      Map<MemoryMessage, MemoryMessage> given) {
    var out = new ArrayList<MemoryMessage>(messages.size());
    for (var message : messages) {
      var redacted = turnRedactor.redact(message.content());
      if (redacted.secrets() == 0) {
        out.add(message);
      } else {
        var stored = withContent(message, redacted.text());
        found.put(stored, redacted.secrets());
        given.put(stored, message);
        out.add(stored);
      }
    }
    return out;
  }

  /** {@code authorship}, asked about the message the caller passed in, not its redacted copy. */
  private static java.util.function.Function<MemoryMessage, Map<String, String>> asGiven(
      java.util.function.Function<MemoryMessage, Map<String, String>> authorship,
      Map<MemoryMessage, MemoryMessage> given) {
    Objects.requireNonNull(authorship, "authorship");
    return message -> authorship.apply(given.getOrDefault(message, message));
  }

  /**
   * A staged memory as it will be stored, its secrets counted: its text and every metadata value
   * (review of #591), since topics, entities and the rest are stored and read back too.
   */
  private MemoryRecord written(MemoryRecord record) {
    var secrets = 0;
    var out = record;
    var redacted = turnRedactor.redact(record.content());
    if (redacted.secrets() > 0) {
      out = out.withContent(redacted.text());
      secrets += redacted.secrets();
    }
    for (var entry : record.metadata().entrySet()) {
      var value = turnRedactor.redactValue(entry.getKey(), entry.getValue());
      if (value.secrets() > 0) {
        out = out.withMetadata(entry.getKey(), value.text());
        secrets += value.secrets();
      }
    }
    if (secrets > 0) {
      turnRedactor.counted(secrets);
    }
    return out;
  }

  /**
   * A whole session as {@link #save} stores it (review of #591): its turns, its summary, its data
   * values and its staged memories, each redacted and counted.
   */
  private WorkingMemory written(WorkingMemory memory) {
    var out = memory.withMessages(memory.messages().stream().map(this::written).toList());
    if (memory.summary().isPresent()) {
      var summary = turnRedactor.redact(memory.summary().get());
      if (summary.secrets() > 0) {
        turnRedactor.counted(summary.secrets());
        out = out.withSummary(summary.text());
      }
    }
    for (var entry : memory.data().entrySet()) {
      var value = turnRedactor.redactValue(entry.getKey(), entry.getValue());
      if (value.secrets() > 0) {
        turnRedactor.counted(value.secrets());
        out = out.withData(entry.getKey(), value.text());
      }
    }
    var staged = memory.staged().stream().map(this::written).toList();
    if (!staged.equals(memory.staged())) {
      out =
          new WorkingMemory(
              out.scope(),
              out.messages(),
              out.summary(),
              staged,
              out.data(),
              out.maxTokens(),
              out.ttl(),
              out.createdAt(),
              out.lastAccessedAt());
    }
    return out;
  }

  private static MemoryMessage withContent(MemoryMessage message, String content) {
    return new MemoryMessage(
        message.role(),
        content,
        message.createdAt(),
        message.persistedAt(),
        message.failed(),
        message.id());
  }

  /** With an observer on the working-memory boundary — the seam curation pipelines listen at. */
  public WorkingMemorySessions(
      DocumentStore documents, MemoryStore longTerm, WorkingMemoryListener listener) {
    this.documents = Objects.requireNonNull(documents, "documents");
    this.longTerm = Objects.requireNonNull(longTerm, "longTerm");
    this.listener = Objects.requireNonNull(listener, "listener");
    for (var i = 0; i < STRIPES; i++) {
      stripes[i] = new ReentrantLock();
      segmentLocks[i] = new ReentrantReadWriteLock();
    }
    this.storeTtlSessionsResaved = migrateStoreTtls();
  }

  /**
   * Runs {@code body} holding {@code session}'s lock: the one helper every read-modify-write of a
   * session goes through (#305). Calls on the same session from other threads wait; the lock is
   * reentrant, so the methods of this class can be called inside {@code body}. Listener calls made
   * inside are held back until the outermost call returns.
   *
   * <p>A caller uses it to make several calls one step, so that no other writer sees or changes the
   * session between them: a task scope's settle promotes and removes its session this way, so a
   * note arriving concurrently is either part of the commit or refused because the task is gone.
   */
  public <T> T serialized(MemoryScope session, Supplier<T> body) {
    return serialized(List.of(session), body);
  }

  /**
   * As {@link #serialized(MemoryScope, Supplier)}, holding every named session's lock. The locks
   * are taken in one global order, so two such calls never deadlock.
   *
   * @throws IllegalStateException when the calling thread already holds a session lock that comes
   *     after one this call needs: acquiring it would invert the order and could deadlock
   */
  public <T> T serialized(Collection<MemoryScope> sessions, Supplier<T> body) {
    Objects.requireNonNull(body, "body");
    var keys = sessions.stream().map(WorkingMemorySessions::keyOf).toList();
    return locked(keys, true, body).orElseThrow().value();
  }

  /** What a body answered, which may be null; absent from {@link #locked} when it did not run. */
  private record Ran<T>(T value) {}

  /**
   * The helper itself. With {@code wait} false it takes no lock it would have to wait for, and
   * answers empty instead of running {@code body}; {@link #get} uses that so a read never blocks.
   */
  private <T> Optional<Ran<T>> locked(List<String> keys, boolean wait, Supplier<T> body) {
    var segmentsNeeded =
        keys.stream()
            .map(WorkingMemorySessions::segmentOfKey)
            .map(WorkingMemorySessions::stripeIndexOf)
            .distinct()
            .sorted(Comparator.naturalOrder())
            .toList();
    var sessionsNeeded =
        keys.stream()
            .map(WorkingMemorySessions::stripeIndexOf)
            .distinct()
            .sorted(Comparator.naturalOrder())
            .toList();
    var acquired = new ArrayList<Lock>(segmentsNeeded.size() + sessionsNeeded.size());
    try {
      // Segments first, then sessions, each in stripe order: the one global order (#305).
      for (var index : segmentsNeeded) {
        var segment = segmentLocks[index];
        if (segment.isWriteLockedByCurrentThread() || segment.getReadHoldCount() > 0) {
          continue;
        }
        if (!wait) {
          if (!segment.readLock().tryLock()) {
            return Optional.empty();
          }
        } else {
          requireOrder(index, "segment stripe");
          segment.readLock().lock();
        }
        acquired.add(segment.readLock());
      }
      var highestHeld = highestSessionStripeHeld();
      for (var index : sessionsNeeded) {
        var lock = stripes[index];
        if (lock.isHeldByCurrentThread()) {
          continue;
        }
        if (!wait) {
          if (!lock.tryLock()) {
            return Optional.empty();
          }
        } else if (index < highestHeld) {
          throw new IllegalStateException(
              "session lock order: this thread holds stripe "
                  + highestHeld
                  + " and asked for stripe "
                  + index
                  + "; name every session in one serialized call instead");
        } else {
          lock.lock();
        }
        acquired.add(lock);
      }
      return Optional.of(new Ran<>(run(body)));
    } finally {
      release(acquired);
    }
  }

  /**
   * Whether this thread holds {@code segment}'s exclusion: what a caller checks before taking a
   * lock that must come first in the order (#317: the erasure purge lock).
   */
  public boolean holdsExclusive(MemoryScope segment) {
    Objects.requireNonNull(segment, "segment");
    return segmentLocks[stripeIndexOf(segment.segmentKey())].isWriteLockedByCurrentThread();
  }

  /**
   * Runs {@code body} with every session of {@code segment} excluded (#305): no read-modify-write
   * of any of its sessions runs meanwhile, and one already running finishes first. A segment
   * erasure runs this way, so a promotion admitting the segment's staged memories cannot land some
   * of them before the erasure and the rest after it. Session methods may be called inside {@code
   * body}.
   *
   * @throws IllegalStateException when the calling thread already holds a session lock, or the lock
   *     of a segment that comes after this one: acquiring it would invert the order
   */
  public <T> T exclusive(MemoryScope segment, Supplier<T> body) {
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(body, "body");
    var index = stripeIndexOf(segment.segmentKey());
    var lock = segmentLocks[index];
    var acquired = new ArrayList<Lock>(1);
    try {
      if (!lock.isWriteLockedByCurrentThread()) {
        if (lock.getReadHoldCount() > 0) {
          throw new IllegalStateException(
              "session lock order: this thread is inside a session call on this segment and cannot"
                  + " exclude it");
        }
        requireOrder(index, "segment stripe");
        lock.writeLock().lock();
        acquired.add(lock.writeLock());
      }
      return run(body);
    } finally {
      release(acquired);
    }
  }

  /** Runs {@code body} one level deeper in the helper, so listener calls inside are held back. */
  private <T> T run(Supplier<T> body) {
    var nesting = depth.get();
    nesting[0]++;
    try {
      return body.get();
    } finally {
      nesting[0]--;
    }
  }

  private void release(List<Lock> acquired) {
    for (var i = acquired.size() - 1; i >= 0; i--) {
      acquired.get(i).unlock();
    }
    if (depth.get()[0] == 0) {
      releaseHeldBack();
    }
  }

  /**
   * Refuses a new segment lock that would invert the order: one taken while holding any session
   * lock, or after a segment lock that comes later.
   */
  private void requireOrder(int segmentIndex, String what) {
    var heldSession = highestSessionStripeHeld();
    if (heldSession >= 0) {
      throw new IllegalStateException(
          "session lock order: this thread holds session stripe "
              + heldSession
              + " and asked for "
              + what
              + " "
              + segmentIndex
              + "; name every session in one serialized call instead");
    }
    for (var i = STRIPES - 1; i > segmentIndex; i--) {
      if (segmentLocks[i].isWriteLockedByCurrentThread()
          || segmentLocks[i].getReadHoldCount() > 0) {
        throw new IllegalStateException(
            "session lock order: this thread holds segment stripe "
                + i
                + " and asked for "
                + what
                + " "
                + segmentIndex
                + "; name every session in one serialized call instead");
      }
    }
  }

  private int highestSessionStripeHeld() {
    for (var i = STRIPES - 1; i >= 0; i--) {
      if (stripes[i].isHeldByCurrentThread()) {
        return i;
      }
    }
    return -1;
  }

  /** The segment key inside a session key: {@code "wm" SEP tenant SEP scopeId SEP sessionId}. */
  private static String segmentOfKey(String key) {
    var first = key.indexOf(SEP);
    var second = key.indexOf(SEP, first + 1);
    var third = key.indexOf(SEP, second + 1);
    return key.substring(first + 1, third);
  }

  /** Runs a listener call now, or once the calling thread leaves its outermost session lock. */
  private void announce(Runnable call) {
    if (depth.get()[0] > 0) {
      heldBack.get().add(call);
    } else {
      call.run();
    }
  }

  /** Runs the held-back listener calls, all of them; the first failure is rethrown after. */
  private void releaseHeldBack() {
    var queue = heldBack.get();
    RuntimeException first = null;
    while (!queue.isEmpty()) {
      try {
        queue.poll().run();
      } catch (RuntimeException e) {
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }

  private static int stripeIndexOf(String key) {
    return Math.floorMod(key.hashCode(), STRIPES);
  }

  /** Refuses a session write made without the session's lock: see {@link #serialized}. */
  private void requireLocked(String key) {
    if (!stripes[stripeIndexOf(key)].isHeldByCurrentThread()) {
      throw new IllegalStateException(
          "a session write outside serialized(): every read-modify-write takes the session lock");
    }
  }

  /**
   * Appends one conversation turn to the session, creating the session if absent, and notifies the
   * boundary listener. One of the two write paths for conversational turns, with {@link
   * #replaceMessages} for a framework that saves its whole window; both announce each new turn.
   * Callers who assemble and {@link #save} a session directly bypass observation on purpose (bulk
   * import, replication).
   *
   * <p>Records {@code writerTrust}, the trust the turn's writer's source earns, against the turn
   * when it is below {@link com.integrallis.memory.api.provenance.Trust#REPORTED} ({@link
   * #TURN_TRUST_PREFIX}, #651 review): what extraction stages from the turn carries it, so a
   * promotion by someone else does not release it. A level at or above REPORTED records nothing.
   */
  public WorkingMemory append(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust) {
    return append(session, given, now, writerTrust, Map.of());
  }

  /**
   * Appends one turn as {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust)} does, recording {@code authorship} (the keys of
   * {@link com.integrallis.memory.api.provenance.Authorship}: who the turn is attributed to and who
   * wrote it) against it ({@link #TURN_AUTHOR_PREFIX}, #460). Promotion copies them onto the
   * memories it admits from the turn, so a thread's speaker survives into long-term memory. Empty
   * records nothing.
   */
  public WorkingMemory append(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      Map<String, String> authorship) {
    return append(session, given, now, writerTrust, authorship, null);
  }

  /**
   * As {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust, Map)}, recording that the appended assistant turn
   * answers the user turn {@code answers} names ({@link #REPLY_TO_PREFIX}, #460): how an adapter
   * that captured the question links the answer to it. {@code answers} null records no link.
   *
   * @throws IllegalArgumentException when {@code answers} is given for a turn that is not an
   *     assistant's, or names no user turn of the session
   */
  public WorkingMemory append(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      Map<String, String> authorship,
      String answers) {
    return append(session, given, now, writerTrust, authorship, answers, Map.of());
  }

  /**
   * As {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust, Map, String)}, keeping {@code turnData} with the
   * appended turn in the same step (#871): each key is a prefix registered with {@link
   * #registerTurnData}, and its value is stored under that prefix followed by the turn's id.
   *
   * @throws IllegalArgumentException when a key is not a registered turn-data prefix
   */
  public WorkingMemory append(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      Map<String, String> authorship,
      String answers,
      Map<String, String> turnData) {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(writerTrust, "writerTrust");
    Objects.requireNonNull(authorship, "authorship");
    Objects.requireNonNull(turnData, "turnData");
    for (var prefix : turnData.keySet()) {
      if (!turnDataPrefixes.contains(prefix)) {
        throw new IllegalArgumentException(prefix + " is not a registered turn-data prefix");
      }
    }
    var message = written(Objects.requireNonNull(given, "message"));
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElseGet(() -> WorkingMemory.create(session, now));
          var appended = current.append(message).touched(now);
          var turn = appended.messages().getLast();
          var updated = withTurnTrust(appended, List.of(turn), writerTrust);
          var authors = new HashMap<String, String>();
          for (var entry : authorship.entrySet()) {
            authors.put(turnAuthorKey(entry.getKey(), turn.turnId()), entry.getValue());
          }
          if (answers != null) {
            var asked =
                current.messages().stream()
                    .anyMatch(
                        held ->
                            held.turnId().equals(answers)
                                && held.role() == MemoryMessage.Role.USER);
            if (turn.role() != MemoryMessage.Role.ASSISTANT || !asked) {
              throw new IllegalArgumentException(
                  "only an assistant turn can answer, and only a user turn of this session");
            }
            authors.put(REPLY_TO_PREFIX + turn.turnId(), answers);
          }
          if (!turnData.isEmpty()) {
            var data = new java.util.LinkedHashMap<>(updated.data());
            turnData.forEach((prefix, value) -> data.put(prefix + turn.turnId(), value));
            updated = withData(updated, data);
          }
          updated = writeAuthored(updated, authors);
          announce(() -> listener.messageAppended(session, message));
          return updated;
        });
  }

  /** Whether {@code key} is an engine-owned per-turn key: an authorship stamp or a reply link. */
  private static boolean isEngineTurnKey(String key) {
    return key.startsWith(TURN_AUTHOR_PREFIX) || key.startsWith(REPLY_TO_PREFIX);
  }

  /** The turn an engine-owned per-turn key ({@link #isEngineTurnKey}) is recorded for. */
  private static String engineKeyTurnId(String key) {
    if (key.startsWith(REPLY_TO_PREFIX)) return key.substring(REPLY_TO_PREFIX.length());
    var rest = key.substring(TURN_AUTHOR_PREFIX.length());
    var dot = rest.indexOf('.');
    return dot < 0 ? "" : rest.substring(dot + 1);
  }

  /** The session data key {@code key}, an authorship key, is recorded under for turn {@code id}. */
  private static String turnAuthorKey(String key, String turnId) {
    return TURN_AUTHOR_PREFIX + key + "." + turnId;
  }

  /**
   * The authorship recorded against {@code turnIds} ({@link #TURN_AUTHOR_PREFIX}): present when
   * every one of them has the same, non-empty record, so a memory extracted from several turns of
   * different speakers is attributed to none of them.
   */
  private static java.util.Optional<Map<String, String>> turnAuthorship(
      Map<String, String> data, List<String> turnIds) {
    Map<String, String> agreed = null;
    for (var turnId : turnIds) {
      var stamp = new java.util.TreeMap<String, String>();
      for (var key : com.integrallis.memory.api.provenance.Authorship.KEYS) {
        var value = data.get(turnAuthorKey(key, turnId));
        if (value != null) {
          stamp.put(key, value);
        }
      }
      if (stamp.isEmpty() || (agreed != null && !agreed.equals(stamp))) {
        return java.util.Optional.empty();
      }
      agreed = stamp;
    }
    return java.util.Optional.ofNullable(agreed);
  }

  /**
   * Appends one turn as {@link #append} does, and answers with the turn as stored: its time is
   * moved just past the session's latest turn when it would not otherwise be later (#349). So every
   * turn a caller appends this way has a time no other turn in the session has, and the stored turn
   * names exactly one turn for {@link #markTurnFailed}, whatever its words: two turns with the same
   * words appended in one instant are still two.
   */
  public MemoryMessage appendTurn(MemoryScope session, MemoryMessage message, Instant now) {
    return appendTurn(session, message, now, (stored, memory) -> memory.data());
  }

  /**
   * {@link #appendTurn(MemoryScope, MemoryMessage, Instant)}, setting the session's data in the
   * same step to what {@code data} answers for the stored turn and the session as it was (#349): a
   * framework adapter keeps there what it needs to rebuild the message faithfully, keyed by the
   * stored turn.
   */
  public MemoryMessage appendTurn(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      java.util.function.BiFunction<MemoryMessage, WorkingMemory, Map<String, String>> data) {
    return appendTurn(
        session, given, now, data, com.integrallis.memory.api.provenance.Trust.REPORTED, Map.of());
  }

  /**
   * {@link #appendTurn(MemoryScope, MemoryMessage, Instant, java.util.function.BiFunction)},
   * recording {@code writerTrust} against the stored turn as {@link #append(MemoryScope,
   * MemoryMessage, Instant, com.integrallis.memory.api.provenance.Trust)} does (#658): the path a
   * framework adapter whose writer's source is held appends through. What {@code data} answers
   * cannot drop or raise it ({@link #TURN_TRUST_PREFIX}). Records {@code authorship} (authorship
   * keys, #460) against the stored turn as {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust, Map)} does; empty records nothing.
   */
  public MemoryMessage appendTurn(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      java.util.function.BiFunction<MemoryMessage, WorkingMemory, Map<String, String>> data,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      Map<String, String> authorship) {
    Objects.requireNonNull(session, "session");
    var message = written(Objects.requireNonNull(given, "message"));
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(writerTrust, "writerTrust");
    Objects.requireNonNull(authorship, "authorship");
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElseGet(() -> WorkingMemory.create(session, now));
          var latest = message.createdAt();
          for (var turn : current.messages()) {
            if (!turn.createdAt().isBefore(latest)) {
              latest = turn.createdAt().plusNanos(1);
            }
          }
          var stored =
              latest.equals(message.createdAt())
                  ? message
                  : new MemoryMessage(
                      message.role(),
                      message.content(),
                      latest,
                      message.persistedAt(),
                      message.isFailed());
          var appended = current.append(stored);
          var withId = appended.messages().getLast();
          var nextData = Objects.requireNonNull(data.apply(withId, current), "data");
          var next =
              withTurnTrust(withData(appended, nextData), List.of(withId), writerTrust)
                  .touched(now);
          if (authorship.isEmpty()) {
            write(next);
          } else {
            var authors = new HashMap<String, String>();
            authorship.forEach(
                (key, value) -> authors.put(turnAuthorKey(key, withId.turnId()), value));
            writeAuthored(next, authors);
          }
          announce(() -> listener.messageAppended(session, withId));
          return withId;
        });
  }

  /**
   * {@code memory} with {@code writerTrust} recorded against each of {@code turns} ({@link
   * #TURN_TRUST_PREFIX}) when it is below {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED}; {@code memory} itself otherwise (#651
   * review, #658).
   */
  private static WorkingMemory withTurnTrust(
      WorkingMemory memory,
      java.util.Collection<MemoryMessage> turns,
      com.integrallis.memory.api.provenance.Trust writerTrust) {
    if (turns.isEmpty()
        || writerTrust.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) >= 0) {
      return memory;
    }
    var data = new HashMap<>(memory.data());
    for (var turn : turns) {
      data.put(TURN_TRUST_PREFIX + turn.turnId(), writerTrust.declared());
    }
    return withData(memory, data);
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

  /**
   * Sets the session's system message (#349): an unfailed system turn with the same words already
   * first leaves the session as it is; otherwise every unfailed system turn is removed and this one
   * is put first. A framework's chat memory replaces its system message the same way, keeping one;
   * this keeps it first, where model APIs expect it.
   *
   * <p>Records {@code writerTrust} against the new system turn as {@link #append(MemoryScope,
   * MemoryMessage, Instant, com.integrallis.memory.api.provenance.Trust)} does (#658).
   *
   * @return whether the session changed
   */
  public boolean setSystemMessage(
      MemoryScope session,
      MemoryMessage given,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust) {
    Objects.requireNonNull(writerTrust, "writerTrust");
    var system = written(Objects.requireNonNull(given, "system"));
    if (system.role() != MemoryMessage.Role.SYSTEM) {
      throw new IllegalArgumentException("not a system message: " + system.role());
    }
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElseGet(() -> WorkingMemory.create(session, now));
          var turns = current.messages();
          if (!turns.isEmpty()
              && turns.getFirst().role() == MemoryMessage.Role.SYSTEM
              && !turns.getFirst().isFailed()
              && turns.getFirst().content().equals(system.content())
              && turns.stream()
                      .filter(t -> t.role() == MemoryMessage.Role.SYSTEM && !t.isFailed())
                      .count()
                  == 1) {
            return false;
          }
          var next = new ArrayList<MemoryMessage>(turns.size() + 1);
          next.add(system);
          var replaced = new ArrayList<MemoryMessage>();
          for (var turn : turns) {
            if (turn.role() != MemoryMessage.Role.SYSTEM || turn.isFailed()) {
              next.add(turn);
            } else {
              replaced.add(turn);
            }
          }
          // The replaced system turns are retired: their ids are never given again (#349).
          var updated = current.retiring(replaced).withMessages(next).touched(now);
          write(withTurnTrust(updated, List.of(updated.messages().getFirst()), writerTrust));
          announce(() -> listener.messageAppended(session, system));
          return true;
        });
  }

  private final java.util.concurrent.ConcurrentHashMap<Class<?>, Object> extensions =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * State a framework adapter keeps with this instance (#349), one per {@code type}: it lives
   * exactly as long as this instance, so an adapter's state that refers back to it never keeps a
   * discarded instance (and its stores) reachable.
   *
   * <p>{@code create} runs outside any lock, so it may itself call this method; two callers racing
   * may both run it, and the one that loses is discarded. So {@code create} must be free of side
   * effects: an adapter registers callbacks after it has the instance this method answers, once. A
   * {@code create} that throws leaves nothing behind.
   */
  public <T> T extension(Class<T> type, java.util.function.Supplier<? extends T> create) {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(create, "create");
    var existing = extensions.get(type);
    if (existing != null) {
      return type.cast(existing);
    }
    T created = Objects.requireNonNull(create.get(), "created");
    var winner = extensions.putIfAbsent(type, created);
    return winner == null ? created : type.cast(winner);
  }

  /**
   * Registers {@code key} as session data that holds no content when {@code structural} accepts its
   * value (#460): an identifier, a state name, a list of ids. Author erasure treats such a key as
   * naming no one's words, and still refuses a value {@code structural} does not accept, since
   * nothing then shows it holds no one's words. A key registered twice keeps the first rule.
   */
  public void registerSessionData(String key, java.util.function.Predicate<String> structural) {
    structuralKeys.putIfAbsent(
        Objects.requireNonNull(key, "key"), Objects.requireNonNull(structural, "structural"));
  }

  /** Whether {@code key} is registered structural data and {@code value} is one it accepts. */
  private boolean isStructural(String key, String value) {
    var rule = structuralKeys.get(key);
    return rule != null && value != null && rule.test(value);
  }

  /**
   * Registers turn data under {@code prefix} (followed by the turn's id, as {@link
   * #registerTurnData}) as naming tool-call ids (#460): {@code callIds} answers, for the value kept
   * about an assistant turn, the ids of the tool calls it made, and for a tool turn, the ids of the
   * calls it answers. Author erasure binds each tool result to the call that opened it, so a reply
   * takes exactly its own tool results however invocations interleave. A tool turn with no id named
   * is bound to nothing, and a reply near one is refused rather than guessed.
   */
  public void registerToolCallIds(
      String prefix, java.util.function.Function<String, java.util.Set<String>> callIds) {
    toolCallIds.putIfAbsent(
        Objects.requireNonNull(prefix, "prefix"), Objects.requireNonNull(callIds, "callIds"));
  }

  /** The tool-call ids {@code turn}'s registered data names; empty when none can be read. */
  private java.util.Set<String> callIdsOf(MemoryMessage turn, Map<String, String> data) {
    var out = new java.util.HashSet<String>();
    toolCallIds.forEach(
        (prefix, decode) -> {
          var value = data.get(prefix + turn.turnId());
          if (value == null) return;
          try {
            for (var id : decode.apply(value)) if (id != null && !id.isBlank()) out.add(id);
          } catch (RuntimeException malformed) {
            // Unreadable: bound to nothing, so a reply near it refuses.
          }
        });
    return out;
  }

  /**
   * Registers {@code prefix} as a session-data key prefix that holds something about one turn,
   * followed by its turn id (#349): compaction removes such a key with the turn it folds. Working
   * memory's own hidden mark is registered already.
   */
  public void registerTurnData(String prefix) {
    turnDataPrefixes.add(Objects.requireNonNull(prefix, "prefix"));
  }

  /**
   * Adds a gate extraction asks of every unconsumed turn (#349): a turn it answers false for is not
   * offered, and stays unconsumed for a later pass. A framework adapter holds back the turns of an
   * invocation still running, whose answer a guardrail may yet reject.
   */
  public void addExtractionGate(ExtractionGate gate) {
    extractionGates.add(Objects.requireNonNull(gate, "gate"));
  }

  /**
   * Hides these turns (#349), under the session's lock: each, found by {@link
   * MemoryMessage#isSameTurnAs}, is marked {@link WorkingMemory#HIDDEN_PREFIX} and from then on is
   * left out of {@link WorkingMemory#contextMessages()} and of extraction, as a failed turn is, and
   * stays in the transcript for erasure and audit. A system turn is never hidden.
   *
   * <p>With {@code withdraw}, the turns' content must never become memory (an answer an output
   * guardrail rejected): like {@link #markTurnFailed}, if an extraction pass consumed one of them,
   * nothing that pass extracted survives: every memory it staged is dropped through the #294
   * discard step as {@link Discard#HIDDEN_TURN}, and the pass's other turns are marked unconsumed
   * again. Without it (a chat memory cleared), what was already staged from the turns stays: it was
   * extracted from conversation that happened.
   *
   * @return how many turns were newly hidden
   */
  public int hideTurns(
      MemoryScope session, Collection<MemoryMessage> given, boolean withdraw, Instant now) {
    var turns = Objects.requireNonNull(given, "turns").stream().map(this::matched).toList();
    if (turns.isEmpty()) {
      return 0;
    }
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          if (current == null) {
            return 0;
          }
          var data = new java.util.LinkedHashMap<>(current.data());
          var hidden = new ArrayList<MemoryMessage>();
          for (var stored : current.messages()) {
            if (stored.role() != MemoryMessage.Role.SYSTEM
                && turns.stream().anyMatch(stored::isSameTurnAs)
                && data.put(WorkingMemory.hiddenKey(stored), "1") == null) {
              hidden.add(stored);
            }
          }
          if (hidden.isEmpty()) {
            return 0;
          }
          var dropped = new ArrayList<MemoryRecord>();
          var pass = new java.util.HashSet<String>();
          for (var record : current.staged()) {
            var from = extractedFrom(record);
            if (withdraw
                && hidden.stream().anyMatch(turn -> turn.isPersisted() && names(from, turn))) {
              dropped.add(record);
              pass.addAll(from);
            }
          }
          var messages = new ArrayList<MemoryMessage>(current.messages().size());
          for (var message : current.messages()) {
            var reoffer =
                message.isPersisted()
                    && names(pass, message)
                    && hidden.stream().noneMatch(message::isSameTurnAs);
            messages.add(
                reoffer
                    ? new MemoryMessage(
                        message.role(),
                        message.content(),
                        message.createdAt(),
                        Optional.empty(),
                        message.isFailed(),
                        message.id())
                    : message);
          }
          var ids = new java.util.HashSet<String>();
          dropped.forEach(record -> ids.add(record.id()));
          var updated = withData(current.withMessages(messages), data);
          if (!ids.isEmpty()) {
            updated = updated.withoutStaged(ids);
          }
          write(updated.touched(now));
          discard(
              session, Discard.HIDDEN_TURN, dropped, "extracted from a turn that was hidden", now);
          return hidden.size();
        });
  }

  /**
   * Takes the failed mark off a turn (#349): a framework adapter that marked an unanswered question
   * failed because its invocation went silent, and then saw the invocation succeed after all.
   * Answers whether a failed copy of the turn was found.
   */
  public boolean unmarkTurnFailed(MemoryScope session, MemoryMessage given, Instant now) {
    var turn = matched(Objects.requireNonNull(given, "turn"));
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          if (current == null) {
            return false;
          }
          var messages = new ArrayList<>(current.messages());
          for (var i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i);
            if (message.isFailed() && message.isSameTurnAs(turn)) {
              messages.set(
                  i,
                  new MemoryMessage(
                      message.role(),
                      message.content(),
                      message.createdAt(),
                      message.persistedAt(),
                      false,
                      message.id()));
              write(current.withMessages(messages).touched(now));
              return true;
            }
          }
          return false;
        });
  }

  /**
   * Shows a hidden turn again (#349): its mark is removed, and it is offered to extraction if
   * extraction had not consumed it. Answers whether it was hidden.
   */
  public boolean showTurn(MemoryScope session, MemoryMessage given, Instant now) {
    var turn = matched(Objects.requireNonNull(given, "turn"));
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          if (current == null) {
            return false;
          }
          for (var stored : current.messages()) {
            if (stored.isSameTurnAs(turn) && current.isHidden(stored)) {
              var data = new java.util.LinkedHashMap<>(current.data());
              data.remove(WorkingMemory.hiddenKey(stored));
              write(withData(current, data).touched(now));
              return true;
            }
          }
          return false;
        });
  }

  /** The id {@link #putAttachment} gives {@code content}: its SHA-256, in hex. */
  public static String attachmentId(String content) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /**
   * Metadata key on a staged memory naming the turns its extraction pass was offered (#296), as
   * {@link #turnKey} digests separated by commas. A turn marked failed after extraction consumed it
   * uses it to find what was extracted from it. It is removed before promotion, so it never reaches
   * long-term memory.
   */
  public static final String EXTRACTED_FROM = "wm.extractedFrom";

  /**
   * Metadata key on a staged memory naming who said what it was extracted from (#269): the role of
   * its source turns ({@code user}, {@code assistant}, {@code tool}) when they share one, otherwise
   * {@code unknown}. Removed before promotion; with extraction attribution on, promotion records it
   * as {@code assertedBy}, and with it off the promoted memory carries nothing new. Only extraction
   * stamps it: {@link #stage} refuses it, and a whole-session {@link #save} or {@link #update} may
   * only hand back a staged memory carrying it exactly as the stored session holds it.
   */
  public static final String EXTRACTED_SPEAKER = "wm.extractedSpeaker";

  /**
   * Prefix of the engine's record, on a staged memory, of who staged it (#460): {@code
   * wm.stagedBy.<authorship key>} for each {@link com.integrallis.memory.api.provenance.Authorship}
   * key of the principal that wrote it ({@link #stage(MemoryScope, MemoryRecord, Instant, Map)}). A
   * caller cannot state it; promotion turns it into the memory's authorship and removes it.
   */
  public static final String STAGED_BY_PREFIX = "wm.stagedBy.";

  /**
   * Prefix of the engine's record, on a settlement ({@link #recordSettled}), of who settled it
   * (#460), one key per {@link com.integrallis.memory.api.provenance.Authorship} key.
   */
  static final String SETTLED_BY_PREFIX = "wm.settledBy.";

  /**
   * The request ids of the selected erasures of its settler the partition's ledger held when a
   * settlement was written (#460), each base64url-encoded, comma-separated: an erasure of that
   * author the ledger holds and this set does not name came later, and hides and deletes it. A set,
   * not a position, so no ledger order (wall clock, ties broken by request id) can misplace it.
   */
  static final String SETTLED_PRIOR_KEY = "wm.settledPriorErasures";

  /**
   * Metadata a promoted memory carries naming the session turns it was extracted from, by the ids
   * the session gave them. Only the engine stamps it ({@code EngineProvenance}); dreaming dates a
   * fact at these turns.
   */
  public static final String SOURCE_TURNS = "wm.sourceTurns";

  /**
   * Metadata a promoted memory carries naming the turns of other sessions, or other incarnations,
   * that restated it (#72, owner decision 2026-12-08), as encoded {@link TurnRef}s separated by
   * commas. Kept apart from {@link #SOURCE_TURNS}, whose bare turn ids a caller may choose (a
   * framework adapter passes its event ids through), so a bare id is never read as a reference.
   * Only the engine stamps it ({@code EngineProvenance}), and no caller is shown it: it names
   * another session and its incarnation.
   */
  public static final String SOURCE_TURN_REFS = "wm.sourceTurnRefs";

  /**
   * Engine provenance (#460) on a memory promoted from a session that its writer wrote and no turn
   * derived ({@code "true"}): a task's note. Author erasure selects it by its author, with no
   * source turns to follow.
   */
  public static final String AUTHORED_NOTE = "wm.authoredNote";

  /**
   * A session turn of another session or incarnation than the one a memory was promoted from, as
   * {@link #SOURCE_TURN_REFS} names it (#72).
   *
   * <p>Encoded as its three parts, each base64url without padding, joined by {@code .}: neither
   * {@code .} nor {@code ,} can occur inside a part, whatever the ids hold.
   */
  public record TurnRef(String sessionId, String incarnation, String turnId) {

    public TurnRef {
      Objects.requireNonNull(sessionId, "sessionId");
      Objects.requireNonNull(incarnation, "incarnation");
      Objects.requireNonNull(turnId, "turnId");
    }

    /** The reference as it is written into {@link #SOURCE_TURN_REFS}. */
    public String encode() {
      return part(sessionId) + "." + part(incarnation) + "." + part(turnId);
    }

    /**
     * The references a {@link #SOURCE_TURN_REFS} value holds, in order; an entry that does not
     * decode is skipped, never thrown: what reads this runs over every record of a segment.
     */
    public static List<TurnRef> decodeAll(String value) {
      if (value == null || value.isBlank()) {
        return List.of();
      }
      var out = new ArrayList<TurnRef>();
      for (var entry : value.split(",")) {
        var parts = entry.strip().split("\\.", -1);
        if (parts.length != 3) {
          continue;
        }
        try {
          out.add(new TurnRef(unpart(parts[0]), unpart(parts[1]), unpart(parts[2])));
        } catch (IllegalArgumentException malformed) {
          // Not an encoding this engine wrote; it names no turn.
        }
      }
      return List.copyOf(out);
    }

    private static String part(String value) {
      return java.util.Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String unpart(String value) {
      return new String(
          java.util.Base64.getUrlDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  /**
   * Metadata a promoted memory carries naming the incarnation of the session it was promoted from
   * ({@link #INCARNATION_KEY}), beside {@link #SOURCE_TURNS} (#278, #512 review). A turn id is a
   * time and the session key names no agent, so a session id cleared and opened again, by the same
   * agent or another, gives its turns the ids an earlier incarnation's turns had; forgetting a turn
   * reaches only what this incarnation promoted. Only the engine stamps it ({@code
   * EngineProvenance}).
   */
  public static final String SOURCE_SESSION = "wm.sourceSession";

  /**
   * Session data: this incarnation of the session, a random id the engine gives a session when it
   * is first written and keeps until it is cleared, expires or is erased (#278). A caller's save
   * cannot set or change it.
   */
  public static final String INCARNATION_KEY = "wm.incarnation";

  /**
   * Session data key prefix, followed by a turn id: the trust the turn's writer's source earns,
   * when it is below {@link com.integrallis.memory.api.provenance.Trust#REPORTED} (#651 review).
   * Written when the turn is appended ({@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust)}), so what extraction stages from the turn is held
   * as its author was, whoever promotes it later.
   */
  public static final String TURN_TRUST_PREFIX = "wm.turnTrust.";

  /**
   * Session data key prefix, followed by an authorship key ({@link
   * com.integrallis.memory.api.provenance.Authorship#KEYS}), a dot and a turn id: who the turn is
   * attributed to and who wrote it (#460), recorded when a principal appends it ({@link
   * #append(MemoryScope, MemoryMessage, Instant, com.integrallis.memory.api.provenance.Trust,
   * Map)}). Only that append writes it, and a later write never changes it: a caller's save, or the
   * data a framework adapter answers, cannot attribute a turn to someone else.
   */
  public static final String TURN_AUTHOR_PREFIX = "wm.turnAuthor.";

  /**
   * Session data key, followed by an assistant turn's id, naming the user turn it answers (#460):
   * recorded by the engine when an adapter appends an answer to the question it captured, so author
   * erasure removes exactly that answer with the question, however the turns of concurrent requests
   * interleave. Engine-owned, as {@link #TURN_AUTHOR_PREFIX} is: a caller's save or an adapter's
   * data cannot set or change it.
   */
  public static final String REPLY_TO_PREFIX = "wm.replyTo.";

  /**
   * Session data: the ids of the turns forgotten in this incarnation of the session, separated by
   * commas (#278). A turn not listed still supports what was promoted from it, whether it is in the
   * transcript or compaction folded it out; a turn listed can be forgotten again, which runs the
   * cascade again. Only {@link #forgetTurn} adds to it; a caller's save cannot set or change it.
   */
  public static final String FORGOTTEN_TURNS_KEY = "wm.forgottenTurns";

  /**
   * Session data: the provenance of each staged memory moved here from another session ({@link
   * #moveStaged}, #531), resolved against the session it was extracted in when it moved: that
   * session's incarnation, the ids of the turns it came from and their turn ids. Promotion stamps
   * these rather than matching the memory's turn keys against this session's turns, whose ids (a
   * turn's time) can be the same. One line per staged memory, fields URL-encoded and separated by
   * tabs; an entry goes when its memory leaves the staging area. Only {@link #moveStaged} sets it;
   * a caller's save cannot set or change it.
   */
  public static final String MOVED_PROVENANCE_KEY = "wm.movedProvenance";

  /**
   * A moved staged memory's provenance ({@link #MOVED_PROVENANCE_KEY}).
   *
   * @param incarnation the source session's incarnation, null when it had none
   * @param sourceTurns the session's ids for the turns it came from
   * @param sourceIds their turn ids, as {@code derivedFrom} names them
   */
  private record MovedProvenance(
      String incarnation, List<String> sourceTurns, List<String> sourceIds) {}

  private static String encodeField(String value) {
    return value == null
        ? ""
        : java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String decodeField(String value) {
    return java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
  }

  private static java.util.Map<String, MovedProvenance> movedProvenance(WorkingMemory memory) {
    var out = new java.util.LinkedHashMap<String, MovedProvenance>();
    var value = memory.data().get(MOVED_PROVENANCE_KEY);
    if (value == null || value.isEmpty()) {
      return out;
    }
    for (var line : value.split("\n")) {
      var fields = line.split("\t", -1);
      if (fields.length != 4) {
        continue;
      }
      var incarnation = decodeField(fields[1]);
      out.put(
          decodeField(fields[0]),
          new MovedProvenance(
              incarnation.isEmpty() ? null : incarnation,
              fields[2].isEmpty()
                  ? List.of()
                  : java.util.Arrays.stream(fields[2].split(","))
                      .map(WorkingMemorySessions::decodeField)
                      .toList(),
              fields[3].isEmpty()
                  ? List.of()
                  : java.util.Arrays.stream(fields[3].split(","))
                      .map(WorkingMemorySessions::decodeField)
                      .toList()));
    }
    return out;
  }

  private static String encodeMoved(java.util.Map<String, MovedProvenance> moved) {
    var lines = new ArrayList<String>();
    moved.forEach(
        (id, provenance) ->
            lines.add(
                encodeField(id)
                    + "\t"
                    + encodeField(provenance.incarnation())
                    + "\t"
                    + String.join(
                        ",",
                        provenance.sourceTurns().stream()
                            .map(WorkingMemorySessions::encodeField)
                            .toList())
                    + "\t"
                    + String.join(
                        ",",
                        provenance.sourceIds().stream()
                            .map(WorkingMemorySessions::encodeField)
                            .toList())));
    return String.join("\n", lines);
  }

  /**
   * Where {@code staged}, staged in {@code memory}, came from: its moved provenance when it was
   * moved here, else this session's turns its keys name and this session's incarnation.
   */
  private static MovedProvenance provenanceOf(WorkingMemory memory, MemoryRecord staged) {
    var moved = movedProvenance(memory).get(staged.id());
    if (moved != null) {
      return moved;
    }
    var from = extractedFrom(staged);
    var sourceIds = new ArrayList<String>();
    var sourceTurns = new ArrayList<String>();
    for (var message : memory.messages()) {
      if (names(from, message)) {
        sourceIds.add(message.turnId());
        if (message.id() != null) {
          sourceTurns.add(message.id());
        }
      }
    }
    return new MovedProvenance(memory.data().get(INCARNATION_KEY), sourceTurns, sourceIds);
  }

  /**
   * What forgetting one session turn did (#278).
   *
   * @param found whether the session held the turn, in its transcript, folded out of it by
   *     compaction (found through what was promoted from it), or forgotten before; nothing changed
   *     when it did not
   * @param stagedDropped staged memories extracted from the turn, dropped unpromoted
   * @param retired long-term memories derived from the turn that the cascade retired
   * @param flagged long-term memories derived from it that the cascade marked {@code staleSource}
   * @param untouched long-term memories derived from it that the policy in force left as they are
   * @param downstreamRetired what the usual cascade (#267) then retired, derived from a memory
   *     retired here
   * @param downstreamFlagged what the usual cascade then marked {@code staleSource}
   * @param policy the derived-source policy the cascade ran under
   * @param reinstated new versions of the memories an un-folded compaction summary had folded,
   *     current again (#530)
   * @param unfolded the compaction summaries un-folded and every version folded into them, which a
   *     consolidation tier that condensed any of them must drop (#553)
   */
  public record TurnForgotten(
      boolean found,
      int stagedDropped,
      List<String> retired,
      List<String> flagged,
      List<String> untouched,
      List<String> downstreamRetired,
      List<String> downstreamFlagged,
      String policy,
      List<String> reinstated,
      List<String> unfolded) {
    public TurnForgotten {
      retired = List.copyOf(retired);
      flagged = List.copyOf(flagged);
      untouched = List.copyOf(untouched);
      downstreamRetired = List.copyOf(downstreamRetired);
      downstreamFlagged = List.copyOf(downstreamFlagged);
      reinstated = List.copyOf(reinstated);
      unfolded = List.copyOf(unfolded);
    }

    /**
     * The same result naming only the memories {@code readable} accepts (#512 review): a caller is
     * never told the id of a memory it may not read, whatever the cascade did to it.
     */
    public TurnForgotten readableOnly(java.util.function.Predicate<String> readable) {
      Objects.requireNonNull(readable, "readable");
      return new TurnForgotten(
          found,
          stagedDropped,
          retired.stream().filter(readable).toList(),
          flagged.stream().filter(readable).toList(),
          untouched.stream().filter(readable).toList(),
          downstreamRetired.stream().filter(readable).toList(),
          downstreamFlagged.stream().filter(readable).toList(),
          policy,
          reinstated.stream().filter(readable).toList(),
          unfolded.stream().filter(readable).toList());
    }
  }

  /**
   * Forgets one turn of a session (#278): the turn leaves the transcript, a memory staged from it
   * is dropped ({@link Discard#FORGOTTEN_TURN}), the turn is recorded as forgotten in this
   * incarnation ({@link #FORGOTTEN_TURNS_KEY}), and the long-term memories promoted from it are
   * handed to the derived-source cascade (#267, {@link MemoryStore#sessionTurnForgotten}).
   *
   * <p>Reached: what this incarnation of the session promoted from the turn ({@link
   * #SOURCE_SESSION}), by the agent that owns the session or the caller's own agent, named by the
   * engine's {@link #SOURCE_TURNS} (never {@code derivedFrom}, which a caller may state), and a
   * summary that folded any of it. Under {@code retire-exclusive} a memory left with no supporting
   * turn is retired ({@code SOURCE_RETIRED}); one with support left, and every one under {@code
   * flag}, is marked {@code staleSource}; under {@code off} they are left as they are and listed as
   * untouched. A turn not forgotten supports what names it, in the transcript or folded out of it
   * by compaction. A session-path fact names the turn it was extracted from ({@link
   * com.integrallis.memory.api.extraction.ExtractedMemory#sourceTurnIds()}), and every later turn
   * of the incarnation that restated it ({@link MemoryStore#addSessionSupport}, #72), so it is
   * retired only when the last of them is forgotten.
   *
   * <p>A turn compaction folded out of the transcript is found through what was promoted from it. A
   * turn of a session that was cleared, expired or erased is not found: that incarnation is gone,
   * and what it promoted is forgotten by id. Forgetting is retirement, not erasure: a retired
   * memory stays in history and the journal; erasure deletes.
   *
   * <p>The transcript and the forgotten mark are written first, under the session's lock, then the
   * cascade runs. If the cascade fails, forgetting the same turn again finds it by the mark and
   * runs the cascade again; so does forgetting it again after the policy changed.
   *
   * <p>Besides what the session owner's agent promoted from the turn, what the caller's own agent
   * ({@code callerAgent}, empty for none, whatever agent {@code session} names) promoted from it is
   * reached (owner decision 2026-12-05, "also caller's own"), so an agent forgetting a turn of a
   * session the user opened retires its own fact. Another agent's facts are never reached.
   *
   * @param turnId the turn's id ({@link MemoryMessage#turnId()})
   * @param callerAgent the agent of the principal forgetting the turn, empty for none
   */
  public TurnForgotten forgetTurn(
      MemoryScope session, String turnId, Optional<String> callerAgent, Instant now) {
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(callerAgent, "callerAgent");
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          var policy = longTerm.derivedSourcePolicy().configName();
          var notFound =
              new TurnForgotten(
                  false, 0, List.of(), List.of(), List.of(), List.of(), List.of(), policy,
                  List.of(), List.of());
          if (current == null || turnId.isEmpty() || turnId.contains(",")) {
            return notFound;
          }
          var owner = current.scope();
          var incarnation = current.data().get(INCARNATION_KEY);
          var forgotten = forgottenTurns(current);
          var inTranscript = current.turn(turnId);
          var key = turnKey(turnId);
          var dropped =
              current.staged().stream()
                  .filter(
                      record -> {
                        var from = extractedFrom(record);
                        return from.contains(key)
                            || inTranscript.map(turn -> names(from, turn)).orElse(false);
                      })
                  .toList();
          var found =
              inTranscript.isPresent()
                  || forgotten.contains(turnId)
                  || !dropped.isEmpty()
                  || longTerm.sessionTurnNamed(owner, callerAgent, incarnation, turnId);
          if (!found) {
            return notFound;
          }
          var updated = current;
          if (inTranscript.isPresent()) {
            updated = updated.retiring(List.of(inTranscript.get())).withoutTurn(turnId);
          }
          if (!dropped.isEmpty()) {
            var ids = new java.util.HashSet<String>();
            dropped.forEach(record -> ids.add(record.id()));
            updated = updated.withoutStaged(ids);
          }
          forgotten.add(turnId);
          var marked = String.join(",", forgotten);
          // Written before the cascade runs: a failed cascade leaves the turn findable by its mark.
          write(updated.touched(now), java.util.Map.of(), marked);
          discard(session, Discard.FORGOTTEN_TURN, dropped, "extracted from a forgotten turn", now);
          var cascade =
              longTerm.sessionTurnForgotten(
                  owner,
                  callerAgent,
                  incarnation,
                  turnId,
                  id -> !forgotten.contains(id),
                  ref -> otherSessionTurnLive(owner, ref),
                  now);
          return new TurnForgotten(
              true,
              dropped.size(),
              cascade.retired(),
              cascade.flagged(),
              cascade.untouched(),
              cascade.downstreamRetired(),
              cascade.downstreamFlagged(),
              policy,
              cascade.reinstated(),
              cascade.unfolded());
        });
  }

  /**
   * Whether a turn of another session or incarnation still supports a memory that names it (#72):
   * read from that session as it is stored, without its lock. A turn its session forgot does not,
   * and neither does one whose session was deleted or now holds another incarnation (owner decision
   * 2026-12-08): that incarnation is gone, so the turn supports nothing.
   */
  private boolean otherSessionTurnLive(MemoryScope owner, TurnRef ref) {
    var other = stored(keyOf(owner.segment().withSession(ref.sessionId())));
    if (other.isEmpty() || !ref.incarnation().equals(other.get().data().get(INCARNATION_KEY))) {
      return false;
    }
    return !forgottenTurns(other.get()).contains(ref.turnId());
  }

  /** The turns forgotten in this incarnation of {@code memory} ({@link #FORGOTTEN_TURNS_KEY}). */
  private static java.util.LinkedHashSet<String> forgottenTurns(WorkingMemory memory) {
    var out = new java.util.LinkedHashSet<String>();
    var value = memory.data().get(FORGOTTEN_TURNS_KEY);
    if (value != null && !value.isEmpty()) {
      out.addAll(java.util.Arrays.asList(value.split(",")));
    }
    return out;
  }

  /**
   * Marks a user turn whose model call failed (#296), under the session's lock. The turn stays in
   * the transcript, marked {@link MemoryMessage#isFailed()}, and from then on is left out of
   * extraction, compaction's summary, dreaming and every surface that hands earlier turns to a
   * model. It is found by {@link MemoryMessage#isSameTurnAs} (role, words and time), newest first,
   * so a mark extraction made on it since it was appended does not hide it.
   *
   * <p>If an extraction pass consumed the turn while the model call was still running, nothing that
   * pass extracted survives: every memory it staged is dropped through the #294 discard step as
   * {@link Discard#FAILED_TURN} (journalled, counted, announced), and the other turns that pass was
   * offered are marked unconsumed again, so the next pass offers them without the failed one. A
   * memory that pass staged and that was promoted before the failure is already long-term memory
   * and is not touched.
   *
   * @return whether the turn was found; false when the session has expired or been cleared, or no
   *     unfailed copy of the turn is in it
   */
  public boolean markTurnFailed(MemoryScope session, MemoryMessage given, Instant now) {
    var turn = matched(Objects.requireNonNull(given, "turn"));
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          if (current == null) {
            return false;
          }
          var messages = new ArrayList<>(current.messages());
          var index = -1;
          for (var i = messages.size() - 1; i >= 0; i--) {
            if (!messages.get(i).isFailed() && messages.get(i).isSameTurnAs(turn)) {
              index = i;
              break;
            }
          }
          if (index < 0) {
            return false;
          }
          var failed = messages.get(index);
          messages.set(index, failed.markFailed());
          var dropped = new ArrayList<MemoryRecord>();
          if (failed.isPersisted()) {
            var pass = new java.util.HashSet<String>();
            for (var record : current.staged()) {
              var from = extractedFrom(record);
              if (names(from, failed)) {
                dropped.add(record);
                pass.addAll(from);
              }
            }
            for (var i = 0; i < messages.size(); i++) {
              var message = messages.get(i);
              if (i != index && message.isPersisted() && names(pass, message)) {
                messages.set(
                    i,
                    new MemoryMessage(
                        message.role(),
                        message.content(),
                        message.createdAt(),
                        Optional.empty(),
                        message.isFailed(),
                        message.id()));
              }
            }
          }
          var ids = new java.util.HashSet<String>();
          dropped.forEach(record -> ids.add(record.id()));
          var updated = current.withMessages(messages);
          if (!ids.isEmpty()) {
            updated = updated.withoutStaged(ids);
          }
          write(updated.touched(now));
          discard(
              session,
              Discard.FAILED_TURN,
              dropped,
              "extracted from a turn whose model call failed",
              now);
          return true;
        });
  }

  /**
   * Records a completed exchange (#296): the user's turn, then the answer when there is one, in one
   * step under the session's lock. When the user's turn is already in the transcript marked failed
   * (an adapter writes it that way when it starts, because it cannot always learn of a failure),
   * that copy is unmarked in place rather than appended again; otherwise it is appended. New turns
   * are announced to the listener as {@link #append} announces them.
   *
   * <p>Records {@code writerTrust} against each turn it appends as {@link #append} does (#658). A
   * failed copy it unmarks keeps the trust recorded when it was appended. Records {@code askedBy}
   * (authorship keys, #460) against the user's turn when it appends it; the answer is not stamped.
   */
  public WorkingMemory recordExchange(
      MemoryScope session,
      MemoryMessage asked,
      MemoryMessage answered,
      Instant now,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      Map<String, String> askedBy) {
    Objects.requireNonNull(writerTrust, "writerTrust");
    Objects.requireNonNull(askedBy, "askedBy");
    var question = written(Objects.requireNonNull(asked, "question"));
    var answer = answered == null ? null : written(answered);
    return serialized(
        session,
        () -> {
          var current = get(session, now).orElse(null);
          var revived = false;
          if (current != null) {
            var messages = new ArrayList<>(current.messages());
            for (var i = messages.size() - 1; i >= 0; i--) {
              var message = messages.get(i);
              if (message.isFailed() && message.isSameTurnAs(question)) {
                messages.set(
                    i,
                    new MemoryMessage(
                        message.role(),
                        message.content(),
                        message.createdAt(),
                        message.persistedAt(),
                        false,
                        message.id()));
                write(current.withMessages(messages).touched(now));
                revived = true;
                break;
              }
            }
          }
          String askedId = null;
          if (current != null) {
            var messages = new ArrayList<>(current.messages());
            for (var i = messages.size() - 1; i >= 0 && revived; i--) {
              if (messages.get(i).isSameTurnAs(question)) {
                askedId = messages.get(i).turnId();
                break;
              }
            }
          }
          if (!revived) {
            askedId =
                append(session, question, now, writerTrust, askedBy).messages().getLast().turnId();
          }
          // The answer is linked to the question it answers (#460), so author erasure takes
          // exactly it, whatever another request appended between them.
          return answer == null
              ? get(session, now).orElseThrow()
              : append(
                  session,
                  answer,
                  now,
                  writerTrust,
                  Map.of(),
                  answer.role() == MemoryMessage.Role.ASSISTANT ? askedId : null);
        });
  }

  /**
   * How {@link #EXTRACTED_FROM} names a turn: a short digest of its turn id (#349), so two turns
   * sharing a time, role and words are still two.
   */
  private static String turnKey(MemoryMessage message) {
    return turnKey(message.turnId());
  }

  private static String turnKey(String turnId) {
    return digest("id" + SEP + turnId);
  }

  /** How {@link #EXTRACTED_FROM} named a turn before turns had ids: its role, time and words. */
  private static String legacyTurnKey(MemoryMessage message) {
    return digest(message.role().name() + SEP + message.createdAt() + SEP + message.content());
  }

  /** Whether {@code keys}, an {@link #EXTRACTED_FROM} set, names {@code message}. */
  private static boolean names(java.util.Set<String> keys, MemoryMessage message) {
    return keys.contains(turnKey(message)) || keys.contains(legacyTurnKey(message));
  }

  private static String digest(String text) {
    try {
      var digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest, 0, 8);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static java.util.Set<String> extractedFrom(MemoryRecord record) {
    var value = record.metadata().get(EXTRACTED_FROM);
    return value == null || value.isEmpty()
        ? java.util.Set.of()
        : java.util.Set.of(value.split(","));
  }

  /**
   * Folds the oldest already-consumed turns into the session's summary when the transcript has
   * outgrown its budget, and answers with how many were folded.
   *
   * <p>Working memory has always carried a {@code maxTokens} budget; until now nothing enforced it,
   * so a long conversation grew until it broke the model's context — the field described a policy
   * that did not exist. Compaction is that policy.
   *
   * <p>Two rules make it safe. <b>Only consumed turns may be folded:</b> a message extraction has
   * not yet seen has not had its chance to become a long-term memory, and summarizing it away would
   * destroy it silently — the failure mode a reader never notices. <b>Recent turns stay raw:</b>
   * {@code keepRecent} messages are never folded however consumed they are, because the live
   * conversation needs its own words, not a paraphrase of them.
   *
   * <p>Summarization loses detail by construction — constraints, numbers, edge cases — which is
   * exactly why long-term memory is extracted from turns rather than summarized from them. This
   * compaction bounds a transcript; it is not a memory-formation mechanism.
   *
   * @return how many messages were folded; zero when the session is within budget or has nothing
   *     foldable
   */
  public int compact(MemoryScope scope, Summarizer summarizer, int keepRecent, Instant now) {
    Objects.requireNonNull(summarizer, "summarizer");
    if (keepRecent < 0) {
      throw new IllegalArgumentException("keepRecent must not be negative: " + keepRecent);
    }
    // Captured before the turns are read (#317, #340): the summarizer runs outside the lock.
    var readEpoch = longTerm.erasureEpoch(scope);
    var memory = get(scope, now).orElse(null);
    if (memory == null || !memory.isOverBudget()) {
      return 0;
    }
    var messages = memory.messages();
    var foldable = Math.max(0, messages.size() - keepRecent);
    var folded = 0;
    // A failed turn (#296) or a hidden one (#349) is never consumed, because extraction is never
    // offered it; it folds like a consumed one, so it cannot hold compaction back, and is left out
    // of the summary, so its content is never promoted through it.
    while (folded < foldable
        && (messages.get(folded).isPersisted()
            || messages.get(folded).isFailed()
            || memory.isHidden(messages.get(folded)))) {
      folded++;
    }
    if (folded == 0) {
      return 0;
    }
    var transcript = new StringBuilder();
    memory.summary().ifPresent(existing -> transcript.append(existing).append("\n\n"));
    for (var i = 0; i < folded; i++) {
      var message = messages.get(i);
      if (message.isFailed() || memory.isHidden(message)) {
        continue;
      }
      transcript.append(message.role()).append(": ").append(message.content()).append('\n');
    }
    // The model is called outside the session lock (#305), so a slow summary holds up no writer.
    var summary =
        summarizer.summarize(
            List.of(transcript.toString()),
            "Summarize this conversation so far in at most 200 words. Keep names, decisions,"
                + " numbers and stated constraints exactly; drop pleasantries.");
    if (summary == null || summary.isBlank()) {
      // A failed summarizer must not cost the transcript: leave the session as it is and let the
      // caller retry. Dropping turns here would trade a context problem for data loss.
      return 0;
    }
    var summarized = List.copyOf(messages.subList(0, folded));
    var count = folded;
    return serialized(
        scope,
        () -> {
          // Committed only if what was summarized is still the head of the transcript and the
          // summary it extended is still the summary: otherwise a concurrent writer moved the
          // session on, and folding now would replace turns the summary never saw.
          var current = get(scope, now).orElse(null);
          if (current == null
              || longTerm.erasureEpoch(scope) != readEpoch
              || current.messages().size() < count
              || !current.messages().subList(0, count).equals(summarized)
              || !current.summary().equals(memory.summary())) {
            return 0;
          }
          var compacted = current.compacted(count, summary).retiring(summarized);
          var data = new java.util.LinkedHashMap<>(compacted.data());
          for (var turn : summarized) {
            for (var prefix : turnDataPrefixes) {
              data.remove(prefix + turn.turnId());
            }
          }
          write(
              withData(compacted, data).touched(now),
              Map.of(),
              null,
              null,
              Map.of(),
              SessionSummarySources.compacted(memory, summarized, summary));
          return count;
        });
  }

  /** Releases the session store — durable stores flush and fsync here. */
  public void close() {
    documents.close();
  }

  /**
   * Stores the session, replacing whatever was stored at its scope. A staged memory the stored
   * session held and this one does not is reported as {@link Discard#OVERWRITTEN} (#294), and a
   * stored session that had already expired by this one's last activity as {@link Discard#EXPIRED}:
   * a whole-session replacement must not drop a candidate unobserved.
   *
   * <p>This is the explicit replace: the caller supplies the staging area too, as bulk import and
   * replication do. A framework saving its history window means "save the messages", and uses
   * {@link #replaceMessages}, which keeps the staging area; the adapters do. A caller changing one
   * field uses {@link #update}, which reads and writes in one step (#305). A read-modify-write
   * through this method (read the session, change one field, save it back) keeps the staging area
   * it read, so it reports {@link Discard#OVERWRITTEN} for a candidate staged by a concurrent
   * writer between its read and its save, and a turn appended in between is lost.
   */
  public void save(WorkingMemory given) {
    Objects.requireNonNull(given, "memory");
    var memory = written(given);
    serialized(
        memory.scope(),
        () -> {
          replace(memory);
          return null;
        });
  }

  /**
   * Changes the live session at {@code scope} in one step (#305): reads it, applies {@code change}
   * and stores the result, holding the session's lock throughout, so no concurrent writer's turn or
   * staged memory is lost between the read and the write. This is {@link #save} for a caller that
   * changes one field, such as the server's per-session budget. A staged memory {@code change}
   * removes is reported as {@link #save} reports it.
   *
   * @return the session as stored, or empty when no live session is stored at {@code scope}
   * @throws IllegalArgumentException when {@code change} moves the session to another scope
   */
  public Optional<WorkingMemory> update(
      MemoryScope scope, Instant now, UnaryOperator<WorkingMemory> change) {
    return update(scope, now, change, changed -> Map.of());
  }

  /**
   * As {@link #update(MemoryScope, Instant, UnaryOperator)}, then records the authorship keys
   * {@code authors} answers for the changed session, by turn id, against those turns (#460), in the
   * same step: how a framework adapter that inserts a turn stamps it. Only a turn the change added
   * can be stamped; naming one the session already held is refused, so an update cannot
   * re-attribute a stored turn.
   *
   * @throws IllegalArgumentException when {@code authors} names a turn the session already held
   */
  public Optional<WorkingMemory> update(
      MemoryScope scope,
      Instant now,
      UnaryOperator<WorkingMemory> change,
      java.util.function.Function<WorkingMemory, Map<String, Map<String, String>>> authors) {
    Objects.requireNonNull(change, "change");
    Objects.requireNonNull(authors, "authors");
    return serialized(
        scope,
        () -> {
          var current = get(scope, now);
          if (current.isEmpty()) {
            return Optional.<WorkingMemory>empty();
          }
          var changed = Objects.requireNonNull(change.apply(current.get()), "changed session");
          if (!keyOf(changed.scope()).equals(keyOf(scope))) {
            throw new IllegalArgumentException(
                "an update must keep the session's scope, not move it to " + changed.scope());
          }
          var stamps = Objects.requireNonNull(authors.apply(changed), "authors");
          var held = new java.util.HashSet<String>();
          current.get().messages().forEach(turn -> held.add(turn.turnId()));
          // The words of turns this change removes: re-added under a new id, they could carry an
          // earlier speaker's words to a new stamp (a rename), so such a turn is left unstamped.
          var kept = new java.util.HashSet<String>();
          changed.messages().forEach(turn -> kept.add(turn.turnId()));
          var removedWords = new java.util.HashSet<String>();
          current.get().messages().stream()
              .filter(turn -> !kept.contains(turn.turnId()))
              .forEach(turn -> removedWords.add(identityOf(turn)));
          var turnAuthors = new HashMap<String, String>();
          stamps.forEach(
              (turnId, keys) -> {
                if (held.contains(turnId)) {
                  throw new IllegalArgumentException(
                      "an update cannot re-attribute turn " + turnId + " the session already held");
                }
                var added =
                    changed.messages().stream()
                        .filter(turn -> turn.turnId().equals(turnId))
                        .findFirst();
                if (added.isEmpty()) {
                  // Checked before anything is written: a stamp must name a turn the change holds.
                  throw new IllegalArgumentException(
                      "a stamp names turn " + turnId + " not in the session");
                }
                if (removedWords.contains(identityOf(added.get()))) {
                  return; // not stamped: author erasure then refuses rather than misattribute
                }
                keys.forEach((key, value) -> turnAuthors.put(turnAuthorKey(key, turnId), value));
              });
          replace(changed);
          if (!turnAuthors.isEmpty()) {
            return Optional.of(writeAuthored(changed, turnAuthors));
          }
          return Optional.of(changed);
        });
  }

  /** {@link #save}'s body, under the session lock. */
  private void replace(WorkingMemory memory) {
    withSelectedCopiesLive(memory, () -> replaceLive(memory));
  }

  /** Reject erased candidates before discarding or journalling anything the replacement removes. */
  private void replaceLive(WorkingMemory memory) {
    var key = keyOf(memory.scope());
    var previous = stored(key).orElse(null);
    requireExtractedSpeakersAsStaged(memory, previous);
    if (previous != null) {
      var at = memory.lastAccessedAt();
      if (previous.isExpiredAt(at)) {
        expire(key, previous, at);
      } else {
        var kept = new java.util.HashSet<String>();
        memory.staged().forEach(record -> kept.add(record.id()));
        var dropped = previous.staged().stream().filter(r -> !kept.contains(r.id())).toList();
        discard(previous.scope(), Discard.OVERWRITTEN, dropped, "overwritten by a save", at);
      }
    }
    write(memory);
  }

  /**
   * Refuses a whole-session write that introduces or changes the speaker extraction stages (#269,
   * review of #672): every staged memory carrying {@link #EXTRACTED_SPEAKER} must be exactly a
   * memory the stored session already holds staged, as a read-modify-write hands it back. Only
   * extraction stamps the key; promotion turns it into {@code assertedBy}, so a caller staging it
   * through a save could state a user's speaker for words no user turn said.
   */
  private static void requireExtractedSpeakersAsStaged(WorkingMemory memory, WorkingMemory stored) {
    var held = new HashMap<String, MemoryRecord>();
    if (stored != null) {
      stored.staged().forEach(record -> held.put(record.id(), record));
    }
    for (var record : memory.staged()) {
      if (record.metadata().containsKey(EXTRACTED_SPEAKER)
          && !record.equals(held.get(record.id()))) {
        throw new IllegalArgumentException(
            "memory "
                + record.id()
                + " sets "
                + EXTRACTED_SPEAKER
                + ", which only extraction stamps; a save may keep a staged memory as extraction"
                + " staged it, not state one");
      }
    }
  }

  /**
   * Replaces the session's transcript with {@code messages} and keeps everything else: the staging
   * area, the summary, the data, the budget and the lifetime. This is what a framework's history
   * store means by "save the messages" — LangChain4j's {@code ChatMemoryStore.updateMessages} hands
   * back the whole window after every message — and it must not cost the staged memories: they
   * leave working memory only through promotion, a clear, or expiry. Replacing the whole session
   * instead dropped every staged candidate on each window slide.
   *
   * <p>A message equal in role and content to one the stored transcript holds is kept as stored,
   * with its original timestamp and its consumed-by-extraction mark, matched one for one in order;
   * so a turn still inside the window is not offered to extraction again, which would stage the
   * same candidate twice now that staged candidates survive the save. An expired stored session is
   * reported as {@link Discard#EXPIRED} and a fresh one started, as {@link #append} does.
   *
   * <p>Each message matched to none of the stored ones is a new turn, and is announced to the
   * listener as {@link #append} announces one (#306), in order, once: a message still in the window
   * when it is saved again matches its stored copy and is not announced again. So a turn that
   * arrives through a framework's history store counts toward dreaming's every-N-turns trigger as
   * one appended through any other surface does.
   *
   * <p>{@code beforeWrite} is handed the new turns as they will be stored (with their turn ids), in
   * order, in the same step under the session's lock and before the session is written (#349): a
   * framework adapter attributes a new turn to the invocation that added it before any extraction
   * pass can read it, as {@link #appendTurn(MemoryScope, MemoryMessage, Instant,
   * java.util.function.BiFunction)} lets it for an appended turn. A turn matched to a stored one is
   * not new and is not handed over.
   *
   * <p>Records {@code writerTrust} against each new turn as {@link #append} does (#658). A turn
   * matched to a stored one keeps what was recorded when it was stored. Records the authorship keys
   * {@code authorship} gives for each new turn (given the message as passed in) against it (#460),
   * as {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust, Map)} does; an empty map records nothing.
   *
   * @return the session as stored
   */
  public WorkingMemory replaceMessages(
      MemoryScope scope,
      List<MemoryMessage> messages,
      Instant now,
      java.util.function.Consumer<List<MemoryMessage>> beforeWrite,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      java.util.function.Function<MemoryMessage, Map<String, String>> authorship) {
    Objects.requireNonNull(messages, "messages");
    var found = new IdentityHashMap<MemoryMessage, Integer>();
    var given = new IdentityHashMap<MemoryMessage, MemoryMessage>();
    var incoming = windowed(messages, found, given);
    return saveWindow(
        scope,
        now,
        beforeWrite,
        writerTrust,
        asGiven(authorship, given),
        found,
        (current, transcript) -> {
          // A failed (#296) or hidden (#349) turn is never in a framework's window, so no message
          // of
          // the window is one: it is matched to none, and kept as it is (#507 review). A question
          // asked again after its model call failed is a new turn, not the failed copy.
          var failed =
              transcript.stream()
                  .filter(message -> message.isFailed() || current.isHidden(message))
                  .toList();
          var stored = new HashMap<String, ArrayDeque<MemoryMessage>>();
          for (var message : transcript) {
            if (!message.isFailed() && !current.isHidden(message)) {
              stored.computeIfAbsent(identityOf(message), k -> new ArrayDeque<>()).add(message);
            }
          }
          var next = new ArrayList<MemoryMessage>(incoming.size());
          var fresh = new ArrayList<MemoryMessage>();
          var kept = Collections.newSetFromMap(new IdentityHashMap<MemoryMessage, Boolean>());
          for (var message : incoming) {
            var same = stored.get(identityOf(message));
            if (same == null || same.isEmpty()) {
              next.add(message);
              fresh.add(message);
            } else {
              var match = same.poll();
              kept.add(match);
              next.add(match);
            }
          }
          var dropped =
              transcript.stream()
                  .filter(message -> !kept.contains(message) && !failed.contains(message))
                  .toList();
          return new WindowPlan(withFailedTurns(transcript, next, failed, kept), dropped, fresh);
        });
  }

  /**
   * Applies one framework save as a change to the transcript (#507 review): the turns {@code
   * evicted} names (by turn id) leave it, retired as {@link #replaceMessages} retires a turn a
   * window dropped, and {@code added} are appended as new turns (a system message is put first),
   * handed to {@code beforeWrite} as stored and announced as {@link #append} announces a turn.
   * Every other turn stays as it is, whatever the save's window held.
   *
   * <p>For a framework that saves its whole window computed from an earlier read, such as
   * LangChain4j's {@code MessageWindowChatMemory}: the adapter knows which turns the read handed
   * out, so it names as evicted only those the window left out and as added only the messages the
   * read did not hand out. Two invocations saving stale windows of one conversation then neither
   * drop each other's turns nor bring a dropped turn back as new. A failed or hidden turn named as
   * evicted is kept: no window carries it.
   *
   * <p>Records {@code writerTrust} against each turn it adds as {@link #append} does (#658).
   * Records the authorship keys {@code authorship} gives for each new turn (given the message as
   * passed in) against it (#460), as {@link #append(MemoryScope, MemoryMessage, Instant,
   * com.integrallis.memory.api.provenance.Trust, Map)} does; an empty map records nothing.
   *
   * @return the session as stored
   */
  public WorkingMemory saveWindowChange(
      MemoryScope scope,
      java.util.Collection<String> evicted,
      List<MemoryMessage> added,
      Instant now,
      java.util.function.Consumer<List<MemoryMessage>> beforeWrite,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      java.util.function.Function<MemoryMessage, Map<String, String>> authorship) {
    var gone = java.util.Set.copyOf(Objects.requireNonNull(evicted, "evicted"));
    var found = new IdentityHashMap<MemoryMessage, Integer>();
    var given = new IdentityHashMap<MemoryMessage, MemoryMessage>();
    var incoming = windowed(Objects.requireNonNull(added, "added"), found, given);
    return saveWindow(
        scope,
        now,
        beforeWrite,
        writerTrust,
        asGiven(authorship, given),
        found,
        (current, transcript) -> {
          var next = new ArrayList<MemoryMessage>(transcript.size() + incoming.size());
          var dropped = new ArrayList<MemoryMessage>();
          for (var message : transcript) {
            if (gone.contains(message.turnId())
                && !message.isFailed()
                && !current.isHidden(message)) {
              dropped.add(message);
            } else {
              next.add(message);
            }
          }
          var systems = 0;
          for (var message : incoming) {
            if (message.role() == MemoryMessage.Role.SYSTEM) {
              next.add(systems++, message);
            } else {
              next.add(message);
            }
          }
          return new WindowPlan(next, dropped, incoming);
        });
  }

  /**
   * Saves a window computed from no read of the stored transcript (an empty read, or none), when
   * other writers may have stored turns since (#524). When the transcript's conversation turns
   * (system messages, failed and hidden turns aside) are, position by position, the first turns of
   * the window's and the window has more, the window is taken as their continuation: they stay as
   * stored and only its remaining messages are appended as new turns. Otherwise every conversation
   * turn of the window is appended as a new turn. System messages follow LangChain4j's own rule
   * ({@code MessageWindowChatMemory} adds one only when it differs from the one stored, in its
   * place): one equal to a stored system message is that one; another is put first, and in a
   * continuation it retires the stored system messages the window does not carry, as LangChain4j
   * keeps a single system message, even one another writer stored (stored {@code [sysA]}, window
   * {@code [sysB, qB]} keeps only {@code sysB}). New turns are handed to {@code beforeWrite} as
   * stored and announced as {@link #append} announces a turn. No stored conversation turn leaves:
   * the window was computed from no read of them.
   *
   * <p>Turns are matched by position, never collapsed by words alone (#539 review): a window equal
   * to what another writer stored, or sharing some of its words elsewhere, is a second writer's own
   * exchange (two {@code MessageWindowChatMemory.set} or {@code addAsync(List)} calls after empty
   * reads, with the same words), and collapsing it would lose that exchange. Only a window that
   * carries the whole stored conversation, in order, and goes beyond it is a continuation. Two
   * shapes stay unresolved: another writer's exchange that is exactly the start of this window (it
   * stored {@code [hello]}, this window is {@code [hello, hi]}) is taken for this window's own; and
   * a window that starts before what is stored, because another writer's window slid past the front
   * of the conversation (stored {@code [a1, q2]} after {@code q1} was evicted, this window {@code
   * [q1, a1, q2, q3]}), does not continue it and is appended whole, so {@code a1, q2} are stored
   * twice, as they were before this method.
   *
   * @return the session as stored
   */
  public WorkingMemory extendWindow(
      MemoryScope scope,
      List<MemoryMessage> messages,
      Instant now,
      java.util.function.Consumer<List<MemoryMessage>> beforeWrite,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      java.util.function.Function<MemoryMessage, Map<String, String>> authorship) {
    var found = new IdentityHashMap<MemoryMessage, Integer>();
    var given = new IdentityHashMap<MemoryMessage, MemoryMessage>();
    var incoming = windowed(Objects.requireNonNull(messages, "messages"), found, given);
    return saveWindow(
        scope,
        now,
        beforeWrite,
        writerTrust,
        asGiven(authorship, given),
        found,
        (current, transcript) -> {
          var stored =
              transcript.stream()
                  .filter(message -> !message.isFailed() && !current.isHidden(message))
                  .toList();
          var storedTurns = conversationTurns(stored);
          var windowTurns = conversationTurns(incoming);
          var continued = storedTurns.size() < windowTurns.size();
          for (var i = 0; continued && i < storedTurns.size(); i++) {
            continued = identityOf(storedTurns.get(i)).equals(identityOf(windowTurns.get(i)));
          }
          var storedSystems = new HashSet<String>();
          for (var message : stored) {
            if (message.role() == MemoryMessage.Role.SYSTEM) {
              storedSystems.add(identityOf(message));
            }
          }
          // System messages follow LangChain4j's own rule: one equal to a stored system message is
          // that one; a continuation's other system message takes the stored ones' place.
          var fresh = new ArrayList<MemoryMessage>();
          var windowSystems = new HashSet<String>();
          for (var message : incoming) {
            if (message.role() == MemoryMessage.Role.SYSTEM) {
              windowSystems.add(identityOf(message));
              if (!storedSystems.contains(identityOf(message))) {
                fresh.add(message);
              }
            }
          }
          var replacesSystem = continued && !fresh.isEmpty();
          fresh.addAll(
              continued
                  ? windowTurns.subList(storedTurns.size(), windowTurns.size())
                  : windowTurns);
          var next = new ArrayList<MemoryMessage>(transcript);
          var dropped = new ArrayList<MemoryMessage>();
          if (replacesSystem) {
            for (var message : stored) {
              if (message.role() == MemoryMessage.Role.SYSTEM
                  && !windowSystems.contains(identityOf(message))) {
                dropped.add(message);
              }
            }
            next.removeAll(dropped);
          }
          var systems = 0;
          for (var message : fresh) {
            if (message.role() == MemoryMessage.Role.SYSTEM) {
              next.add(systems++, message);
            } else {
              next.add(message);
            }
          }
          // Turns a window may re-send, which may be an earlier speaker's (#460 rr4-rr6), are not
          // stamped with the speaker now configured; they stay unstamped and author erasure refuses
          // rather than misattribute them.
          var unstamped = Collections.newSetFromMap(new IdentityHashMap<MemoryMessage, Boolean>());
          if (!continued) {
            // A window that does not continue what is stored is appended whole, and any of its
            // turns may be re-sent, including one already erased (no longer stored at all). Only
            // its tail after the last turn it shares with the stored transcript (failed and hidden
            // turns included) is new: everything up to that turn is left unstamped. A window that
            // shares no turn, or arrives once compaction has folded turns that no longer show,
            // cannot be told apart from a re-send: none of it is stamped.
            var storedIds = new java.util.HashSet<String>();
            conversationTurns(transcript).forEach(turn -> storedIds.add(identityOf(turn)));
            var lastShared = -1;
            for (var k = 0; k < windowTurns.size(); k++) {
              if (storedIds.contains(identityOf(windowTurns.get(k)))) lastShared = k;
            }
            var folded = current.summary().filter(text -> !text.isBlank()).isPresent();
            for (var k = 0; k < windowTurns.size(); k++) {
              if (folded || lastShared < 0 || k <= lastShared) unstamped.add(windowTurns.get(k));
            }
          } else {
            // A continuing window's new turns may re-send a stored failed or hidden turn, which the
            // continuation check leaves out and a framework's window never shows (rr5): matched as
            // a multiset, so only as many copies as were stored count as re-sent.
            var resent = new HashMap<String, Integer>();
            for (var turn : conversationTurns(transcript)) {
              if (turn.isFailed() || current.isHidden(turn)) {
                resent.merge(identityOf(turn), 1, Integer::sum);
              }
            }
            for (var message : windowTurns.subList(storedTurns.size(), windowTurns.size())) {
              var left = resent.getOrDefault(identityOf(message), 0);
              if (left > 0) {
                unstamped.add(message);
                resent.put(identityOf(message), left - 1);
              }
            }
          }
          return new WindowPlan(next, dropped, List.copyOf(fresh), unstamped);
        });
  }

  /** {@code messages} without their system messages, in order. */
  private static List<MemoryMessage> conversationTurns(List<MemoryMessage> messages) {
    return messages.stream().filter(m -> m.role() != MemoryMessage.Role.SYSTEM).toList();
  }

  /** A save's outcome: the transcript, the turns it retires and the new turns among it. */
  private record WindowPlan(
      List<MemoryMessage> next,
      List<MemoryMessage> dropped,
      List<MemoryMessage> fresh,
      java.util.Set<MemoryMessage> unstamped) {
    WindowPlan(List<MemoryMessage> next, List<MemoryMessage> dropped, List<MemoryMessage> fresh) {
      this(next, dropped, fresh, java.util.Set.of());
    }
  }

  /**
   * One save of a window, under the session's lock: {@code plan} reads the transcript once and
   * answers the next one; the new turns are handed to {@code beforeWrite} with the ids the session
   * gives them, before the write, then announced.
   */
  private WorkingMemory saveWindow(
      MemoryScope scope,
      Instant now,
      java.util.function.Consumer<List<MemoryMessage>> beforeWrite,
      com.integrallis.memory.api.provenance.Trust writerTrust,
      java.util.function.Function<MemoryMessage, Map<String, String>> authorship,
      Map<MemoryMessage, Integer> found,
      java.util.function.BiFunction<WorkingMemory, List<MemoryMessage>, WindowPlan> plan) {
    Objects.requireNonNull(beforeWrite, "beforeWrite");
    Objects.requireNonNull(writerTrust, "writerTrust");
    Objects.requireNonNull(authorship, "authorship");
    return serialized(
        scope,
        () -> {
          var current = get(scope, now).orElseGet(() -> WorkingMemory.create(scope, now));
          var planned = plan.apply(current, current.messages());
          var saved = current.retiring(planned.dropped()).withMessages(planned.next()).touched(now);
          // The stored copies carry the turn ids the session gave them; withMessages keeps order.
          var freshSet = Collections.newSetFromMap(new IdentityHashMap<MemoryMessage, Boolean>());
          freshSet.addAll(planned.fresh());
          var stored = saved.messages();
          var freshStored = new ArrayList<MemoryMessage>(planned.fresh().size());
          var authors = new HashMap<String, String>();
          for (var i = 0; i < planned.next().size(); i++) {
            if (freshSet.contains(planned.next().get(i))) {
              freshStored.add(stored.get(i));
              if (planned.unstamped().contains(planned.next().get(i))) {
                continue;
              }
              // Only a new turn is stamped (#460), from what the adapter's configured principal
              // says, never from the turn; a turn matched to a stored one keeps its stamp.
              for (var entry : authorship.apply(planned.next().get(i)).entrySet()) {
                authors.put(
                    turnAuthorKey(entry.getKey(), stored.get(i).turnId()), entry.getValue());
              }
            }
          }
          var updated = withTurnTrust(saved, freshStored, writerTrust);
          beforeWrite.accept(List.copyOf(freshStored));
          if (authors.isEmpty()) {
            write(updated);
          } else {
            updated = writeAuthored(updated, authors);
          }
          // Secrets are counted for the turns this save adds (#463), not for a window's old turns.
          var secrets = 0;
          for (var message : planned.fresh()) {
            secrets += found.getOrDefault(message, 0);
          }
          if (secrets > 0) {
            turnRedactor.counted(secrets);
          }
          for (var message : freshStored) {
            announce(() -> listener.messageAppended(scope, message));
          }
          return updated;
        });
  }

  /**
   * {@code window} with the stored failed turns (#296) and hidden turns (#349) it does not carry
   * put back by position (#510). A framework's history window never holds them, because the
   * adapters hand only {@link WorkingMemory#contextMessages()} back to it; saving that window must
   * not erase them.
   *
   * <p>Each one goes right after the stored turn it followed in the transcript, the nearest earlier
   * turn the window keeps ({@code kept}); one that no kept turn preceded goes first, after any
   * leading system message. Several anchored to one turn keep their stored order. It was placed by
   * a strict {@code createdAt} comparison before, which put a failed turn after every later turn
   * sharing its instant (a fixed clock, two saves in one millisecond), so the transcript misstated
   * the order of the conversation.
   */
  private static List<MemoryMessage> withFailedTurns(
      List<MemoryMessage> transcript,
      List<MemoryMessage> window,
      List<MemoryMessage> failed,
      java.util.Set<MemoryMessage> kept) {
    if (failed.isEmpty()) {
      return window;
    }
    var isFailed = Collections.newSetFromMap(new IdentityHashMap<MemoryMessage, Boolean>());
    isFailed.addAll(failed);
    // The failed turns following each kept stored turn, in stored order; key null = before any.
    var after = new IdentityHashMap<MemoryMessage, List<MemoryMessage>>();
    var leading = new ArrayList<MemoryMessage>();
    MemoryMessage anchor = null;
    for (var message : transcript) {
      if (isFailed.contains(message)) {
        (anchor == null ? leading : after.computeIfAbsent(anchor, k -> new ArrayList<>()))
            .add(message);
      } else if (kept.contains(message)) {
        anchor = message;
      }
    }
    var merged = new ArrayList<MemoryMessage>(window.size() + failed.size());
    var i = 0;
    while (i < window.size() && window.get(i).role() == MemoryMessage.Role.SYSTEM) {
      var message = window.get(i++);
      merged.add(message);
      merged.addAll(after.getOrDefault(message, List.of()));
    }
    merged.addAll(leading);
    for (; i < window.size(); i++) {
      var message = window.get(i);
      merged.add(message);
      merged.addAll(after.getOrDefault(message, List.of()));
    }
    return merged;
  }

  private static String identityOf(MemoryMessage message) {
    return message.role().name() + SEP + message.content();
  }

  /**
   * The session at this scope, or empty if none exists or it has expired. Finding it expired
   * removes it, reporting its staged memories as {@link Discard#EXPIRED}.
   */
  public Optional<WorkingMemory> get(MemoryScope scope, Instant now) {
    Objects.requireNonNull(now, "now");
    var key = keyOf(scope);
    var memory = stored(key);
    if (memory.isEmpty() || !memory.get().isExpiredAt(now)) {
      return memory;
    }
    // Removing an expired session is a write, so it takes the session's lock; but a read never
    // waits for one (a listener reading other sessions must not block on a writer). When another
    // thread holds the lock, the session is reported absent and left for that writer, the next
    // read or the sweep to remove.
    return locked(
            List.of(key),
            false,
            () -> {
              var current = stored(key);
              if (current.isPresent() && current.get().isExpiredAt(now)) {
                expire(key, current.get(), now);
                return Optional.<WorkingMemory>empty();
              }
              return current;
            })
        .map(Ran::value)
        .orElse(Optional.empty());
  }

  public boolean exists(MemoryScope scope, Instant now) {
    return get(scope, now).isPresent();
  }

  /**
   * Discards the session. Its staged memories are reported as {@link Discard#CLEARED}, or as {@link
   * Discard#EXPIRED} when it had already expired at {@code now}.
   */
  public void delete(MemoryScope scope, Instant now) {
    delete(scope, Discard.CLEARED, "cleared", now);
  }

  /**
   * Discards the session for a reason the caller names (#292): a task scope that failed, was
   * abandoned, or was refused by the outcome gate. Its staged memories pass through the same
   * chokepoint as a clear, journalled {@code RETIRED} with {@code why} in the detail, counted under
   * {@code reason} and announced; an already-expired session is still reported as {@link
   * Discard#EXPIRED}, since that is what happened to it first.
   *
   * @param reason why the staged memories are dropped; not {@link Discard#EXPIRED}, which only
   *     expiry reports, nor {@link Discard#OVERWRITTEN}, which only a save reports
   * @param why the human-readable reason, carried into each journal line
   */
  public void delete(MemoryScope scope, Discard reason, String why, Instant now) {
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(why, "why");
    Objects.requireNonNull(now, "now");
    if (reason == Discard.EXPIRED || reason == Discard.OVERWRITTEN) {
      throw new IllegalArgumentException(reason + " is reported by expiry or a save, not a delete");
    }
    var key = keyOf(scope);
    serialized(
        scope,
        () -> {
          var memory = stored(key).orElse(null);
          if (memory == null) {
            return null;
          }
          if (memory.isExpiredAt(now)) {
            expire(key, memory, now);
          } else if (remove(key)) {
            discard(memory.scope(), reason, memory.staged(), why, now);
          }
          return null;
        });
  }

  /**
   * What engine provenance {@code record} states ({@code EngineProvenance}), if any: a system
   * authority, or a key only the engine writes.
   */
  private static java.util.Optional<String> engineProvenanceIn(MemoryRecord record) {
    var authority =
        com.integrallis.memory.api.provenance.WriteAuthority.of(record.metadata())
            .filter(com.integrallis.memory.api.provenance.EngineProvenance::isSystemAuthority);
    if (authority.isPresent()) {
      return java.util.Optional.of("states authority " + authority.get());
    }
    return com.integrallis.memory.api.provenance.EngineProvenance.reservedKeyIn(record.metadata())
        .map(key -> "sets " + key);
  }

  /**
   * Adds one candidate to a live session's staging area (#292), the way extraction stages what it
   * finds: nothing reaches long-term memory until a promotion admits it.
   *
   * <p>A staged record is the caller's, promoted later on the caller's behalf, so it may not state
   * provenance only the engine stamps ({@code EngineProvenance}: a system authority, a reserved
   * key): promotion would otherwise carry it into the store past the secured store's checks.
   *
   * <p>{@code authorship} is who wrote it ({@link
   * com.integrallis.memory.api.provenance.Authorship#of}), recorded on it ({@link
   * #STAGED_BY_PREFIX}, #460) so that promotion attributes it to its writer, whoever promotes it,
   * and author erasure can select it. Empty records no writer: author erasure then refuses the
   * partition while it is staged, since nothing shows whose words it holds.
   *
   * @return the session as stored afterwards
   * @throws IllegalStateException when no live session is stored at {@code session}
   * @throws IllegalArgumentException when the record states engine provenance
   */
  public WorkingMemory stage(
      MemoryScope session, MemoryRecord given, Instant now, Map<String, String> authorship) {
    Objects.requireNonNull(authorship, "authorship");
    var record = written(Objects.requireNonNull(given, "record"));
    if (record.metadata().keySet().stream().anyMatch(key -> key.startsWith(STAGED_BY_PREFIX))) {
      throw new IllegalArgumentException(
          "memory "
              + record.id()
              + " sets "
              + STAGED_BY_PREFIX
              + "*, which only the engine stamps");
    }
    engineProvenanceIn(record)
        .ifPresent(
            what -> {
              throw new IllegalArgumentException(
                  "memory " + record.id() + " " + what + ", which only the engine stamps");
            });
    // Extraction's own record of who said it (#269): promotion turns it into assertedBy, so a
    // caller staging it could state a speaker it may not.
    if (record.metadata().containsKey(EXTRACTED_SPEAKER)) {
      throw new IllegalArgumentException(
          "memory "
              + record.id()
              + " sets "
              + EXTRACTED_SPEAKER
              + ", which only extraction stamps");
    }
    var withWriter = record;
    for (var entry : authorship.entrySet()) {
      withWriter = withWriter.withMetadata(STAGED_BY_PREFIX + entry.getKey(), entry.getValue());
    }
    var stamped = withWriter;
    return serialized(
        session,
        () -> {
          var memory =
              get(session, now)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "no live session "
                                  + session.sessionId().orElse("?")
                                  + " to stage into"));
          var updated = memory.stage(stamped).touched(now);
          write(updated);
          return updated;
        });
  }

  /** Who staged {@code record} ({@link #STAGED_BY_PREFIX}), when the engine recorded it. */
  private static Optional<Map<String, String>> stagedBy(MemoryRecord record) {
    var out = new java.util.LinkedHashMap<String, String>();
    record
        .metadata()
        .forEach(
            (key, value) -> {
              if (key.startsWith(STAGED_BY_PREFIX))
                out.put(key.substring(STAGED_BY_PREFIX.length()), value);
            });
    return out.containsKey(com.integrallis.memory.api.provenance.Authorship.AUTHOR)
        ? Optional.of(Map.copyOf(out))
        : Optional.empty();
  }

  private static MemoryRecord withoutStagedBy(MemoryRecord record) {
    var out = record;
    for (var key : record.metadata().keySet()) {
      if (key.startsWith(STAGED_BY_PREFIX)) out = out.withoutMetadata(key);
    }
    return out;
  }

  /**
   * Moves every staged memory of {@code from} to the end of {@code to}'s staging area and removes
   * {@code from} (#292): how a child task's notes join its parent's. Nothing is dropped, so no
   * discard is reported; the memories are settled later with the parent.
   *
   * @return how many staged memories moved
   * @throws IllegalStateException when either session is not live
   */
  public int moveStaged(MemoryScope from, MemoryScope to, Instant now) {
    return serialized(
        List.of(from, to),
        () -> {
          var source =
              get(from, now)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "no live session " + from.sessionId().orElse("?") + " to move from"));
          var target =
              get(to, now)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "no live session " + to.sessionId().orElse("?") + " to move into"));
          var updated = target;
          // Resolved against the session it was extracted in, now, before that session goes
          // (#531): the target's turns may carry the same ids.
          var moved = movedProvenance(target);
          for (var record : source.staged()) {
            updated = updated.stage(record);
            moved.put(record.id(), provenanceOf(source, record));
          }
          write(updated.touched(now), java.util.Map.of(), null, encodeMoved(moved));
          remove(keyOf(from));
          return source.staged().size();
        });
  }

  /**
   * Removes every session in {@code scope}'s segment that has expired at {@code now}: the path for
   * a session nobody reads again, such as an abandoned task's, whose staged memories would
   * otherwise sit unreported until something happened to look.
   */
  public Sweep expireIdle(MemoryScope scope, Instant now) {
    return sweep(segmentPrefix(scope), now);
  }

  /**
   * Physically removes what deletions left in the session store's durable medium (#317): one
   * rewrite of the whole store, for the erasure purge pass.
   */
  public void compactStore() {
    documents.compact();
  }

  /**
   * Erasure and restore cleanup (#317): deletes every session of {@code scope}'s segment, and every
   * settled task record, stamped with an erasure epoch below {@code epoch}. The same boundary
   * applies to initial deletion, an interrupted erasure and restored copies. Staged removals are
   * counted and announced without journalling their content. Decided by the stamp the store
   * assigned, never by a clock.
   *
   * @return the number of entries deleted
   */
  public int eraseRestored(MemoryScope scope, long epoch) {
    var segment = scope.segment();
    var settledPrefix = SETTLED_KIND + SEP + segment.segmentKey() + SEP;
    return exclusive(
        segment,
        () -> {
          var removed = 0;
          for (var key : documents.keysWithPrefix(segmentPrefix(segment))) {
            boolean gone =
                locked(
                        List.of(key),
                        true,
                        () -> {
                          var stored = documents.get(key).orElse(null);
                          if (stored == null) {
                            return false;
                          }
                          var stamped = decodeStamped(stored);
                          if (stamped.session() < epoch) {
                            if (remove(key)) {
                              announceErasedStaged(
                                  stamped.memory().scope(), stamped.memory().staged());
                              announceSessionGone(stamped.memory().scope());
                              return true;
                            }
                            return false;
                          }
                          // A turn or staged memory below the epoch in a session created at or
                          // above it: removed, every other element keeping its own stamp.
                          var kept = below(stamped, epoch);
                          if (kept != stamped) {
                            documents.put(key, encodeStamped(kept));
                            var erasedStaged = new ArrayList<MemoryRecord>();
                            for (int i = 0; i < stamped.staged().length; i++) {
                              if (stamped.staged()[i] < epoch)
                                erasedStaged.add(stamped.memory().staged().get(i));
                            }
                            announceErasedStaged(stamped.memory().scope(), erasedStaged);
                            return true;
                          }
                          return false;
                        })
                    .orElseThrow()
                    .value();
            if (gone) {
              removed++;
            }
          }
          // Orphaned attachments can outlive a restored session entry. Sweep by segment,
          // retaining uploads made at or after the erasure, including identical fresh uploads.
          removed +=
              deleteAttachments(
                  ATTACHMENT_KIND + SEP + segment.segmentKey() + SEP,
                  stored -> MemoryStore.stampOf(stored) < epoch);
          removed +=
              deleteAttachments(
                  LINKED_ATTACHMENT_KIND + SEP + segment.segmentKey() + SEP,
                  stored -> MemoryStore.stampOf(stored) < epoch);
          if (epoch > 0) {
            removed +=
                deleteAttachments(
                    LEGACY_ATTACHMENT_KIND + SEP + segment.segmentKey() + SEP, stored -> true);
          }
          for (var key : documents.keysWithPrefix(settledPrefix)) {
            var stored = documents.get(key).orElse(null);
            if (stored != null && MemoryStore.stampOf(stored) < epoch) {
              var sessionKey = segmentPrefix(segment) + key.substring(settledPrefix.length());
              locked(List.of(sessionKey), true, () -> documents.delete(key));
              removed++;
            }
          }
          return removed;
        });
  }

  /**
   * The ids of the memories staged in {@code scope}'s partition that {@code author} staged ({@link
   * #STAGED_BY_PREFIX}, #460), of type {@code typeId} when one is given: author erasure selects
   * them with the author's stored records.
   */
  public java.util.Set<String> authoredStaged(
      MemoryScope scope, String author, Optional<String> typeId) {
    Objects.requireNonNull(author, "author");
    Objects.requireNonNull(typeId, "typeId");
    return exclusive(
        scope.segment(),
        () -> {
          var ids = new java.util.HashSet<String>();
          var others = new java.util.HashSet<String>();
          for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
            var memory = decodeStamped(documents.get(key).orElseThrow()).memory();
            for (var record : memory.staged()) {
              var by = stagedBy(record);
              if (by.isPresent()
                  && author.equals(
                      by.get().get(com.integrallis.memory.api.provenance.Authorship.AUTHOR))) {
                // The type it is promoted as (#460 review), not the type it was staged with.
                if (typeId.isEmpty() || typeId.get().equals(categorize(record).typeId()))
                  ids.add(record.id());
              } else {
                others.add(record.id());
              }
            }
          }
          // An id is erased everywhere it is staged: one another writer's memory also carries
          // would take theirs too (#460 review).
          if (!java.util.Collections.disjoint(ids, others)) {
            throw new UnsupportedOperationException(
                "a staged note's id is also staged by another writer");
          }
          return java.util.Set.copyOf(ids);
        });
  }

  /**
   * Every session turn of {@code scope}'s partition stamped as {@code author}'s, whether it is
   * still in the transcript or folded into an engine-traced summary (#460). These are the author's
   * own content even when no record was extracted from them. Sessions that have expired but are
   * still stored are included: their bytes are still on disk. A turn without an author stamp is not
   * attributed to anyone, as a record without one is not.
   *
   * @throws UnsupportedOperationException when a session holding such a turn has no incarnation, so
   *     the turn cannot be named exactly
   */
  public java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>
      authoredTurns(MemoryScope scope, String author) {
    Objects.requireNonNull(author, "author");
    var prefix = TURN_AUTHOR_PREFIX + com.integrallis.memory.api.provenance.Authorship.AUTHOR + ".";
    return exclusive(
        scope.segment(),
        () -> {
          var turns =
              new java.util.HashSet<
                  com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>();
          for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
            var memory = decodeStamped(documents.get(key).orElseThrow()).memory();
            var present = new java.util.HashSet<String>();
            memory.messages().forEach(turn -> present.add(turn.turnId()));
            if (memory.data().containsKey(SessionSummarySources.KEY)) {
              present.addAll(SessionSummarySources.read(memory).orElse(java.util.Set.of()));
            }
            for (var entry : memory.data().entrySet()) {
              if (!entry.getKey().startsWith(prefix) || !author.equals(entry.getValue())) continue;
              var turnId = entry.getKey().substring(prefix.length());
              // Orphaned stamps (their turn already forgotten) name no content.
              if (turnId.isBlank() || !present.contains(turnId)) continue;
              var incarnation = memory.data().get(INCARNATION_KEY);
              if (incarnation == null || incarnation.isBlank()) {
                throw new UnsupportedOperationException(
                    "a session holding this author's turns has no exact incarnation");
              }
              turns.add(
                  new com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn(
                      memory.scope().sessionId().orElseThrow(), incarnation, turnId));
            }
          }
          return java.util.Set.copyOf(turns);
        });
  }

  /**
   * The assistant answers of a partition's user turns (#460), and the user turns whose answer
   * cannot be told.
   *
   * @param of each user turn's answers: the assistant turns linked to it ({@link #REPLY_TO_PREFIX})
   *     and the tool results between them or, unlinked, the assistant turn that unambiguously
   *     follows it with the tool round trip it opens
   * @param unresolved user turns followed by an assistant turn that may or may not answer them
   */
  public record Replies(
      Map<
              com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn,
              java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>>
          of,
      java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn> unresolved) {
    /** No answers and nothing unresolved. */
    public static Replies none() {
      return new Replies(Map.of(), java.util.Set.of());
    }

    public Replies {
      of = Map.copyOf(of);
      unresolved = java.util.Set.copyOf(unresolved);
    }
  }

  /**
   * For every user turn in the transcripts of {@code scope}'s partition, the assistant turns that
   * answer it (#460), which an author erasure removes with the turn, since an answer restates or
   * quotes what it answers. An answer an adapter linked to its question ({@link #REPLY_TO_PREFIX})
   * is that question's, however concurrent requests interleaved. Without a link, the first
   * assistant turn after the user turn and the tool round trip it opens (every tool call and tool
   * result up to the next user turn, ending in the final answer) are its answer only when nothing
   * makes that doubtful: another speaker's (or an unattributed) user turn between them, a tool turn
   * before the first assistant turn, two assistant turns in a row (a partial answer and the final
   * one), a round trip with no final answer held, or a tool result after the next user turn make
   * the user turn unresolved, and author erasure refuses it; so does another question's linked
   * answer standing between them or inside the round trip, and, for a question with linked answers,
   * an unlinked assistant turn before the next user turn or a tool result that does not sit between
   * two of its linked answers. A user turn folded into a summary has no answer here: the summary is
   * retired whole.
   */
  public Replies replies(MemoryScope scope) {
    var stamp = TURN_AUTHOR_PREFIX + com.integrallis.memory.api.provenance.Authorship.AUTHOR + ".";
    return exclusive(
        scope.segment(),
        () -> {
          var of =
              new HashMap<
                  com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn,
                  java.util.Set<
                      com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>>();
          var unresolved =
              new java.util.HashSet<
                  com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>();
          for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
            var memory = decodeStamped(documents.get(key).orElseThrow()).memory();
            var incarnation = memory.data().get(INCARNATION_KEY);
            if (incarnation == null || incarnation.isBlank()) continue;
            var session = memory.scope().sessionId().orElseThrow();
            var turns = memory.messages();
            var ids = new java.util.HashSet<String>();
            turns.forEach(turn -> ids.add(turn.turnId()));
            var linked = new HashMap<String, String>();
            memory
                .data()
                .forEach(
                    (dataKey, value) -> {
                      if (dataKey.startsWith(REPLY_TO_PREFIX))
                        linked.put(dataKey.substring(REPLY_TO_PREFIX.length()), value);
                    });
            java.util.function.Function<
                    String, com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>
                ref =
                    id ->
                        new com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn(
                            session, incarnation, id);
            var asked = new java.util.HashSet<String>();
            linked.forEach(
                (reply, question) -> {
                  if (ids.contains(reply) && ids.contains(question)) {
                    of.computeIfAbsent(ref.apply(question), q -> new java.util.HashSet<>())
                        .add(ref.apply(reply));
                    asked.add(question);
                  }
                });
            // Each tool result binds to the most recent unmatched call with its id (rr3 #861). Ids
            // repeat (a local model numbers each response's calls from zero), so a match is
            // consumed, and one made while two calls with the id are open is ambiguous, as is
            // every later match of that id until none is open.
            var boundTo = new int[turns.size()];
            var ambiguous = new boolean[turns.size()];
            java.util.Arrays.fill(boundTo, -1);
            // Where each call turn's round trip is still open: the last result bound to it, or
            // past the transcript while a call it opened has no result yet.
            var openUntil = new int[turns.size()];
            var open = new HashMap<String, java.util.ArrayDeque<Integer>>();
            var tainted = new java.util.HashSet<String>();
            for (int k = 0; k < turns.size(); k++) {
              var turn = turns.get(k);
              if (turn.role() == MemoryMessage.Role.ASSISTANT) {
                for (var callId : callIdsOf(turn, memory.data()))
                  open.computeIfAbsent(callId, x -> new java.util.ArrayDeque<>()).push(k);
              } else if (turn.role() == MemoryMessage.Role.TOOL) {
                var call = -1;
                for (var callId : callIdsOf(turn, memory.data())) {
                  var waiting = open.get(callId);
                  if (waiting == null || waiting.isEmpty()) {
                    call = -1;
                    break;
                  }
                  if (waiting.size() > 1) tainted.add(callId);
                  if (tainted.contains(callId)) ambiguous[k] = true;
                  var matched = waiting.pop();
                  if (waiting.isEmpty()) tainted.remove(callId);
                  if (call != -1 && call != matched) ambiguous[k] = true;
                  call = matched;
                }
                boundTo[k] = call;
                if (call != -1) openUntil[call] = Math.max(openUntil[call], k);
              }
            }
            for (var stillOpen : open.values())
              for (var call : stillOpen) openUntil[call] = Integer.MAX_VALUE;
            for (int i = 0; i < turns.size(); i++) {
              var question = turns.get(i);
              if (question.role() != MemoryMessage.Role.USER) continue;
              if (asked.contains(question.turnId())) {
                // Linked answers are this question's; an unlinked assistant turn between the
                // question and the next user turn after its last linked answer may be one more of
                // them, or not: undecidable, so refused (rr4, rr6: the last linked answer may come
                // after another speaker's question when requests interleave).
                var lastAnswer = i;
                for (int j = i + 1; j < turns.size(); j++) {
                  if (question.turnId().equals(linked.get(turns.get(j).turnId()))) lastAnswer = j;
                }
                // A tool result is part of the reply when it follows one of this question's linked
                // answers (a tool call) and comes before its last one (the final answer); one after
                // the last linked answer means no final answer is held, and one after anything else
                // may be another request's: both undecidable, so refused (rr #861).
                // With call ids, a tool result is this question's only when it binds to one of the
                // question's own linked calls (rr2, rr3 #861).
                var linkedCalls = new java.util.HashSet<Integer>();
                for (int k = 0; k < turns.size(); k++) {
                  if (question.turnId().equals(linked.get(turns.get(k).turnId())))
                    linkedCalls.add(k);
                }
                var taken = new java.util.HashSet<Integer>();
                var trip = false;
                var decided = true;
                for (int j = i + 1; j < turns.size(); j++) {
                  var next = turns.get(j);
                  if (next.role() == MemoryMessage.Role.USER && j > lastAnswer) break;
                  if (next.role() == MemoryMessage.Role.USER) trip = false;
                  if (next.role() == MemoryMessage.Role.ASSISTANT) {
                    if (!linked.containsKey(next.turnId())) {
                      decided = false;
                      break;
                    }
                    trip = question.turnId().equals(linked.get(next.turnId()));
                  }
                  if (next.role() == MemoryMessage.Role.TOOL) {
                    var own =
                        !ambiguous[j]
                            && (boundTo[j] == -1
                                ? callIdsOf(next, memory.data()).isEmpty()
                                : linkedCalls.contains(boundTo[j]));
                    if (!trip || j > lastAnswer || !own) {
                      decided = false;
                      break;
                    }
                    taken.add(j);
                  }
                }
                // Past the question, a result of its calls it did not take, an ambiguous one, or
                // one bound to no call may be its round trip's.
                for (int k = i + 1; decided && k < turns.size(); k++) {
                  if (turns.get(k).role() != MemoryMessage.Role.TOOL || taken.contains(k)) continue;
                  if (ambiguous[k] || boundTo[k] == -1 || linkedCalls.contains(boundTo[k]))
                    decided = false;
                }
                if (decided) {
                  for (var k : taken)
                    of.get(ref.apply(question.turnId())).add(ref.apply(turns.get(k).turnId()));
                } else {
                  unresolved.add(ref.apply(question.turnId()));
                }
                continue;
              }
              var author = memory.data().get(stamp + question.turnId());
              // An earlier round trip still waiting for a result when this question is asked may
              // be answered by the assistant turns that follow it (rr3 #861): undecidable.
              var doubtful = false;
              for (int k = 0; k < i; k++) if (openUntil[k] > i) doubtful = true;
              for (int j = i + 1; j < turns.size(); j++) {
                var next = turns.get(j);
                if (next.role() == MemoryMessage.Role.ASSISTANT) {
                  if (linked.containsKey(next.turnId())) {
                    // Another question's linked answer stands between this question and any
                    // answer of its own: whether a later assistant turn answers it is undecidable.
                    doubtful = true;
                    continue;
                  }
                  // The reply is this assistant turn and the tool round trip it opens, every tool
                  // call and tool result up to the next user turn, which must end in the final
                  // answer (rr #861). Two assistant turns in a row (a partial answer and the final
                  // one), another question's linked answer inside it, no final answer held, or a
                  // tool result after the next user turn that may be this round trip's make it
                  // undecidable.
                  var reply = new ArrayList<MemoryMessage>(List.of(next));
                  var end = j;
                  var decidable = true;
                  while (end + 1 < turns.size()
                      && turns.get(end + 1).role() != MemoryMessage.Role.USER) {
                    var current = turns.get(end);
                    var after = turns.get(end + 1);
                    // The final answer, an assistant turn that opens no call, ends the round trip
                    // (rr3 #861), unless an id-less result follows it (then it may be a call whose
                    // id was not kept); an assistant turn right after it is a second answer,
                    // undecidable.
                    if (current.role() == MemoryMessage.Role.ASSISTANT
                        && callIdsOf(current, memory.data()).isEmpty()
                        && (after.role() != MemoryMessage.Role.TOOL || boundTo[end + 1] != -1)) {
                      if (after.role() == MemoryMessage.Role.ASSISTANT) decidable = false;
                      break;
                    }
                    if (after.role() == MemoryMessage.Role.ASSISTANT
                        && (current.role() == MemoryMessage.Role.ASSISTANT
                            || linked.containsKey(after.turnId()))) {
                      decidable = false;
                      break;
                    }
                    reply.add(after);
                    end++;
                  }
                  // It must end in a final answer: one that opens a call has its results elsewhere.
                  if (turns.get(end).role() != MemoryMessage.Role.ASSISTANT
                      || !callIdsOf(turns.get(end), memory.data()).isEmpty()) decidable = false;
                  // Tool results bind to calls (rr2, rr3 #861): one in the run must bind to a call
                  // of the run; one with no id in it is this run's only when no earlier question
                  // could have opened it. Past the question, a result of the run's calls outside
                  // it, an ambiguous one, or one bound to no call may be this round trip's.
                  var earlierQuestion = false;
                  for (int k = 0; k < i; k++)
                    if (turns.get(k).role() == MemoryMessage.Role.USER) earlierQuestion = true;
                  for (int k = j; k <= end; k++) {
                    if (turns.get(k).role() != MemoryMessage.Role.TOOL) continue;
                    if (ambiguous[k]
                        || (boundTo[k] == -1
                            ? earlierQuestion || !callIdsOf(turns.get(k), memory.data()).isEmpty()
                            : boundTo[k] < j || boundTo[k] > end)) decidable = false;
                  }
                  for (int k = i + 1; k < turns.size(); k++) {
                    if (turns.get(k).role() != MemoryMessage.Role.TOOL || (k >= j && k <= end))
                      continue;
                    if (ambiguous[k] || boundTo[k] == -1 || (boundTo[k] >= j && boundTo[k] <= end))
                      decidable = false;
                  }
                  if (doubtful || !decidable) {
                    unresolved.add(ref.apply(question.turnId()));
                  } else {
                    var answers =
                        of.computeIfAbsent(
                            ref.apply(question.turnId()), q -> new java.util.HashSet<>());
                    reply.forEach(turn -> answers.add(ref.apply(turn.turnId())));
                  }
                  break;
                }
                if (next.role() == MemoryMessage.Role.TOOL) doubtful = true;
                if (next.role() == MemoryMessage.Role.USER
                    && (author == null
                        || !author.equals(memory.data().get(stamp + next.turnId())))) {
                  doubtful = true;
                }
              }
            }
          }
          return new Replies(of, unresolved);
        });
  }

  /** Validates complete plain-text session coverage before a selected erasure mutates any store. */
  public void requireSelectedErasureSupport(
      MemoryScope scope,
      com.integrallis.memory.api.erasure.ErasureCertificate.Selection selection) {
    exclusive(
        scope.segment(),
        () -> {
          // Every session is checked, whether or not the selection names turns in it: the author's
          // own turns are selected by authorship (authoredTurns), and what a session holds beyond
          // stamped turns and traced summaries has no provenance that would show it is not theirs.
          // Fails closed: a stored key of a kind nobody classified refuses, wherever it is, since
          // nothing says whose content it holds or whether it belongs to this partition.
          for (var key : documents.keysWithPrefix("")) {
            if (MemoryStore.ownsDocumentKey(key)) continue;
            var coverage = selectedErasureCoverageOf(key);
            if (coverage.isEmpty()) {
              throw new UnsupportedOperationException(
                  "the session store holds state of a kind author erasure does not classify");
            }
            if (coverage.get() == SelectedErasureCoverage.REFUSED
                && key.contains(SEP + scope.segmentKey() + SEP)) {
              throw new UnsupportedOperationException(
                  "session attachments or task state require selective-erasure support");
            }
          }
          // A settlement names who settled it (#460); one an earlier build wrote names no one,
          // and its words (a failure reason) may be the author's.
          for (var key : documents.keysWithPrefix(settledPrefixOf(scope))) {
            var value = documents.get(key).orElse(null);
            if (value == null) continue;
            var settled = visibleSettlement(scope, value);
            if (settled.isPresent() && settledBy(settled.get()).isEmpty()) {
              throw new UnsupportedOperationException(
                  "task state with no author stamp (an earlier build's settlement) requires"
                      + " selective-erasure coverage");
            }
          }
          for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
            var memory = decodeStamped(documents.get(key).orElseThrow()).memory();
            requireSelectedSessionCoverage(memory);
            requireSelectedStagingCoverage(memory);
            requireStampedPersonTurns(memory);
            requireHeldToolQuestions(memory);
            var covered = SessionSummarySources.read(memory).orElse(java.util.Set.of());
            for (var ref : selection.sourceTurns()) {
              var count =
                  memory.messages().stream()
                      .filter(turn -> ref.turnId().equals(turn.turnId()))
                      .count();
              if (matchesIncarnation(memory, ref)
                  && (count > 1 || (count == 0 && !covered.contains(ref.turnId())))) {
                throw new UnsupportedOperationException(
                    "selected source turn is missing or ambiguous");
              }
            }
            var summaryTurns = SessionSummarySources.read(memory).orElse(java.util.Set.of());
            for (var ref : selection.sourceTurns()) {
              if (matchesIncarnation(memory, ref)
                  && summaryTurns.contains(ref.turnId())
                  && !selection
                      .author()
                      .equals(
                          memory
                              .data()
                              .get(
                                  turnAuthorKey(
                                      com.integrallis.memory.api.provenance.Authorship.AUTHOR,
                                      ref.turnId()))))
                throw new UnsupportedOperationException(
                    "selected summary source authorship differs");
            }
            for (var turn : memory.messages()) {
              // An assistant turn in the selection is the reply to a selected user turn.
              if (turn.role() == MemoryMessage.Role.USER
                  && matchesTurn(memory, turn, selection.sourceTurns())) {
                var author =
                    memory
                        .data()
                        .get(
                            turnAuthorKey(
                                com.integrallis.memory.api.provenance.Authorship.AUTHOR,
                                turn.turnId()));
                if (!selection.author().equals(author))
                  throw new UnsupportedOperationException(
                      "selected turn authorship is unknown or belongs to another author");
              }
            }
          }
          return null;
        });
  }

  /** The classification of the kind {@code key} is stored under, empty when it has none. */
  static Optional<SelectedErasureCoverage> selectedErasureCoverageOf(String key) {
    for (var entry : SELECTED_ERASURE_COVERAGE.entrySet()) {
      if (key.equals(entry.getKey()) || key.startsWith(entry.getKey() + SEP)) {
        return Optional.of(entry.getValue());
      }
    }
    return Optional.empty();
  }

  /**
   * An author erasure is refused while a transcript holds a tool result with no user turn before it
   * (rr #861): the rest of a tool round trip whose question is gone (a window the application saved
   * shorter dropped it). It answers someone's request and may carry their words, but whose request
   * can no longer be shown, so no certificate may say that person's words are gone.
   */
  private static void requireHeldToolQuestions(WorkingMemory memory) {
    for (var turn : memory.messages()) {
      if (turn.role() == MemoryMessage.Role.USER) return;
      if (turn.role() == MemoryMessage.Role.TOOL) {
        throw new UnsupportedOperationException(
            "the partition holds a tool round trip whose question is no longer held; whose request"
                + " it answers is unknown");
      }
    }
  }

  /**
   * Owner decision (#460): an author erasure is refused while the partition holds a person's turn
   * with no author stamp, raw or folded into a traced summary, so a certificate never says complete
   * while that person's words may remain. A folded turn's role is no longer known, so every
   * unstamped folded turn counts.
   */
  private static void requireStampedPersonTurns(WorkingMemory memory) {
    var stamp = TURN_AUTHOR_PREFIX + com.integrallis.memory.api.provenance.Authorship.AUTHOR + ".";
    for (var turn : memory.messages()) {
      if (turn.role() == MemoryMessage.Role.USER
          && memory.data().get(stamp + turn.turnId()) == null) {
        throw new UnsupportedOperationException(
            "the partition holds user turns with no author stamp; whose words they are is unknown");
      }
    }
    if (memory.data().containsKey(SessionSummarySources.KEY)) {
      for (var turnId : SessionSummarySources.read(memory).orElse(java.util.Set.of())) {
        if (memory.data().get(stamp + turnId) == null) {
          throw new UnsupportedOperationException(
              "a session summary folds turns with no author stamp; whose words they are is"
                  + " unknown");
        }
      }
    }
  }

  /**
   * Extraction stamps EXTRACTED_SPEAKER even when attribution is disabled. stage() refuses callers
   * stating it; save/update require the exact existing record, so it also binds EXTRACTED_FROM.
   * Unknown staging stays unsupported; source references alone are caller-assertable.
   */
  private static void requireSelectedStagingCoverage(WorkingMemory memory) {
    if (memory.staged().isEmpty()) return;
    var sources = new java.util.HashMap<String, Integer>();
    memory.messages().forEach(turn -> sources.merge(turnKey(turn), 1, Integer::sum));
    SessionSummarySources.read(memory)
        .orElse(java.util.Set.of())
        .forEach(id -> sources.merge(turnKey(id), 1, Integer::sum));
    var seenIds = new java.util.HashSet<String>();
    for (var record : memory.staged()) {
      if (!seenIds.add(record.id())) {
        throw new UnsupportedOperationException("staged source coverage is not engine-owned");
      }
      if (!record.metadata().containsKey(EXTRACTED_SPEAKER)) {
        // A note its writer staged (#460): selected by its writer, not by source turns.
        if (!record.metadata().containsKey(EXTRACTED_FROM) && stagedBy(record).isPresent())
          continue;
        throw new UnsupportedOperationException("staged source coverage is not engine-owned");
      }
      var encoded = record.metadata().get(EXTRACTED_FROM);
      if (!record.scope().equals(memory.scope()) || encoded == null || encoded.isEmpty()) {
        throw new UnsupportedOperationException(
            "staged record has no exact in-session source coverage");
      }
      var seen = new java.util.HashSet<String>();
      for (var key : encoded.split(",", -1)) {
        if (sources.getOrDefault(key, 0) != 1 || !seen.add(key)) {
          throw new UnsupportedOperationException(
              "staged source turn is missing, malformed or ambiguous");
        }
      }
    }
  }

  /**
   * Refuses, naming why (#460), a session holding content no author can be told for: a summary the
   * caller wrote (only compaction's summaries name their source turns), or session data the engine
   * does not classify. Turn data an adapter registered ({@link #registerTurnData}) is its turn's
   * while that turn is held, and leaves with it.
   */
  private void requireSelectedSessionCoverage(WorkingMemory memory) {
    var summarySources = SessionSummarySources.read(memory);
    if (memory.summary().filter(value -> !value.isBlank()).isPresent()
        && summarySources.isEmpty()) {
      throw new UnsupportedOperationException(
          "opaque session summary or data requires selective-erasure coverage: a caller-written"
              + " summary names no source turns");
    }
    var held = new java.util.HashSet<String>();
    memory.messages().forEach(turn -> held.add(turn.turnId()));
    if (memory.data().entrySet().stream()
        .anyMatch(
            entry ->
                !isCoveredSessionMetadata(entry.getKey(), entry.getValue())
                    && !isStructural(entry.getKey(), entry.getValue())
                    && !isHeldTurnData(entry.getKey(), held))) {
      throw new UnsupportedOperationException(
          "opaque session summary or data requires selective-erasure coverage: session data the"
              + " engine does not classify names no author");
    }
  }

  /** Whether {@code key} is registered turn data ({@link #registerTurnData}) for a held turn. */
  private boolean isHeldTurnData(String key, java.util.Set<String> held) {
    for (var prefix : turnDataPrefixes) {
      if (key.startsWith(prefix) && held.contains(key.substring(prefix.length()))) return true;
    }
    return false;
  }

  private static boolean isCoveredSessionMetadata(String key, String value) {
    if (key.equals(INCARNATION_KEY) || key.equals(SessionSummarySources.KEY)) return true;
    if (key.equals(WorkingMemory.RETIRED_KEY)) {
      try {
        Instant.parse(value);
        return true;
      } catch (java.time.format.DateTimeParseException invalid) {
        return false;
      }
    }
    if (key.equals(WorkingMemory.ID_SEQUENCE_KEY)) {
      try {
        return Long.parseLong(value) >= 0;
      } catch (NumberFormatException invalid) {
        return false;
      }
    }
    // A reply link (#460) names two turns and holds no content.
    if (key.startsWith(REPLY_TO_PREFIX)) {
      return !key.substring(REPLY_TO_PREFIX.length()).isBlank() && !value.isBlank();
    }
    // A hidden-turn mark (#349) names a turn and holds no content.
    if (key.startsWith(WorkingMemory.HIDDEN_PREFIX)) {
      return "1".equals(value) && !key.substring(WorkingMemory.HIDDEN_PREFIX.length()).isBlank();
    }
    if (key.startsWith(TURN_TRUST_PREFIX)) {
      return !key.substring(TURN_TRUST_PREFIX.length()).isBlank()
          && java.util.Arrays.stream(com.integrallis.memory.api.provenance.Trust.values())
              .anyMatch(level -> level.declared().equals(value));
    }
    return com.integrallis.memory.api.provenance.Authorship.KEYS.stream()
        .map(authorKey -> TURN_AUTHOR_PREFIX + authorKey + ".")
        .anyMatch(prefix -> key.startsWith(prefix) && !key.substring(prefix.length()).isBlank());
  }

  private static boolean matchesIncarnation(
      WorkingMemory memory, com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn ref) {
    return memory.scope().sessionId().filter(ref.sessionId()::equals).isPresent()
        && ref.incarnation().equals(memory.data().get(INCARNATION_KEY));
  }

  private static boolean matchesTurn(
      WorkingMemory memory,
      MemoryMessage turn,
      java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn> refs) {
    return refs.stream()
        .anyMatch(ref -> matchesIncarnation(memory, ref) && ref.turnId().equals(turn.turnId()));
  }

  private java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>
      observedErasedTurns(WorkingMemory memory) {
    var refs = longTerm.selectedSourceTurns(memory.scope());
    var observed =
        new java.util.HashSet<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>();
    for (var ref : refs) {
      if (matchesIncarnation(memory, ref)
          && (SessionSummarySources.read(memory).orElse(java.util.Set.of()).contains(ref.turnId())
              || memory.messages().stream().anyMatch(turn -> ref.turnId().equals(turn.turnId()))
              || memory.data().containsKey(TURN_TRUST_PREFIX + ref.turnId())
              || com.integrallis.memory.api.provenance.Authorship.KEYS.stream()
                  .anyMatch(key -> memory.data().containsKey(turnAuthorKey(key, ref.turnId())))))
        observed.add(ref);
    }
    return java.util.Set.copyOf(observed);
  }

  private java.util.Set<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>
      erasedTurnsForSession(MemoryScope session) {
    return longTerm.selectedSourceTurns(session).stream()
        .filter(ref -> session.sessionId().filter(ref.sessionId()::equals).isPresent())
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private void refuseUnattributedRestoredAttachments(MemoryScope segment) {
    var selected = longTerm.selectedSourceTurns(segment);
    for (var sessionId :
        selected.stream()
            .map(com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn::sessionId)
            .distinct()
            .toList()) {
      var scope = segment.withSession(sessionId);
      if (!documents.keysWithPrefix(attachmentPrefix(scope)).isEmpty()
          || !documents.keysWithPrefix(attachmentPrefix(scope, LEGACY_ATTACHMENT_KIND)).isEmpty()) {
        longTerm.rememberErasedSourceTurns(segment, erasedTurnsForSession(scope));
        throw new UnsupportedOperationException(
            "restored attachments have no exact source-turn provenance");
      }
    }
  }

  private void observeStoredSourceTurns(MemoryScope scope) {
    if (longTerm.selectedSourceTurns(scope).isEmpty()) return;
    var observed =
        new java.util.HashSet<com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn>();
    for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
      var memory = decodeStamped(documents.get(key).orElseThrow()).memory();
      observed.addAll(observedErasedTurns(memory));
    }
    longTerm.rememberErasedSourceTurns(scope, observed);
  }

  private Stamped withoutSelectedTurns(Stamped stamped) {
    var memory = stamped.memory();
    var refs = longTerm.selectedSourceTurns(memory.scope());
    if (refs.stream().noneMatch(ref -> matchesIncarnation(memory, ref))) return stamped;
    // An opaque restored summary may restate an erased turn even when the turn was compacted.
    // Refuse access instead of releasing text whose provenance cannot be checked.
    try {
      requireSelectedSessionCoverage(memory);
      requireSelectedStagingCoverage(memory);
    } catch (UnsupportedOperationException unsupported) {
      longTerm.rememberErasedSourceTurns(
          memory.scope(),
          refs.stream()
              .filter(ref -> matchesIncarnation(memory, ref))
              .collect(java.util.stream.Collectors.toSet()));
      throw unsupported;
    }
    var messages = new ArrayList<MemoryMessage>();
    var stamps = new ArrayList<Long>();
    var removed =
        refs.stream()
            .filter(ref -> matchesIncarnation(memory, ref))
            .map(com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn::turnId)
            .collect(java.util.stream.Collectors.toSet());
    for (int i = 0; i < memory.messages().size(); i++) {
      var turn = memory.messages().get(i);
      if (!removed.contains(turn.turnId())) {
        messages.add(turn);
        stamps.add(stamped.turns()[i]);
      }
    }
    var data = new java.util.LinkedHashMap<>(memory.data());
    for (var id : removed) {
      data.remove(TURN_TRUST_PREFIX + id);
      data.remove(REPLY_TO_PREFIX + id);
      // What an adapter keeps about the turn (its content parts, its tool calls) goes with it.
      for (var prefix : turnDataPrefixes) data.remove(prefix + id);
      data.remove(WorkingMemory.HIDDEN_PREFIX + id);
      for (var authorKey : com.integrallis.memory.api.provenance.Authorship.KEYS)
        data.remove(turnAuthorKey(authorKey, id));
    }
    var summary = memory.summary();
    if (!java.util.Collections.disjoint(
        removed, SessionSummarySources.read(memory).orElse(java.util.Set.of()))) {
      summary = Optional.empty();
      data.remove(SessionSummarySources.KEY);
    }
    if (messages.size() == stamped.turns().length
        && data.equals(memory.data())
        && summary.equals(memory.summary())) return stamped;
    var filtered =
        new WorkingMemory(
            memory.scope(),
            messages,
            summary,
            memory.staged(),
            data,
            memory.maxTokens(),
            memory.ttl(),
            memory.createdAt(),
            memory.lastAccessedAt());
    return new Stamped(
        stamped.session(),
        filtered,
        stamps.stream().mapToLong(Long::longValue).toArray(),
        stamped.staged());
  }

  /**
   * Reapplies an erasure to restored session data. Selected-record erasure removes only staged
   * copies of permanently erased IDs and their derivatives; unrelated turns and candidates stay.
   */
  public int eraseRestored(com.integrallis.memory.api.erasure.ErasureCertificate erasure) {
    if (erasure.selection().isEmpty()) {
      return eraseRestored(erasure.segment(), erasure.segmentEpoch());
    }
    return exclusive(
        erasure.segment(),
        () -> {
          var settledRemoved = 0;
          for (var key : documents.keysWithPrefix(settledPrefixOf(erasure.segment()))) {
            var value = documents.get(key).orElse(null);
            if (value == null) continue;
            WorkingMemory settled;
            try {
              settled = SettledSessionState.decode(MemoryStore.unstamped(value)).memory();
            } catch (RuntimeException invalid) {
              visibleSettlement(erasure.segment(), value); // refuses, naming why
              continue;
            }
            if (settledBy(settled).isEmpty()) {
              visibleSettlement(erasure.segment(), value); // an earlier build's: checked as before
              continue;
            }
            // A settlement its author's later erasure hides (#460) is deleted, restored or not.
            if (MemoryStore.stampOf(value) >= longTerm.erasureEpoch(erasure.segment())
                && settlementErased(erasure.segment(), settled)
                && documents.delete(key)) settledRemoved++;
          }
          refuseUnattributedRestoredAttachments(erasure.segment());
          observeStoredSourceTurns(erasure.segment());
          longTerm.rememberErasedCopies(erasure.segment(), storedStaged(erasure.segment()));
          var ids =
              longTerm
                  .erasureLedger()
                  .find(erasure.segment().tenantId(), erasure.requestId())
                  .orElse(erasure)
                  .selection()
                  .orElseThrow()
                  .allRecordIds();
          int removed = 0;
          for (var key : documents.keysWithPrefix(segmentPrefix(erasure.segment()))) {
            removed +=
                locked(
                        List.of(key),
                        true,
                        () -> {
                          var value = documents.get(key).orElse(null);
                          if (value == null) return 0;
                          var stored = decodeStamped(value);
                          var kept =
                              withoutSelectedTurns(
                                  withoutSelected(
                                      stored,
                                      record -> MemoryStore.selectedSourcesLive(record, ids)));
                          if (stored == kept) return 0;
                          documents.put(key, encodeStamped(kept));
                          return stored.memory().staged().size()
                              - kept.memory().staged().size()
                              + stored.memory().messages().size()
                              - kept.memory().messages().size();
                        })
                    .orElseThrow()
                    .value();
          }
          return removed + settledRemoved + pruneLinkedAttachments(erasure.segment());
        });
  }

  /**
   * Drops, from each linked attachment of {@code segment}, the links to turns its session no longer
   * holds (erased, or gone from it), and deletes an attachment no held turn links (#460). One
   * linked only to turns nobody holds is unreachable, since what referred to it went with its turn,
   * and whose it was can no longer be shown; it goes rather than outlive an erasure.
   */
  private int pruneLinkedAttachments(MemoryScope segment) {
    var removed = 0;
    var prefix = LINKED_ATTACHMENT_KIND + SEP + segment.segmentKey() + SEP;
    for (var key : documents.keysWithPrefix(prefix)) {
      var rest = key.substring(prefix.length());
      var split = rest.lastIndexOf(SEP);
      if (split <= 0) continue;
      var session = segment.withSession(rest.substring(0, split));
      var gone =
          serialized(
              session,
              () -> {
                var stored = documents.get(key).orElse(null);
                if (stored == null) return false;
                var held = heldTurns(session);
                var links = new java.util.LinkedHashSet<>(linkedTurns(stored));
                if (!links.retainAll(held)) return false;
                if (links.isEmpty()) return documents.delete(key);
                documents.put(
                    key,
                    MemoryStore.stamp(
                        MemoryStore.stampOf(stored), linkedValue(links, linkedContent(stored))));
                return false;
              });
      if (gone) removed++;
    }
    return removed;
  }

  /** The turns {@code session} holds as reads see it: its transcript and its summary's sources. */
  private java.util.Set<String> heldTurns(MemoryScope session) {
    var held = new java.util.HashSet<String>();
    documents
        .get(keyOf(session))
        .map(WorkingMemorySessions::decodeStamped)
        .flatMap(this::visible)
        .ifPresent(
            memory -> {
              memory.messages().forEach(turn -> held.add(turn.turnId()));
              held.addAll(SessionSummarySources.read(memory).orElse(java.util.Set.of()));
            });
    return held;
  }

  /** A linked attachment's stored value without its stamp: its links, a newline, its content. */
  private static String linkedValue(java.util.Set<String> turns, String content) {
    var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
    var links = new java.util.StringJoiner(",");
    for (var turn : turns)
      links.add(encoder.encodeToString(turn.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    return links + "\n" + content;
  }

  /** The turns a stored linked attachment names. */
  private static java.util.Set<String> linkedTurns(String stored) {
    var value = MemoryStore.unstamped(stored);
    var header = value.substring(0, value.indexOf('\n'));
    var turns = new java.util.LinkedHashSet<String>();
    var decoder = java.util.Base64.getUrlDecoder();
    if (!header.isEmpty())
      for (var link : header.split(",", -1))
        turns.add(new String(decoder.decode(link), java.nio.charset.StandardCharsets.UTF_8));
    return turns;
  }

  /** A stored linked attachment's content. */
  private static String linkedContent(String stored) {
    var value = MemoryStore.unstamped(stored);
    return value.substring(value.indexOf('\n') + 1);
  }

  /** As {@link #expireIdle(MemoryScope, Instant)}, over every segment in the store. */
  public Sweep expireIdle(Instant now) {
    return sweep(KEY_KIND + SEP, now);
  }

  /**
   * How many live sessions this instance re-saved without a store TTL when it opened the store: an
   * earlier build's sessions, migrated once (see {@link #migrateStoreTtls}). Zero once a store has
   * been migrated.
   */
  int storeTtlSessionsResaved() {
    return storeTtlSessionsResaved;
  }

  /**
   * Re-saves every live session without a store TTL, once per store (#294 follow-up). The build
   * before #294 wrote each session with {@code documents.put(key, value, memory.ttl())}, so a
   * session it left in a durable store would still be hidden by the store at that TTL, unreported.
   *
   * <p>The {@link DocumentStore} interface cannot say whether an entry carries a TTL; it can list
   * the live keys and read their values, and {@code put(key, value)} replaces an entry with one
   * that never expires. Re-saving the stored value unchanged is correct for every live session, TTL
   * or not, so nothing is guessed; a marker entry makes it run once, so later opens append nothing.
   * A session whose store TTL had already lapsed is hidden by the store and cannot be seen here.
   */
  private int migrateStoreTtls() {
    if (documents.contains(MIGRATION_MARKER)) {
      return 0;
    }
    var resaved = 0;
    for (var key : documents.keysWithPrefix(KEY_KIND + SEP)) {
      var value = documents.get(key);
      if (value.isPresent()) {
        documents.put(key, value.get());
        resaved++;
      }
    }
    documents.put(MIGRATION_MARKER, "resaved " + resaved + " live sessions without a store TTL");
    if (resaved > 0) {
      System.getLogger(WorkingMemorySessions.class.getName())
          .log(
              System.Logger.Level.INFO,
              "re-saved {0} working-memory sessions an earlier build wrote with a store TTL, so"
                  + " their expiry is observed (#294)",
              resaved);
    }
    return resaved;
  }

  /** What has been dropped without promotion since this instance started. */
  public Discards discards() {
    return new Discards(
        sessionsExpired.get(),
        stagedExpired.get(),
        stagedCleared.get(),
        stagedOverwritten.get(),
        stagedFailed.get(),
        stagedAbandoned.get(),
        stagedUnverified.get(),
        stagedErased.get(),
        stagedFailedTurn.get(),
        stagedHiddenTurn.get(),
        stagedForgottenTurn.get());
  }

  private Sweep sweep(String prefix, Instant now) {
    Objects.requireNonNull(now, "now");
    var sessionCount = 0;
    var stagedCount = 0;
    for (var key : documents.keysWithPrefix(prefix)) {
      int expired =
          locked(
                  List.of(key),
                  true,
                  () -> {
                    var memory = stored(key).orElse(null);
                    return memory != null && memory.isExpiredAt(now) && expire(key, memory, now)
                        ? memory.staged().size()
                        : -1;
                  })
              .orElseThrow()
              .value();
      if (expired >= 0) {
        sessionCount++;
        stagedCount += expired;
      }
    }
    return new Sweep(sessionCount, stagedCount);
  }

  /**
   * The one way an expired session leaves: removed, counted, its staged memories reported. Only the
   * caller whose delete removed the entry reports it, so two readers finding the same expired
   * session report it once.
   *
   * @return whether this call removed it
   */
  private boolean expire(String key, WorkingMemory memory, Instant now) {
    if (!remove(key)) {
      return false;
    }
    sessionsExpired.incrementAndGet();
    discard(
        memory.scope(),
        Discard.EXPIRED,
        memory.staged(),
        "expired after " + memory.ttl() + " idle",
        now);
    return true;
  }

  /** Journals, counts and announces staged memories dropped unpromoted; nothing when none were. */
  private void discard(
      MemoryScope session, Discard reason, List<MemoryRecord> dropped, String why, Instant now) {
    if (reason != Discard.OVERWRITTEN
        && reason != Discard.FAILED_TURN
        && reason != Discard.HIDDEN_TURN
        && reason != Discard.FORGOTTEN_TURN) {
      // The session itself is gone (cleared, expired, erased, or a task's scope ended): so are its
      // attachments.
      deleteAttachments(attachmentPrefix(session), stored -> true);
      deleteAttachments(attachmentPrefix(session, LEGACY_ATTACHMENT_KIND), stored -> true);
      deleteAttachments(attachmentPrefix(session, LINKED_ATTACHMENT_KIND), stored -> true);
      announceSessionGone(session);
    }
    if (dropped.isEmpty()) {
      return;
    }
    var detail =
        "staged in session "
            + session.sessionId().orElseThrow()
            + ", dropped unpromoted: "
            + why
            + " ("
            + dropped.size()
            + " staged)";
    // An erasure journals nothing per memory: its EXCISED line is the only one it leaves (#300).
    if (reason != Discard.ERASED) {
      for (var record : dropped) {
        longTerm.journalStagedDiscarded(record, detail, now);
      }
    }
    var counter =
        switch (reason) {
          case EXPIRED -> stagedExpired;
          case CLEARED -> stagedCleared;
          case OVERWRITTEN -> stagedOverwritten;
          case FAILED -> stagedFailed;
          case ABANDONED -> stagedAbandoned;
          case UNVERIFIED -> stagedUnverified;
          case ERASED -> stagedErased;
          case FAILED_TURN -> stagedFailedTurn;
          case HIDDEN_TURN -> stagedHiddenTurn;
          case FORGOTTEN_TURN -> stagedForgottenTurn;
        };
    counter.addAndGet(dropped.size());
    var announced = List.copyOf(dropped);
    announce(() -> listener.stagedDiscarded(session, reason, announced));
  }

  /**
   * Keeps a record of how a session ended, for {@code keep} after it is removed: what a task's
   * status reads once the task has settled and its session is gone. {@code record} names the
   * session by its scope and says what happened in its data; it holds no messages to keep and no
   * staged memories.
   *
   * <p>This record is written with a store TTL, which #294 ruled out for sessions only because a
   * lapse hid their staged memories unobserved. It holds none, and what it says is also in the
   * journal's settlement line, so when it lapses nothing is lost that is not recorded elsewhere.
   *
   * <p>Call it inside {@link #serialized} on the session, in the same step that removes the
   * session, so that a reader holding the session's lock sees the session or its record, never
   * neither.
   *
   * <p>{@code authorship} is who settled it ({@link
   * com.integrallis.memory.api.provenance.Authorship#of}): what the record says in words (a failure
   * reason) is theirs. It is recorded on it (#460), so that an author erasure of that principal,
   * made after the record was written, hides and deletes it, and one made before does not. Empty
   * records no one: author erasure then refuses the partition while it is kept.
   *
   * @throws IllegalArgumentException when {@code record} holds messages or staged memories, or
   *     states the engine's own keys
   * @throws IllegalStateException when the calling thread does not hold the session's lock
   */
  public void recordSettled(WorkingMemory record, Duration keep, Map<String, String> authorship) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(keep, "keep");
    Objects.requireNonNull(authorship, "authorship");
    if (!record.messages().isEmpty() || !record.staged().isEmpty()) {
      throw new IllegalArgumentException(
          "a settlement record holds no messages and no staged memories");
    }
    if (record.data().keySet().stream()
        .anyMatch(key -> key.startsWith(SETTLED_BY_PREFIX) || key.equals(SETTLED_PRIOR_KEY))) {
      throw new IllegalArgumentException("a settlement record states keys only the engine stamps");
    }
    requireLocked(keyOf(record.scope()));
    var existing = documents.get(settledKeyOf(record.scope()));
    existing.ifPresent(value -> visibleSettlement(record.scope(), value));
    var stamped = record;
    for (var entry : authorship.entrySet()) {
      stamped = stamped.withData(SETTLED_BY_PREFIX + entry.getKey(), entry.getValue());
    }
    var settler = authorship.get(com.integrallis.memory.api.provenance.Authorship.AUTHOR);
    if (settler != null) {
      var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
      var prior = new java.util.StringJoiner(",");
      for (var requestId : longTerm.selectedErasuresOf(record.scope(), settler))
        prior.add(
            encoder.encodeToString(requestId.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      stamped = stamped.withData(SETTLED_PRIOR_KEY, prior.toString());
    }
    var generation = longTerm.selectedErasureGeneration(record.scope());
    documents.put(
        settledKeyOf(record.scope()),
        MemoryStore.stamp(
            longTerm.erasureEpoch(record.scope()), SettledSessionState.encode(generation, stamped)),
        keep);
  }

  /** Who settled {@code record} ({@link #SETTLED_BY_PREFIX}), when the engine recorded it. */
  private static Optional<String> settledBy(WorkingMemory record) {
    return Optional.ofNullable(
        record
            .data()
            .get(SETTLED_BY_PREFIX + com.integrallis.memory.api.provenance.Authorship.AUTHOR));
  }

  /**
   * Whether an author erasure of the one who settled {@code record} was made after it was written:
   * it is then erased, restored copies included.
   */
  private boolean settlementErased(MemoryScope scope, WorkingMemory record) {
    var author = settledBy(record);
    if (author.isEmpty()) return false;
    var encoded = record.data().get(SETTLED_PRIOR_KEY);
    if (encoded == null) {
      throw new UnsupportedOperationException(
          "stored task state has no verified selected-erasure coverage");
    }
    var prior = new java.util.HashSet<String>();
    try {
      var decoder = java.util.Base64.getUrlDecoder();
      if (!encoded.isEmpty())
        for (var one : encoded.split(",", -1))
          prior.add(new String(decoder.decode(one), java.nio.charset.StandardCharsets.UTF_8));
    } catch (IllegalArgumentException invalid) {
      throw new UnsupportedOperationException(
          "stored task state has no verified selected-erasure coverage", invalid);
    }
    return !prior.containsAll(longTerm.selectedErasuresOf(scope, author.get()));
  }

  /** The record {@link #recordSettled} kept for the session at {@code scope}, while it is kept. */
  public Optional<WorkingMemory> settled(MemoryScope scope) {
    // A parent's status reads its children while holding the parent lock. Like get(), read the
    // immutable document snapshot without taking another session stripe (which could invert it).
    return documents.get(settledKeyOf(scope)).flatMap(value -> visibleSettlement(scope, value));
  }

  private Optional<WorkingMemory> visibleSettlement(MemoryScope scope, String value) {
    if (MemoryStore.stampOf(value) < longTerm.erasureEpoch(scope)) return Optional.empty();
    try {
      var state = SettledSessionState.decode(MemoryStore.unstamped(value));
      if (!state.memory().scope().segment().equals(scope.segment())
          || (scope.sessionId().isPresent()
              && !scope.sessionId().equals(state.memory().scope().sessionId()))) {
        throw new UnsupportedOperationException(
            "restored task state has no exact selected-source provenance");
      }
      if (settledBy(state.memory()).isPresent()) {
        // Stamped with who settled it (#460): hidden, and its purge reopened, once an erasure of
        // that author made after it is in the ledger; any other erasure leaves it readable.
        if (settlementErased(scope, state.memory())) {
          longTerm.reopenSelectionsOf(scope, settledBy(state.memory()).orElseThrow());
          return Optional.empty();
        }
        return Optional.of(state.memory());
      }
      if (state.generation() != longTerm.selectedErasureGeneration(scope)) {
        throw new UnsupportedOperationException(
            "restored task state has no exact selected-source provenance");
      }
      return Optional.of(state.memory());
    } catch (RuntimeException invalid) {
      longTerm.rememberUnattributedRestoredState(scope);
      throw new UnsupportedOperationException(
          "stored task state has no verified selected-erasure coverage", invalid);
    }
  }

  private static String settledPrefixOf(MemoryScope scope) {
    return SETTLED_KIND + SEP + scope.segmentKey() + SEP;
  }

  private static String settledKeyOf(MemoryScope scope) {
    keyOf(scope); // the same requirement: a session id
    return SETTLED_KIND + SEP + scope.segmentKey() + SEP + scope.sessionId().orElseThrow();
  }

  /**
   * The stored session, expired or not, as every read sees it (#317): a session created under an
   * erasure epoch below its segment's current one reads as absent, and a turn or staged memory
   * stamped below it is left out.
   */
  private Optional<WorkingMemory> stored(String key) {
    return documents.get(key).map(WorkingMemorySessions::decodeStamped).flatMap(this::visible);
  }

  /**
   * Writes the session with no store TTL: expiry is this class's, so that it is observed (#294).
   * The internal paths use this directly; each either keeps the staging area or accounts for it.
   *
   * <p>Stamped per element (#317): the session keeps the epoch it was created under, and each turn
   * and staged memory the epoch it was first written under, however often the session is rewritten.
   * Only a new element takes the segment's current epoch, so a rewrite can never lift content
   * written before an erasure above the erasure's epoch.
   */
  private void write(WorkingMemory memory) {
    write(memory, java.util.Map.of());
  }

  /**
   * As {@link #write(WorkingMemory)}, recording {@code turnAuthors} ({@link #TURN_AUTHOR_PREFIX}
   * keys of turns just appended) beside what is already recorded; the session as stored.
   */
  WorkingMemory writeAuthored(WorkingMemory memory, Map<String, String> turnAuthors) {
    return write(memory, java.util.Map.of(), null, null, turnAuthors);
  }

  /**
   * The lowest stamp among the stored turns of {@code scope}'s session that are among {@code
   * turns}; the segment's current epoch when none is found. Called holding the session's lock.
   */
  private long offeredTurnsEpoch(MemoryScope scope, List<MemoryMessage> turns) {
    var epoch = longTerm.erasureEpoch(scope);
    var stored = documents.get(keyOf(scope)).orElse(null);
    if (stored == null) {
      return epoch;
    }
    var offered = new java.util.HashSet<String>();
    turns.forEach(turn -> offered.add(turnIdentityOf(turn)));
    var stamped = decodeStamped(stored);
    var messages = stamped.memory().messages();
    for (int i = 0; i < messages.size(); i++) {
      if (offered.contains(turnIdentityOf(messages.get(i)))) {
        epoch = Math.min(epoch, stamped.turns()[i]);
      }
    }
    return epoch;
  }

  /**
   * As {@link #write(WorkingMemory)}, with {@code newStaged} giving the stamp of a staged record
   * not stored before, by id, where the default (the current epoch) would be too high: a record
   * extracted from turns takes theirs.
   */
  private void write(WorkingMemory memory, java.util.Map<String, Long> newStaged) {
    write(memory, newStaged, null);
  }

  /**
   * As {@link #write(WorkingMemory, java.util.Map)}, with {@code forgotten}, when not null, as the
   * session's new {@link #FORGOTTEN_TURNS_KEY}. The engine's own session data is never taken from
   * {@code memory}: {@link #INCARNATION_KEY} is the stored session's, or a new one for a new
   * session, and {@link #FORGOTTEN_TURNS_KEY} the stored session's unless {@code forgotten}
   * replaces it, so a caller's save can neither join another incarnation nor mark a turn forgotten.
   */
  private void write(
      WorkingMemory memory, java.util.Map<String, Long> newStaged, String forgotten) {
    write(memory, newStaged, forgotten, null);
  }

  /**
   * As {@link #write(WorkingMemory, java.util.Map, String)}, with {@code moved}, when not null, as
   * the session's new {@link #MOVED_PROVENANCE_KEY}.
   */
  private void write(
      WorkingMemory memory, java.util.Map<String, Long> newStaged, String forgotten, String moved) {
    write(memory, newStaged, forgotten, moved, Map.of());
  }

  /**
   * As {@link #write(WorkingMemory, java.util.Map, String, String)}, with {@code turnAuthors} as
   * the only {@link #TURN_AUTHOR_PREFIX} keys added to what the stored session records.
   *
   * @return the session as stored
   */
  private WorkingMemory write(
      WorkingMemory memory,
      java.util.Map<String, Long> newStaged,
      String forgotten,
      String moved,
      Map<String, String> turnAuthors) {
    return write(memory, newStaged, forgotten, moved, turnAuthors, null);
  }

  private WorkingMemory write(
      WorkingMemory memory,
      java.util.Map<String, Long> newStaged,
      String forgotten,
      String moved,
      Map<String, String> turnAuthors,
      String summarySources) {
    var key = keyOf(memory.scope());
    requireLocked(key);
    var current = longTerm.erasureEpoch(memory.scope());
    var previous =
        documents
            .get(key)
            .map(WorkingMemorySessions::decodeStamped)
            // A session created below the current epoch is erased content: one written over it is
            // a new session, not a continuation of the erased one.
            .filter(stamped -> stamped.session() >= current)
            .orElse(null);
    memory =
        withEngineData(
            memory,
            previous == null ? null : previous.memory(),
            forgotten,
            moved,
            turnAuthors,
            summarySources);
    var messageStamps = new HashMap<String, Long>();
    var stagedStamps = new HashMap<String, Long>();
    if (previous != null) {
      var messages = previous.memory().messages();
      for (int i = 0; i < messages.size(); i++) {
        messageStamps.putIfAbsent(turnIdentityOf(messages.get(i)), previous.turns()[i]);
      }
      var staged = previous.memory().staged();
      for (int i = 0; i < staged.size(); i++) {
        stagedStamps.putIfAbsent(staged.get(i).id(), previous.staged()[i]);
      }
    }
    var messages = new long[memory.messages().size()];
    for (int i = 0; i < messages.length; i++) {
      messages[i] = messageStamps.getOrDefault(turnIdentityOf(memory.messages().get(i)), current);
    }
    var staged = new long[memory.staged().size()];
    for (int i = 0; i < staged.length; i++) {
      var id = memory.staged().get(i).id();
      var known = stagedStamps.get(id);
      staged[i] = known != null ? known : Math.min(current, newStaged.getOrDefault(id, current));
    }
    var stamped =
        new Stamped(previous == null ? current : previous.session(), memory, messages, staged);
    withSelectedCopiesLive(memory, () -> documents.put(key, encodeStamped(stamped)));
    return memory;
  }

  /** The weaker of two declared trust levels. */
  private static String weakerLevel(String a, String b) {
    return trustOf(a).and(trustOf(b)).declared();
  }

  private static com.integrallis.memory.api.provenance.Trust trustOf(String level) {
    return com.integrallis.memory.api.provenance.Trust.of(
        Map.of(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, level));
  }

  /** {@code memory} with the engine's session data as {@link #write} keeps it (#278). */
  private static WorkingMemory withEngineData(
      WorkingMemory memory,
      WorkingMemory previous,
      String forgotten,
      String moved,
      Map<String, String> turnAuthors,
      String summarySources) {
    var prior = previous == null ? Map.<String, String>of() : previous.data();
    var movedValue = moved != null ? moved : prior.get(MOVED_PROVENANCE_KEY);
    var incarnation = prior.get(INCARNATION_KEY);
    var marked = forgotten != null ? forgotten : prior.get(FORGOTTEN_TURNS_KEY);
    var data = new java.util.LinkedHashMap<>(memory.data());
    // Only compaction can issue this proof. Public saves cannot supply or rewrite it.
    data.remove(SessionSummarySources.KEY);
    var proof =
        summarySources != null
            ? summarySources
            : previous != null && previous.summary().equals(memory.summary())
                ? prior.get(SessionSummarySources.KEY)
                : null;
    if (proof != null) data.put(SessionSummarySources.KEY, proof);
    data.put(
        INCARNATION_KEY,
        incarnation != null ? incarnation : java.util.UUID.randomUUID().toString());
    // A turn's recorded writer trust (#651 review, #658) is never dropped or raised by a later
    // write: a caller's save, or the data a framework adapter answers for an appended turn, could
    // otherwise release a held author's turn before extraction reads it. Each key keeps the weaker
    // of what was stored and what is written.
    for (var entry : prior.entrySet()) {
      if (entry.getKey().startsWith(TURN_TRUST_PREFIX)) {
        var written = data.get(entry.getKey());
        data.put(
            entry.getKey(),
            written == null ? entry.getValue() : weakerLevel(entry.getValue(), written));
      }
    }
    // A turn's authorship and the question an answer answers (#460) are the engine's: what the
    // stored session records, and what the write that added the turn records, never what a
    // caller's save or an adapter's data says.
    data.keySet().removeIf(WorkingMemorySessions::isEngineTurnKey);
    var present = new java.util.HashSet<String>();
    memory.messages().forEach(turn -> present.add(turn.turnId()));
    // A stamp of a turn no longer held names no content: a turn retired or forgotten takes its
    // stamp with it. A turn folded into an engine-traced summary is still held there. An
    // unreadable proof keeps every stamp (erasure refuses that session anyway).
    java.util.Set<String> covered = new java.util.HashSet<>(present);
    if (data.containsKey(SessionSummarySources.KEY)) {
      try {
        covered.addAll(
            SessionSummarySources.read(withData(memory, data)).orElse(java.util.Set.of()));
      } catch (UnsupportedOperationException opaque) {
        covered = null;
      }
    }
    for (var entry : prior.entrySet()) {
      if (isEngineTurnKey(entry.getKey())
          && (covered == null || covered.contains(engineKeyTurnId(entry.getKey())))) {
        data.put(entry.getKey(), entry.getValue());
      }
    }
    for (var entry : turnAuthors.entrySet()) {
      if (!isEngineTurnKey(entry.getKey())) continue;
      var turnId = engineKeyTurnId(entry.getKey());
      // Only a turn this write holds can be stamped, and only once: a stamp cannot name a turn
      // that is not in the transcript, nor re-attribute one the stored session already stamped.
      if (!present.contains(turnId)) {
        throw new IllegalArgumentException("a stamp names turn " + turnId + " not in the session");
      }
      var held = data.get(entry.getKey());
      if (held != null && !held.equals(entry.getValue())) {
        throw new IllegalArgumentException("turn " + turnId + " is already attributed");
      }
      data.put(entry.getKey(), entry.getValue());
    }
    if (marked == null || marked.isEmpty()) {
      data.remove(FORGOTTEN_TURNS_KEY);
    } else {
      data.put(FORGOTTEN_TURNS_KEY, marked);
    }
    // Moved provenance only for what is still staged here.
    data.remove(MOVED_PROVENANCE_KEY);
    if (movedValue != null && !movedValue.isEmpty()) {
      var staged = new java.util.HashSet<String>();
      memory.staged().forEach(record -> staged.add(record.id()));
      var kept = movedProvenance(withData(memory, Map.of(MOVED_PROVENANCE_KEY, movedValue)));
      kept.keySet().retainAll(staged);
      if (!kept.isEmpty()) {
        data.put(MOVED_PROVENANCE_KEY, encodeMoved(kept));
      }
    }
    return data.equals(memory.data()) ? memory : withData(memory, data);
  }

  /** Marks the per-element stamps that follow a session's own stamp (#317). */
  private static final char ELEMENT_STAMPS = '#';

  /**
   * A stored session with the erasure epoch it was created under and the epoch each of its turns
   * and staged memories was first written under, index for index (#317).
   */
  private record Stamped(long session, WorkingMemory memory, long[] turns, long[] staged) {}

  /** What identifies a turn across rewrites: persisting it or marking it failed changes neither. */
  private static String turnIdentityOf(MemoryMessage message) {
    return message.role().name() + SEP + message.createdAt() + SEP + message.content();
  }

  /**
   * {@code ~<session>~#<turn stamps>;<staged stamps>#<session JSON>}. A value written before
   * per-element stamps existed has no {@code #} header; each element reads as the session's stamp.
   */
  private static String encodeStamped(Stamped stamped) {
    var out = new StringBuilder().append(ELEMENT_STAMPS);
    for (int i = 0; i < stamped.turns().length; i++) {
      out.append(i == 0 ? "" : ",").append(stamped.turns()[i]);
    }
    out.append(';');
    for (int i = 0; i < stamped.staged().length; i++) {
      out.append(i == 0 ? "" : ",").append(stamped.staged()[i]);
    }
    out.append(ELEMENT_STAMPS).append(WorkingMemoryCodec.encode(stamped.memory()));
    return MemoryStore.stamp(stamped.session(), out.toString());
  }

  private static Stamped decodeStamped(String stored) {
    var session = MemoryStore.stampOf(stored);
    var body = MemoryStore.unstamped(stored);
    long[] messages = null;
    long[] staged = null;
    if (!body.isEmpty() && body.charAt(0) == ELEMENT_STAMPS) {
      var end = body.indexOf(ELEMENT_STAMPS, 1);
      var header = body.substring(1, end);
      body = body.substring(end + 1);
      var split = header.indexOf(';');
      messages = parseStamps(header.substring(0, split));
      staged = parseStamps(header.substring(split + 1));
    }
    var memory = WorkingMemoryCodec.decode(body);
    if (messages == null || messages.length != memory.messages().size()) {
      messages = filled(memory.messages().size(), session);
    }
    if (staged == null || staged.length != memory.staged().size()) {
      staged = filled(memory.staged().size(), session);
    }
    return new Stamped(session, memory, messages, staged);
  }

  private static long[] parseStamps(String list) {
    if (list.isEmpty()) {
      return new long[0];
    }
    var parts = list.split(",");
    var out = new long[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = Long.parseLong(parts[i]);
    }
    return out;
  }

  private static long[] filled(int size, long stamp) {
    var out = new long[size];
    java.util.Arrays.fill(out, stamp);
    return out;
  }

  /** The session as reads see it under its segment's current epoch, or empty if erased. */
  private Optional<WorkingMemory> visible(Stamped stamped) {
    var epoch = longTerm.erasureEpoch(stamped.memory().scope());
    if (stamped.session() < epoch) {
      return Optional.empty();
    }
    var below = below(stamped, epoch);
    longTerm.rememberErasedSourceTurns(below.memory().scope(), observedErasedTurns(below.memory()));
    return Optional.of(withoutSelectedTurns(withoutSelected(below)).memory());
  }

  /** Filters a restored staging area without lifting any surviving element's storage epoch. */
  private Stamped withoutSelected(Stamped stamped) {
    if (stamped.memory().staged().isEmpty()) return stamped;
    var ids =
        longTerm.selectedCopyIds(stamped.memory().scope(), storedStaged(stamped.memory().scope()));
    return withoutSelected(stamped, record -> MemoryStore.selectedSourcesLive(record, ids));
  }

  /** In-memory edges for the erased-turn check; never copied into stored staging metadata. */
  private List<MemoryRecord> stagedWithSources(WorkingMemory memory) {
    var selected = longTerm.selectedSourceTurns(memory.scope());
    if (selected.isEmpty()) return memory.staged();
    var result = new ArrayList<MemoryRecord>();
    for (var record : memory.staged()) {
      var from = extractedFrom(record);
      var refs = new java.util.LinkedHashSet<String>();
      for (var ref : selected) {
        if (matchesIncarnation(memory, ref) && from.contains(turnKey(ref.turnId())))
          refs.add(new TurnRef(ref.sessionId(), ref.incarnation(), ref.turnId()).encode());
      }
      if (refs.isEmpty()) result.add(record);
      else {
        var previous = record.metadata().get(SOURCE_TURN_REFS);
        if (previous != null) refs.add(previous);
        result.add(record.withMetadata(SOURCE_TURN_REFS, String.join(",", refs)));
      }
    }
    return result;
  }

  /** Read raw values: visibility itself uses this graph and must not recurse into session reads. */
  private List<MemoryRecord> storedStaged(MemoryScope scope) {
    if (longTerm.recordErasureRevision(scope) == 0) return List.of();
    var records = new ArrayList<MemoryRecord>();
    for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
      documents
          .get(key)
          .map(WorkingMemorySessions::decodeStamped)
          .ifPresent(value -> records.addAll(stagedWithSources(value.memory())));
    }
    return records;
  }

  /**
   * Reject replacements before side effects, then retain restored provenance before overwriting.
   */
  private void withSelectedCopiesLive(WorkingMemory memory, Runnable write) {
    var selectedTurns = longTerm.selectedSourceTurns(memory.scope());
    if (selectedTurns.stream().anyMatch(ref -> matchesIncarnation(memory, ref))) {
      requireSelectedSessionCoverage(memory);
      if (!observedErasedTurns(memory).isEmpty())
        throw new MemoryStore.SelectedSourceErasedException(
            "a turn of this session reuses the identity of a physically erased turn");
    }
    observeStoredSourceTurns(memory.scope());
    if (memory.staged().isEmpty()
        && documents
            .get(keyOf(memory.scope()))
            .map(WorkingMemorySessions::decodeStamped)
            .map(value -> value.memory().staged().isEmpty())
            .orElse(true)) {
      write.run();
      return;
    }
    longTerm.withSelectedSourcesLive(
        stagedWithSources(memory),
        () -> {
          var stored = storedStaged(memory.scope());
          var candidates = new ArrayList<>(stored);
          candidates.addAll(stagedWithSources(memory));
          var erased = longTerm.selectedCopyIds(memory.scope(), candidates);
          if (memory.staged().stream()
              .anyMatch(record -> !MemoryStore.selectedSourcesLive(record, erased))) {
            throw new MemoryStore.SelectedSourceErasedException(
                "record or its source was physically erased");
          }
          if (selectedTurns.stream().anyMatch(ref -> matchesIncarnation(memory, ref)))
            requireSelectedStagingCoverage(memory);
          longTerm.rememberErasedCopies(memory.scope(), stored);
          write.run();
        });
  }

  private static Stamped withoutSelected(
      Stamped stamped, java.util.function.Predicate<MemoryRecord> keep) {
    var memory = stamped.memory();
    var kept = new ArrayList<MemoryRecord>();
    var stamps = new ArrayList<Long>();
    for (int i = 0; i < memory.staged().size(); i++) {
      var record = memory.staged().get(i);
      if (keep.test(record)) {
        kept.add(record);
        stamps.add(stamped.staged()[i]);
      }
    }
    if (kept.size() == memory.staged().size()) return stamped;
    var data = new java.util.LinkedHashMap<>(memory.data());
    if (data.containsKey(MOVED_PROVENANCE_KEY)) {
      var moved = movedProvenance(memory);
      var ids = new java.util.HashSet<String>();
      kept.forEach(record -> ids.add(record.id()));
      moved.keySet().retainAll(ids);
      if (moved.isEmpty()) data.remove(MOVED_PROVENANCE_KEY);
      else data.put(MOVED_PROVENANCE_KEY, encodeMoved(moved));
    }
    var filtered =
        new WorkingMemory(
            memory.scope(),
            memory.messages(),
            memory.summary(),
            kept,
            data,
            memory.maxTokens(),
            memory.ttl(),
            memory.createdAt(),
            memory.lastAccessedAt());
    return new Stamped(
        stamped.session(),
        filtered,
        stamped.turns(),
        stamps.stream().mapToLong(Long::longValue).toArray());
  }

  /** {@code stamped} without the turns and staged memories stamped below {@code epoch}. */
  private static Stamped below(Stamped stamped, long epoch) {
    var memory = stamped.memory();
    var messages = new ArrayList<MemoryMessage>();
    var messageStamps = new java.util.ArrayList<Long>();
    for (int i = 0; i < stamped.turns().length; i++) {
      if (stamped.turns()[i] >= epoch) {
        messages.add(memory.messages().get(i));
        messageStamps.add(stamped.turns()[i]);
      }
    }
    var staged = new ArrayList<MemoryRecord>();
    var stagedStamps = new java.util.ArrayList<Long>();
    for (int i = 0; i < stamped.staged().length; i++) {
      if (stamped.staged()[i] >= epoch) {
        staged.add(memory.staged().get(i));
        stagedStamps.add(stamped.staged()[i]);
      }
    }
    if (messages.size() == memory.messages().size() && staged.size() == memory.staged().size()) {
      return stamped;
    }
    return new Stamped(
        stamped.session(),
        new WorkingMemory(
            memory.scope(),
            List.copyOf(messages),
            memory.summary(),
            List.copyOf(staged),
            memory.data(),
            memory.maxTokens(),
            memory.ttl(),
            memory.createdAt(),
            memory.lastAccessedAt()),
        messageStamps.stream().mapToLong(Long::longValue).toArray(),
        stagedStamps.stream().mapToLong(Long::longValue).toArray());
  }

  private int deleteAttachments(String prefix, java.util.function.Predicate<String> erase) {
    var removed = 0;
    for (var key : documents.keysWithPrefix(prefix)) {
      var stored = documents.get(key).orElse(null);
      if (stored != null && erase.test(stored) && documents.delete(key)) {
        removed++;
      }
    }
    return removed;
  }

  private void announceErasedStaged(MemoryScope session, List<MemoryRecord> records) {
    if (records.isEmpty()) return;
    stagedErased.addAndGet(records.size());
    var announced = List.copyOf(records);
    announce(() -> listener.stagedDiscarded(session, Discard.ERASED, announced));
  }

  private void announceSessionGone(MemoryScope session) {
    for (var gone : sessionGone) {
      announce(
          () -> {
            try {
              gone.accept(session);
            } catch (RuntimeException failure) {
              System.getLogger(WorkingMemorySessions.class.getName())
                  .log(System.Logger.Level.WARNING, "a session-gone callback failed", failure);
            }
          });
    }
  }

  /** Removes the session's entry, under its lock; whether a live entry was removed. */
  private boolean remove(String key) {
    requireLocked(key);
    var value = documents.get(key).map(WorkingMemorySessions::decodeStamped);
    if (value.isPresent() && !value.get().memory().staged().isEmpty()) {
      var scope = value.get().memory().scope();
      longTerm.withSelectedSourcesLive(
          List.of(), () -> longTerm.rememberErasedCopies(scope, storedStaged(scope)));
    }
    return documents.delete(key);
  }

  /**
   * The session ids stored in {@code scope}'s segment, including any that have expired and not yet
   * been read or swept; {@link #get} answers whether one is live.
   */
  public List<String> listSessions(MemoryScope scope) {
    var prefix = segmentPrefix(scope);
    var ids = new ArrayList<String>();
    for (var key : documents.keysWithPrefix(prefix)) {
      ids.add(key.substring(prefix.length()));
    }
    return List.copyOf(ids);
  }

  /**
   * Promotes every staged memory into long-term storage through admission.
   *
   * <p>Categorization follows the reference system's rules: an explicit episodic or semantic type
   * is kept; a memory carrying an {@code eventDate} is episodic; a {@code memoryCategory} metadata
   * hint is honoured when it names a known type; everything else defaults to semantic. Only the
   * staging area is consumed — the transcript is untouched, and survives for extraction.
   *
   * <p>{@code unstated} is stamped on each staged memory that declares no authority of its own
   * (#292): a task scope's success commit carries the authority of whoever reported the outcome,
   * such as a verifier, where a plain promotion carries the agent's ({@link
   * com.integrallis.memory.api.provenance.WriteAuthority#AGENT}).
   *
   * <p>{@code unstatedTrust} is the trust the promoter's source earns where the deployment says (a
   * {@code TrustPolicy}). A promotion is written by the memory's author and its promoter both, so
   * when it is below {@link com.integrallis.memory.api.provenance.Trust#REPORTED} and below the
   * trust the staged memory carries (its author's, stamped when it was staged or, for an extracted
   * memory, recorded against its turns), the memory is held at it (#651). Nothing is ever raised:
   * {@link com.integrallis.memory.api.provenance.Trust#REPORTED} stamps nothing.
   *
   * <p>Each memory is attributed (#460, {@link com.integrallis.memory.api.provenance.Authorship}):
   * a memory extracted from turns that record one and the same authorship ({@link
   * #TURN_AUTHOR_PREFIX}) carries it, so a thread's speaker survives promotion; any other carries
   * {@code promoter}, the promoting principal's. Empty attributes only the first kind.
   *
   * @param clearStaged whether the staging area is emptied after promotion
   * @param promoter the promoting principal's authorship, empty for none
   */
  public PromotionResult promote(
      MemoryScope scope,
      Embedder embedder,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      boolean clearStaged,
      com.integrallis.memory.api.provenance.WriteAuthority unstated,
      com.integrallis.memory.api.provenance.Trust unstatedTrust,
      MemoryStore.CandidateAccess view,
      Map<String, String> promoter) {
    Objects.requireNonNull(view, "view");
    Objects.requireNonNull(embedder, "embedder");
    Objects.requireNonNull(unstated, "unstated");
    Objects.requireNonNull(unstatedTrust, "unstatedTrust");
    Objects.requireNonNull(promoter, "promoter");
    // Held across admission (#305): the staging area cleared at the end is exactly the one
    // admitted,
    // so a candidate staged meanwhile waits and is not erased by the clear.
    return serialized(
        scope,
        () ->
            promoteLocked(
                view,
                scope,
                embedder,
                settings,
                governor,
                now,
                clearStaged,
                unstated,
                unstatedTrust,
                promoter));
  }

  private PromotionResult promoteLocked(
      MemoryStore.CandidateAccess view,
      MemoryScope scope,
      Embedder embedder,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      boolean clearStaged,
      com.integrallis.memory.api.provenance.WriteAuthority unstated,
      com.integrallis.memory.api.provenance.Trust unstatedTrust,
      Map<String, String> promoter) {
    // Captured before the staging area is read (#317, #340); each admission is refused if the
    // segment is erased meanwhile.
    var readEpoch = longTerm.erasureEpoch(scope);
    var memory = get(scope, now).orElse(null);
    if (memory == null || memory.staged().isEmpty()) {
      return new PromotionResult(0, 0, 0, 0, java.util.Map.of());
    }

    var admitted = 0;
    var duplicates = 0;
    var contradictions = 0;
    var nearDuplicates = 0;
    var refused = 0;
    var leftStanding = 0;
    var byType = new HashMap<String, Integer>();
    var keptStaged = new ArrayList<String>();

    for (var staged : memory.staged()) {
      // Staged by a caller, promoted on its behalf: engine provenance on it (a session saved
      // directly, past stage()) is refused, never carried into the store.
      if (engineProvenanceIn(staged).isPresent()) {
        refused++;
        continue;
      }
      // Its own session's turns and incarnation, or, for a memory moved here, the session it was
      // extracted in (#531).
      var provenance = provenanceOf(memory, staged);
      var sourceIds = provenance.sourceIds();
      var sourceTurns = provenance.sourceTurns();
      var promoted =
          categorize(
              withoutStagedBy(
                  staged.withoutMetadata(EXTRACTED_FROM).withoutMetadata(EXTRACTED_SPEAKER)));
      // #269: the speaker, recorded only with attribution on. A staged memory cannot state one:
      // assertedBy is engine provenance, refused above. A restatement of a memory already held
      // merges its speaker in MemoryStore.addSessionSupport, which it reaches before admission.
      var speaker = staged.metadata().get(EXTRACTED_SPEAKER);
      if (speaker != null
          && settings.extractionPolicy().attribution()
              != com.integrallis.memory.api.extraction.ExtractionAttribution.OFF) {
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.extraction.ExtractionAttribution.ASSERTED_BY_KEY,
                speaker);
      }
      if (!sourceIds.isEmpty()) {
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                String.join(",", sourceIds));
      }
      if (!sourceTurns.isEmpty()) {
        // Engine provenance (EngineProvenance): the session's own ids for the turns this memory
        // came from, which a caller's write may not state, unlike derivedFrom.
        promoted = promoted.withMetadata(SOURCE_TURNS, String.join(",", sourceTurns));
        var incarnation = provenance.incarnation();
        if (incarnation != null) {
          // Which incarnation of the session those ids belong to (#512 review): a turn id is a
          // time, and a session id used again gives its turns the same ids.
          promoted = promoted.withMetadata(SOURCE_SESSION, incarnation);
        }
      }
      // Who it is attributed to (#460): its turns' speaker when they agree, else who staged it
      // (a task's note is its writer's, whoever settles the task), else the promoter.
      var fromTurns = turnAuthorship(memory.data(), sourceIds);
      var writer =
          fromTurns.isEmpty() && sourceTurns.isEmpty()
              ? stagedBy(staged)
              : Optional.<Map<String, String>>empty();
      if (writer.isPresent()) promoted = promoted.withMetadata(AUTHORED_NOTE, "true");
      var authorship = fromTurns.or(() -> writer).orElse(promoter);
      if (!authorship.isEmpty()) {
        promoted = com.integrallis.memory.api.provenance.Authorship.stamped(promoted, authorship);
      }
      if (promoted.metadata().get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)
          == null) {
        // Promotion is a surface (#22): a session's turns are the agent's conversation, so what is
        // promoted from them carries the agent's authority unless the extractor declared another,
        // or the caller (a task's success commit, #292) names another.
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.provenance.WriteAuthority.KEY, unstated.name());
      }
      if (unstatedTrust.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0
          && unstatedTrust.compareTo(
                  com.integrallis.memory.api.provenance.Trust.of(promoted.metadata()))
              < 0) {
        // A promotion is written by its author and its promoter both (#651 review): it is held at
        // the weaker of the two, and never raised here.
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.provenance.Trust.TRUST_KEY, unstatedTrust.declared());
      }
      // Redacted before it is embedded (#463): a memory staged straight into the session, or saved
      // with it, reaches the store with no secret in its text or its vector.
      promoted = written(promoted);
      // The same claim, or the same words, stated again in this incarnation (#72 review B1): the
      // memory already promoted gains this turn as a source rather than being replaced by it.
      if (longTerm.addSessionSupport(promoted, readEpoch, now)) {
        duplicates++;
        continue;
      }
      var decision =
          longTerm.admit(
              promoted,
              embedder.embed(promoted.content()),
              settings,
              governor,
              now,
              readEpoch,
              view);
      switch (decision) {
        case AdmissionDecision.Admitted ignored -> {
          admitted++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        case AdmissionDecision.ExactDuplicate ignored -> duplicates++;
        case AdmissionDecision.Contradicts ignored -> {
          contradictions++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Written, so it counts toward the type's total; it contradicted something it was not
        // trusted enough to retire, so it is not counted as a resolved contradiction. Folding the
        // two together would report a promotion that changed a belief when it did not.
        case AdmissionDecision.ContradictsUntrusted ignored -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        case AdmissionDecision.NearDuplicate ignored -> {
          nearDuplicates++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Written beside an incumbent the agent may not retire here (#22): counted like an
        // under-trusted contradiction, for the same reason.
        case AdmissionDecision.SupersessionDenied ignored -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // An assistant's claim held against a user's (#269 speaker-precedence): the same.
        case AdmissionDecision.SpeakerPrecedenceHeld _, AdmissionDecision.RoleOutranked _ -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        case AdmissionDecision.PossibleUpdate ignored -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Not written: the scope's policy does not let this authority admit, or the writer's
        // quota is spent. A quota refusal is retryable, so that memory stays staged (#456).
        case AdmissionDecision.Refused r -> {
          refused++;
          if (com.integrallis.memory.api.admission.AdmissionQuota.isQuotaRefusal(r.reason())) {
            keptStaged.add(staged.id());
          }
        }
      }
    }

    if (clearStaged) {
      // Not save(): every staged memory went through admission, which journalled it. What the
      // quota refused is kept for a later promotion.
      var promotedIds = new java.util.HashSet<String>();
      memory.staged().forEach(r -> promotedIds.add(r.id()));
      promotedIds.removeAll(keptStaged);
      write(memory.withoutStaged(promotedIds).touched(now));
    }
    // A left-standing memory is a review item exactly when the store's queue is on (#84): admit
    // queues it under the write lock, so the count is what the queue now holds from this call.
    var queued = longTerm.reviewQueueEnabled() ? leftStanding : 0;
    var result =
        new PromotionResult(
            admitted,
            duplicates,
            contradictions,
            nearDuplicates,
            refused,
            leftStanding,
            queued,
            byType,
            keptStaged);
    announce(() -> listener.sessionPromoted(scope, result));
    return result;
  }

  /**
   * Runs an extractor over the session's unconsumed messages and stages what it finds.
   *
   * <p>The pipeline owns everything but the finding itself: only unconsumed messages are offered;
   * they are marked consumed whether or not anything was found, because deciding a greeting holds
   * nothing was itself the work; candidates land in the staging area, not long-term storage, since
   * promotion is a separate deliberate act; and ids are deterministic over (segment, type, text),
   * so the same grounded fact extracted twice is the same memory and admission later treats the
   * copy as the duplicate it is.
   *
   * @return the records staged by this call, in extraction order
   */
  public List<MemoryRecord> extractAndStage(
      MemoryScope scope, MemoryExtractor extractor, Instant now) {
    Objects.requireNonNull(extractor, "extractor");
    // Captured before the turns are read (#317, #340): the extractor runs outside the session lock,
    // so an erasure can land while it runs; the commit then stages nothing.
    var readEpoch = longTerm.erasureEpoch(scope);
    // Before the session is read: what a gate's pass marks or hides is then already excluded.
    for (var gate : extractionGates) {
      try {
        gate.beforePass(scope);
      } catch (Throwable failure) {
        // One gate's preparation cannot abort the pass; its eligible() still decides per turn.
        System.getLogger(WorkingMemorySessions.class.getName())
            .log(System.Logger.Level.WARNING, "an extraction gate's beforePass failed", failure);
      }
    }
    var memory = get(scope, now).orElse(null);
    if (memory == null) {
      return List.of();
    }
    var eligible =
        memory.unpersistedMessages().stream()
            .filter(
                message -> extractionGates.stream().allMatch(gate -> gate.eligible(scope, message)))
            .toList();
    if (eligible.isEmpty()) {
      return List.of();
    }

    // An extractor that failed part way (#72) hands back what the turns it finished yielded: those
    // turns are committed as if they alone had been offered, and the failure is rethrown after.
    List<com.integrallis.memory.api.extraction.ExtractedMemory> found;
    RuntimeException failure = null;
    var unconsumed = eligible;
    try {
      found = extractor.extract(eligible, now);
    } catch (com.integrallis.memory.api.extraction.PartialExtractionException partial) {
      failure = partial.getCause();
      var completed = java.util.Set.copyOf(partial.completedTurnIds());
      unconsumed = eligible.stream().filter(m -> completed.contains(m.turnId())).toList();
      found = partial.extracted();
      if (unconsumed.isEmpty()) {
        throw failure;
      }
    }

    var staged = new ArrayList<MemoryRecord>();
    var offeredKeys =
        String.join(",", unconsumed.stream().map(WorkingMemorySessions::turnKey).toList());
    for (var extracted : found) {
      var metadata = new HashMap<String, String>();
      var from = extractedFromKeys(extracted, unconsumed, offeredKeys);
      metadata.put(EXTRACTED_FROM, from);
      metadata.put(EXTRACTED_SPEAKER, speakerOf(extracted, unconsumed, from));
      // Held as the weakest author of the turns it came from (#651 review).
      var held = turnTrust(memory.data(), unconsumed, from);
      if (held.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0) {
        metadata.put(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, held.declared());
      }
      if (!extracted.topics().isEmpty()) {
        metadata.put("topics", String.join(",", extracted.topics()));
      }
      if (!extracted.entities().isEmpty()) {
        metadata.put("entities", String.join(",", extracted.entities()));
      }
      extracted.eventDate().ifPresent(date -> metadata.put("eventDate", date.toString()));
      // A claim is staged under the document path's claim key (#72), so promotion's admission
      // supersedes or reviews it against the same incumbents a stored document's fact meets.
      extracted.claim().ifPresent(claim -> metadata.putAll(claim.claimMetadata()));
      staged.add(
          MemoryRecord.create(
              deterministicId(scope, extracted.typeId(), extracted.text()),
              scope,
              extracted.typeId(),
              extracted.text(),
              metadata,
              claimTime(extracted, unconsumed, now)));
    }

    // The extractor ran outside the session lock (#305). The commit marks consumed exactly the
    // messages it was offered, one for one, so a turn appended meanwhile stays unconsumed for the
    // next extraction rather than being marked as seen.
    var unconsumedCommitted = unconsumed;
    var committed =
        serialized(
            scope,
            () -> {
              var current = get(scope, now).orElse(null);
              if (current == null || longTerm.erasureEpoch(scope) != readEpoch) {
                // The session is gone, or the segment was erased while the extractor ran: what it
                // found came from turns the erasure removed, so nothing is staged.
                return List.<MemoryRecord>of();
              }
              var offered = new java.util.HashSet<String>();
              unconsumedCommitted.forEach(message -> offered.add(message.turnId()));
              // A turn offered to this pass that has since failed (#296) or been hidden (#349)
              // while
              // the extractor ran: nothing this pass found survives, and its other turns stay
              // unconsumed for the next pass, which is not offered that turn.
              Discard withdrawn = null;
              for (var message : current.messages()) {
                if (offered.contains(message.turnId())) {
                  if (current.isHidden(message)) {
                    withdrawn = Discard.HIDDEN_TURN;
                    break;
                  }
                  if (message.isFailed()) {
                    withdrawn = Discard.FAILED_TURN;
                  }
                }
              }
              if (withdrawn != null) {
                discard(
                    scope,
                    withdrawn,
                    staged,
                    "extracted from a pass offered a turn that was then "
                        + (withdrawn == Discard.HIDDEN_TURN ? "hidden" : "failed"),
                    now);
                return List.<MemoryRecord>of();
              }
              var marked = new ArrayList<MemoryMessage>(current.messages().size());
              for (var message : current.messages()) {
                if (offered.contains(message.turnId()) && !message.isPersisted()) {
                  marked.add(message.markPersisted(now));
                } else {
                  marked.add(message);
                }
              }
              var updated = current.withMessages(marked);
              for (var record : staged) {
                updated = updated.stage(record);
              }
              // Provenance (#317): each staged record takes the lowest epoch of the turns it was
              // extracted from, as a derived record in the long-term store does.
              var turnEpoch = offeredTurnsEpoch(scope, unconsumedCommitted);
              var stamps = new HashMap<String, Long>();
              staged.forEach(record -> stamps.put(record.id(), turnEpoch));
              write(updated.touched(now), stamps);
              return List.copyOf(staged);
            });
    if (failure != null) {
      throw failure;
    }
    return committed;
  }

  /**
   * When a staged memory was stated: for a claim (#72), its source turn's time, as a fact stored
   * through the document path takes the request's {@code occurredAt}; otherwise {@code now}, the
   * extraction instant, as before.
   */
  private static Instant claimTime(
      com.integrallis.memory.api.extraction.ExtractedMemory extracted,
      List<MemoryMessage> offered,
      Instant now) {
    if (extracted.claim().isEmpty() || extracted.sourceTurnIds().isEmpty()) {
      return now;
    }
    var source = extracted.sourceTurnIds().getFirst();
    return offered.stream()
        .filter(message -> source.equals(message.turnId()) && message.createdAt() != null)
        .map(MemoryMessage::createdAt)
        .findFirst()
        .orElse(now);
  }

  /**
   * The weakest trust recorded against the turns {@code keys} (an {@link #EXTRACTED_FROM} set)
   * names among {@code offered}; REPORTED when none is recorded.
   */
  private static com.integrallis.memory.api.provenance.Trust turnTrust(
      Map<String, String> data, List<MemoryMessage> offered, String keys) {
    var named = java.util.Set.of(keys.split(","));
    var weakest = com.integrallis.memory.api.provenance.Trust.REPORTED;
    for (var message : offered) {
      var level = data.get(TURN_TRUST_PREFIX + message.turnId());
      if (level != null && named.contains(turnKey(message))) {
        weakest =
            weakest.and(
                com.integrallis.memory.api.provenance.Trust.of(
                    Map.of(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, level)));
      }
    }
    return weakest;
  }

  /**
   * Who asserted a memory whose source turns are {@code keys} (#269): their shared role when they
   * have one ({@code user}, {@code assistant}, {@code tool}), otherwise {@code unknown}.
   *
   * <ul>
   *   <li>One memory co-sourced from turns of different speakers in one extraction is {@code
   *       unknown} (review of #672): a user's question and the assistant's answer to it are not the
   *       user's assertion. An extractor that names no turn makes every offered turn the source, so
   *       a mixed pass is {@code unknown} too. A user's claim stated again by another turn is a
   *       restatement, extracted as its own memory and merged as support ({@link
   *       MemoryStore#addSessionSupport}), where the user's statement keeps it the user's.
   *   <li>An extractor naming only turns the pass did not offer is {@code unknown}: its memory
   *       falls back to every offered turn as its source, but none of them can be said to have
   *       stated it.
   *   <li>A system turn asserts nothing, and is {@code unknown}.
   * </ul>
   */
  private static String speakerOf(
      com.integrallis.memory.api.extraction.ExtractedMemory extracted,
      List<MemoryMessage> offered,
      String keys) {
    var unknown = com.integrallis.memory.api.extraction.ExtractionAttribution.UNKNOWN;
    var named = java.util.Set.copyOf(extracted.sourceTurnIds());
    if (!named.isEmpty() && offered.stream().noneMatch(m -> named.contains(m.turnId()))) {
      return unknown;
    }
    var sources = java.util.Set.of(keys.split(","));
    var roles =
        offered.stream()
            .filter(message -> sources.contains(turnKey(message)))
            .map(MemoryMessage::role)
            .collect(java.util.stream.Collectors.toSet());
    if (roles.size() != 1) {
      return unknown;
    }
    return switch (roles.iterator().next()) {
      case USER -> com.integrallis.memory.api.extraction.ExtractionAttribution.USER;
      case ASSISTANT -> com.integrallis.memory.api.extraction.ExtractionAttribution.ASSISTANT;
      case TOOL -> com.integrallis.memory.api.extraction.ExtractionAttribution.TOOL;
      case SYSTEM -> unknown;
    };
  }

  /**
   * What a staged memory names as its source turns (#278): the offered turns the extractor named
   * ({@link com.integrallis.memory.api.extraction.ExtractedMemory#sourceTurnIds()}), so a
   * session-path fact is single-source and the cascade's exclusive case is exact; every offered
   * turn when it named none of them.
   */
  private static String extractedFromKeys(
      com.integrallis.memory.api.extraction.ExtractedMemory extracted,
      List<MemoryMessage> offered,
      String allOffered) {
    if (extracted.sourceTurnIds().isEmpty()) {
      return allOffered;
    }
    var named = java.util.Set.copyOf(extracted.sourceTurnIds());
    var keys =
        offered.stream()
            .filter(message -> named.contains(message.turnId()))
            .map(WorkingMemorySessions::turnKey)
            .toList();
    return keys.isEmpty() ? allOffered : String.join(",", keys);
  }

  /**
   * The same grounded text under the same type, segment and agent is the same memory. The store
   * keys a record by its segment and id, so an id naming only the segment and the text gave two
   * agents saying the same words one id, and the second promotion replaced the first agent's record
   * (#613): an agent's staged memory mixes the agent in, and one with no agent keeps the id it
   * always had. A store written before that holds an agent's memory under the id that named no
   * agent; when that id names a record of the same agent, it is reused (review of #617), so the
   * same words promoted again are not stored twice. One of another agent's, or of none, is left
   * alone and the agent's own id is used.
   */
  private String deterministicId(MemoryScope scope, String typeId, String text) {
    var legacy = digestId(scope.segmentKey(), typeId, text);
    if (scope.agentId().isEmpty()) {
      return legacy;
    }
    var agent = scope.agentId().get();
    var held = longTerm.get(scope.segment(), legacy);
    if (held.isPresent() && held.get().scope().agentId().filter(agent::equals).isPresent()) {
      return legacy;
    }
    return digestId(scope.segmentKey() + SEP + agent, typeId, text);
  }

  private static String digestId(String named, String typeId, String text) {
    try {
      var digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(
                  (named + SEP + typeId + SEP + text)
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return "x-" + java.util.HexFormat.of().formatHex(digest, 0, 12);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Where a staged memory belongs in long-term storage. */
  private static MemoryRecord categorize(MemoryRecord staged) {
    var typeId = staged.typeId();
    if (MemoryType.EPISODIC.id().equals(typeId) || MemoryType.SEMANTIC.id().equals(typeId)) {
      return staged;
    }
    if (staged.metadata().containsKey("eventDate")) {
      return staged.withTypeId(MemoryType.EPISODIC.id());
    }
    // The hint accepts only the promotion targets, as the reference system's SUPPORTED_TYPES
    // does (the base promotion service, PORTING.md) — a hint naming some other type would smuggle a
    // record past categorization into a type promotion does not serve.
    var hint = staged.metadata().get("memoryCategory");
    if (MemoryType.EPISODIC.id().equals(hint) || MemoryType.SEMANTIC.id().equals(hint)) {
      return staged.withTypeId(hint);
    }
    return staged.withTypeId(MemoryType.SEMANTIC.id());
  }

  private static String keyOf(MemoryScope scope) {
    if (scope.sessionId().isEmpty()) {
      throw new IllegalArgumentException("working memory requires a session id on its scope");
    }
    return segmentPrefix(scope) + scope.sessionId().orElseThrow();
  }

  private static String segmentPrefix(MemoryScope scope) {
    return KEY_KIND + SEP + scope.segmentKey() + SEP;
  }

  private static String attachmentPrefix(MemoryScope session) {
    return attachmentPrefix(session, ATTACHMENT_KIND);
  }

  private static String attachmentPrefix(MemoryScope session, String kind) {
    keyOf(session); // the same requirement: a session id
    return kind + SEP + session.segmentKey() + SEP + session.sessionId().orElseThrow() + SEP;
  }

  /**
   * An attachment linked to no turn, as builds before #460 kept every one: kept for tests of how
   * such state is treated. An author erasure of the session's partition is refused while one is
   * held, since nothing shows whose it is.
   */
  String putAttachment(MemoryScope session, String content) {
    Objects.requireNonNull(content, "content");
    var id = attachmentId(content);
    var key = attachmentPrefix(session) + id;
    serialized(
        session,
        () -> {
          if (!erasedTurnsForSession(session).isEmpty())
            throw new UnsupportedOperationException(
                "this session has a selected source erasure; attachments require exact turn provenance");
          var epoch = longTerm.erasureEpoch(session);
          var stored = documents.get(key).orElse(null);
          if (stored == null || MemoryStore.stampOf(stored) < epoch) {
            documents.put(key, MemoryStore.stamp(epoch, content));
          }
          return null;
        });
    return id;
  }

  /**
   * Keeps {@code content} as an attachment of {@code session}, out of the session's own document,
   * and answers its id: the SHA-256 of the content, so the same content is kept once (#349). A
   * framework adapter keeps large message parts (an image's base64 data) here, so appending a turn
   * does not rewrite them. Attachments are deleted with their session, whether it is cleared,
   * expires, is erased with its segment or ends with a task; until then an attachment no turn
   * refers to any more stays.
   *
   * <p>It is linked to {@code turnId}, the turn of {@code session} the content is kept for (#460).
   * The same content put for several turns is kept once, linked to each. An author erasure deletes
   * it once no turn the session still holds links it, and keeps it while another turn does.
   */
  public String putAttachment(MemoryScope session, String turnId, String content) {
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(content, "content");
    var id = attachmentId(content);
    var key = attachmentPrefix(session, LINKED_ATTACHMENT_KIND) + id;
    serialized(
        session,
        () -> {
          var epoch = longTerm.erasureEpoch(session);
          var stored = documents.get(key).orElse(null);
          var links = new java.util.LinkedHashSet<String>();
          if (stored != null && MemoryStore.stampOf(stored) >= epoch)
            links.addAll(linkedTurns(stored));
          if (links.add(turnId))
            documents.put(key, MemoryStore.stamp(epoch, linkedValue(links, content)));
          return null;
        });
    return id;
  }

  /**
   * The attachment {@link #putAttachment} kept for {@code session} as {@code id}, if it still is.
   * Once a selected erasure has touched the session, a linked attachment is there only while a turn
   * the session holds links it.
   */
  public Optional<String> attachment(MemoryScope session, String id) {
    Objects.requireNonNull(id, "id");
    var linked =
        documents
            .get(attachmentPrefix(session, LINKED_ATTACHMENT_KIND) + id)
            .filter(stored -> MemoryStore.stampOf(stored) >= longTerm.erasureEpoch(session));
    if (linked.isPresent()) {
      var links = linkedTurns(linked.get());
      var erased = erasedTurnsForSession(session);
      if (erased.isEmpty()) return Optional.of(linkedContent(linked.get()));
      // A link to an erased turn (a restored copy) reopens the purge, which drops it.
      longTerm.rememberErasedSourceTurns(
          session,
          erased.stream()
              .filter(ref -> links.contains(ref.turnId()))
              .collect(java.util.stream.Collectors.toUnmodifiableSet()));
      if (!java.util.Collections.disjoint(links, heldTurns(session)))
        return Optional.of(linkedContent(linked.get()));
    }
    if (!erasedTurnsForSession(session).isEmpty()
        && (documents.contains(attachmentPrefix(session) + id)
            || documents.contains(attachmentPrefix(session, LEGACY_ATTACHMENT_KIND) + id))) {
      longTerm.rememberErasedSourceTurns(session, erasedTurnsForSession(session));
      throw new UnsupportedOperationException(
          "restored attachment has no exact source-turn provenance");
    }
    return documents
        .get(attachmentPrefix(session) + id)
        .filter(stored -> MemoryStore.stampOf(stored) >= longTerm.erasureEpoch(session))
        .map(MemoryStore::unstamped)
        .or(
            () ->
                documents
                    .get(attachmentPrefix(session, LEGACY_ATTACHMENT_KIND) + id)
                    .filter(stored -> longTerm.erasureEpoch(session) == 0));
  }
}
