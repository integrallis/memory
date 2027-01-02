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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * The second step of an erasure (#317): one batched pass that physically removes every pending
 * erasure's bytes from every file-backed store holding memory content, by its deadline.
 *
 * <p>An erasure hides its segment at once and records itself in the {@link
 * com.integrallis.memory.api.erasure.ErasureLedger ledger} as pending, with a {@code purgeDeadline}
 * of {@code erasedAt} plus the purge window. A pass rewrites each store once, however many erasures
 * are pending: the long-term document log, vector index and journal ({@link
 * MemoryStore#purgeErasedBytes}), the session log, and every {@linkplain #addStep step} a
 * deployment registered (memory-server registers {@code structured.log}). Each rewrite is
 * crash-safe and copy-on-write, so writes keep flowing. Every store is attempted even when one
 * fails; only when every one has succeeded are the pending entries recorded {@code PURGED}, and a
 * pass that failed is retried with exponential backoff.
 *
 * <p><b>When a pass runs.</b> When the oldest pending deadline is {@code margin} away, or at once
 * when {@code batch} erasures are pending, on a daemon thread; or when {@link #runNow()} is called.
 * After a restart {@link #resume()} purges at once anything whose deadline passed while the process
 * was down, and logs it as late.
 *
 * <p><b>Restore guard.</b> {@link #resume()} also erases again whatever a store holds for a ledger
 * segment from before that erasure, which only a restored backup (or a crash between the erasure's
 * write-ahead entry and its deletions) can leave: records, review items and sessions stamped below
 * the erasure's epoch, journal lines before its {@code EXCISED} line, and every {@linkplain
 * #addRestoreGuard registered} store (memory-server registers {@code structured.log} and the CANTOR
 * receipts). Such an entry is pending again, so it is not certified purged until a pass has run.
 *
 * <p><b>Lock order.</b> The purge lock, then a segment's session exclusion, then the store's write
 * lock: everywhere. An erasure takes the read side (through {@link Memory#erase}); a pass takes the
 * write side only for its snapshot of the pending erasures, never while it rewrites, so an erasure
 * never waits for a pass. An erasure that arrives mid-pass joins the next one. Calling {@code
 * Memory.erase} while holding a segment's exclusion is refused, since it would reverse that order.
 */
public final class ErasurePurge implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(ErasurePurge.class.getName());

  /** The first wait after a failed pass; doubled after each further failure. */
  private static final Duration FIRST_RETRY = Duration.ofMinutes(1);

  /** The longest wait between retries of a failing pass. */
  private static final Duration LONGEST_RETRY = Duration.ofMinutes(30);

  /** How long {@link #close()} waits for a running pass before giving up on it. */
  static final Duration CLOSE_WAIT = Duration.ofSeconds(30);

  /** A store rewrite a deployment adds to every pass. */
  public record Step(String name, Runnable compaction) {
    public Step {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(compaction, "compaction");
    }
  }

  /**
   * A store's half of the restore guard: erases again whatever the store holds for the erasure's
   * segment from before that erasure, and says how much it found.
   */
  @FunctionalInterface
  public interface RestoreGuard {
    /**
     * @return how many entries it erased again; 0 when the store was not rolled back
     */
    int eraseRestored(ErasureCertificate erasure);

    /** Explicit opt-in: epoch-only guards must never receive a selected-record certificate. */
    default boolean supportsRecordErasure() {
      return false;
    }

    /**
     * Why this store refuses selected-record erasure when {@link #supportsRecordErasure} is false
     * (#460): what it keeps that no author can be told for. Named in the refusal.
     */
    default String recordErasureRefusal() {
      return "it keeps data with no author or source-record link";
    }

    /**
     * Refuses, before anything is mutated, a selected-record erasure of {@code scope} this store
     * cannot cover for {@code selection} (#871), naming why; nothing by default. Called only on a
     * guard that {@linkplain #supportsRecordErasure supports} record erasure.
     */
    default void requireRecordErasure(
        com.integrallis.memory.api.model.MemoryScope scope,
        ErasureCertificate.Selection selection) {}

    /**
     * Records, durably, where a selected-record erasure that was just frozen stands in this store
     * (#873), before any store's guard runs and inside the same exclusion: what it holds from
     * before the freeze is the erasure's, what comes after is not, even if a guard then fails and
     * the erasure stays {@code BEGUN}. Called again on a retry, so it must keep what it recorded
     * first; nothing by default.
     */
    default void freezeRecordErasure(ErasureCertificate frozen) {}
  }

  /** What {@link #resume()} found and did. */
  public record Resume(int segmentsRestored, int purgedLate, int stillPending) {}

  private final MemoryStore engine;
  private final WorkingMemorySessions sessions;
  private final Clock clock;
  private final Duration margin;
  private final int batch;
  private final List<Step> steps = new CopyOnWriteArrayList<>();
  private final List<RestoreGuard> guards = new CopyOnWriteArrayList<>();

  /**
   * Erasures and resumes hold the read side for their immediate step; a pass holds the write side
   * only while it snapshots the pending erasures, so it never snapshots one between its write-ahead
   * entry and its deletions, and an erasure waits at most for that snapshot.
   */
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

  /** Serialises passes; erasures never take it, so an erasure never waits for a pass. */
  private final java.util.concurrent.locks.ReentrantLock passLock =
      new java.util.concurrent.locks.ReentrantLock();

  private final ScheduledExecutorService scheduler;
  private ScheduledFuture<?> next;
  private Instant nextDue;
  private long passes;
  private int consecutiveFailures;

  /** How many BEGUN entries the last pass could not roll forward. */
  private int stuckBegun;

  ErasurePurge(
      MemoryStore engine,
      WorkingMemorySessions sessions,
      Clock clock,
      Duration margin,
      int batch,
      boolean scheduled) {
    this.engine = Objects.requireNonNull(engine, "engine");
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.margin = Objects.requireNonNull(margin, "margin");
    if (margin.isNegative()) {
      throw new IllegalArgumentException("the purge margin must not be negative: " + margin);
    }
    if (batch < 1) {
      throw new IllegalArgumentException("the purge batch must be at least 1: " + batch);
    }
    this.batch = batch;
    if (scheduled) {
      var executor =
          new java.util.concurrent.ScheduledThreadPoolExecutor(
              1,
              runnable -> {
                var thread = new Thread(runnable, "memory-erasure-purge");
                thread.setDaemon(true);
                return thread;
              });
      // A pass scheduled for later is dropped on close; one already running is waited for.
      executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
      executor.setRemoveOnCancelPolicy(true);
      this.scheduler = executor;
    } else {
      this.scheduler = null;
    }
    engine.onErasureCopiesDiscovered(this::erased);
  }

  /**
   * Adds a store rewrite to every pass, after the built-in ones. It must remove what erasures
   * deleted from its store, crash-safely, and throw if it cannot; the pass then records nothing
   * purged and retries.
   */
  public void addStep(String name, Runnable compaction) {
    steps.add(new Step(name, compaction));
  }

  /** Adds a store's half of the restore guard, run for every ledger entry on {@link #resume()}. */
  public void addRestoreGuard(RestoreGuard guard) {
    guards.add(Objects.requireNonNull(guard, "guard"));
  }

  void requireRecordErasureSupport() {
    for (var guard : guards) {
      if (!guard.supportsRecordErasure()) {
        throw new UnsupportedOperationException(
            "a deployment store does not support selected-record erasure: "
                + guard.recordErasureRefusal());
      }
    }
  }

  /** Each guard's pre-check of {@code selection} (#871), after every guard said it supports it. */
  void requireRecordErasure(
      com.integrallis.memory.api.model.MemoryScope scope, ErasureCertificate.Selection selection) {
    requireRecordErasureSupport();
    for (var guard : guards) guard.requireRecordErasure(scope, selection);
  }

  /** Each record-erasure guard's record of where {@code frozen} stands in its store (#873). */
  void freezeRecordErasure(ErasureCertificate frozen) {
    for (var guard : guards) if (guard.supportsRecordErasure()) guard.freezeRecordErasure(frozen);
  }

  void eraseRecordGuards(ErasureCertificate entry) {
    requireRecordErasureSupport();
    for (var guard : guards) {
      guard.eraseRestored(entry);
    }
  }

  /** The latest state of the erasure tenant {@code tenantId} made under {@code requestId}. */
  public Optional<ErasureCertificate> status(String tenantId, String requestId) {
    return engine.erasureLedger().find(tenantId, requestId);
  }

  /** Every erasure the ledger holds, oldest first. */
  public List<ErasureCertificate> entries() {
    return engine.erasureLedger().entries();
  }

  /** The erasures whose bytes are still on primary storage, oldest deadline first. */
  public List<ErasureCertificate> pending() {
    return engine.erasureLedger().pending();
  }

  /** How many passes have completed since this instance was built. */
  public synchronized long passes() {
    return passes;
  }

  /** Runs {@code body} on the read side of the purge lock: how every erasure runs. */
  <T> T erasing(Supplier<T> body) {
    lock.readLock().lock();
    try {
      return body.get();
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Runs a pass now: rewrites every store once and records every pending erasure purged.
   *
   * @return the certificates the pass purged, now {@code PURGED}; empty when none was pending
   * @throws RuntimeException from a store that could not be rewritten, with the other stores'
   *     failures suppressed on it; nothing is recorded purged, and every other store was rewritten
   */
  public List<ErasureCertificate> runNow() {
    try {
      return pass();
    } finally {
      reschedule();
    }
  }

  /**
   * One pass over the erasures pending when it starts.
   *
   * <p>The purge lock is held only for the snapshot: taking its write side waits for any erasure in
   * its immediate step and then for nothing, so every erasure in the snapshot has finished its
   * deletions before any store is rewritten. The rewrites run with the lock released, so an erasure
   * arriving meanwhile does its immediate step at once and is left for the next pass: it is not in
   * the snapshot, so it is never recorded purged by this pass, whatever this pass's rewrites
   * happened to see. Passes run one at a time.
   */
  private List<ErasureCertificate> pass() {
    passLock.lock();
    try {
      var ledger = engine.erasureLedger();
      // BEGUN entries first, per segment under that segment's exclusion and the read side of the
      // purge lock only, so an erasure of any other segment never waits for a roll-forward.
      var stuck = rollForwardFailed();
      synchronized (this) {
        stuckBegun = stuck;
      }
      List<ErasureCertificate> pending;
      lock.writeLock().lock();
      try {
        pending = ledger.pending();
      } finally {
        lock.writeLock().unlock();
      }
      if (pending.isEmpty()) {
        return List.of();
      }
      // Backstop (#317): the stamp-filtered deletion again for each erasure's segment, under that
      // segment's exclusion, before anything is compacted. A derivation that straddled the
      // erasure is refused at write time by its read epoch; anything below the epoch that reached
      // a store regardless is deleted here, so the compaction below removes its bytes too.
      var checked = new ArrayList<ErasureCertificate>(pending.size());
      for (var certificate : pending) {
        checked.add(backstop(certificate));
      }
      pending = checked;
      // Each erasure's journal lines below its epoch, marked for this pass's rewrite and counted
      // for its certificate; empty when the journal cannot redact (the certificate then says the
      // erasure is not complete).
      var journalRemoved = new java.util.HashMap<String, java.util.OptionalInt>();
      for (var certificate : pending) {
        journalRemoved.put(
            com.integrallis.memory.api.erasure.ErasureLedger.identityOf(certificate),
            engine.journalRedactedFor(certificate));
      }
      var failures = new ArrayList<RuntimeException>();
      attempt("long-term store, vector index and journal", engine::purgeErasedBytes, failures);
      attempt("sessions", sessions::compactStore, failures);
      for (var step : steps) {
        attempt(step.name(), step.compaction(), failures);
      }
      if (!failures.isEmpty()) {
        var first = failures.getFirst();
        failures.subList(1, failures.size()).forEach(first::addSuppressed);
        throw first;
      }
      var at = clock.instant();
      var purged = new ArrayList<ErasureCertificate>(pending.size());
      // Compare-and-set against the state snapshotted: an entry that changed meanwhile (the
      // restore guard made it pending again with a fresh deadline) is left as it now is.
      var now = new java.util.HashMap<String, ErasureCertificate>();
      for (var entry : ledger.entries()) {
        now.put(com.integrallis.memory.api.erasure.ErasureLedger.identityOf(entry), entry);
      }
      for (var certificate : pending) {
        if (!certificate.equals(
            now.get(com.integrallis.memory.api.erasure.ErasureLedger.identityOf(certificate)))) {
          continue;
        }
        var counted =
            MemoryStore.rolledForward(
                certificate,
                certificate.purgeDeadline(),
                certificate.recordsErased(),
                journalRemoved.getOrDefault(
                    com.integrallis.memory.api.erasure.ErasureLedger.identityOf(certificate),
                    certificate.journalEntriesRedacted()));
        var done = counted.purged(at);
        ledger.record(done);
        // A copy obligation can arrive between the comparison above and the durable write.
        // The ledger retains it and refuses the stale PURGED state; do not return that state.
        if (!ledger
            .find(done.segment().tenantId(), done.requestId())
            .filter(done::equals)
            .isPresent()) {
          continue;
        }
        purged.add(done);
        if (done.purgedLate()) {
          LOG.log(
              System.Logger.Level.WARNING,
              "erasure {0} of segment {1}/{2} purged LATE at {3}, after its deadline {4}",
              done.requestId(),
              done.segment().tenantId(),
              done.segment().scopeId(),
              at,
              done.purgeDeadline());
        }
      }
      synchronized (this) {
        passes++;
      }
      return List.copyOf(purged);
    } finally {
      passLock.unlock();
    }
  }

  private static void attempt(String store, Runnable rewrite, List<RuntimeException> failures) {
    try {
      rewrite.run();
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.ERROR,
          "erasure purge: " + store + " could not be rewritten; its previous file is intact",
          failure);
      failures.add(failure);
    }
  }

  /**
   * Brings the erasures back after a start: the restore guard erases again what a restored backup
   * brought back, then anything past its deadline is purged at once, and the rest is scheduled.
   */
  public Resume resume() {
    int restored;
    int rechecked;
    // The guard runs between passes, never alongside one, so a pass cannot record purged an entry
    // the guard has just made pending again.
    passLock.lock();
    try {
      restored = erasing(this::guard);
      rechecked = erasing(this::recheckPurgedSelections);
    } finally {
      passLock.unlock();
    }
    var ledger = engine.erasureLedger();
    var now = clock.instant();
    var late = 0;
    for (var entry : ledger.pending()) {
      if (!entry.purgeDeadline().isAfter(now)) {
        late++;
      }
    }
    if (late > 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "{0} erasures passed their purge deadline while the process was down; purging now",
          late);
    }
    if (late > 0 || rechecked > 0) {
      try {
        pass();
      } catch (RuntimeException failure) {
        LOG.log(
            System.Logger.Level.ERROR,
            "the purge on start failed; the erasures stay pending and the pass is retried",
            failure);
      }
    }
    reschedule();
    return new Resume(restored, late, ledger.pending().size());
  }

  /**
   * Logical absence is not physical absence: a backup from between deletion and compaction can
   * restore old log values while every selected key is already deleted. Without a storage-bound
   * purge receipt, re-verify selected certificates in one physical pass on a writer's resume. Mark
   * pending first so a failed rewrite cannot leave the old PURGED claim in force.
   */
  private int recheckPurgedSelections() {
    var ledger = engine.erasureLedger();
    var count = 0;
    var deadline = clock.instant().plus(engine.purgeWindow());
    for (var entry : ledger.entries()) {
      if (entry.selection().isPresent() && entry.purgeStatus() == PurgeStatus.PURGED) {
        ledger.record(MemoryStore.pendingFrom(latest(entry), deadline));
        count++;
      }
    }
    return count;
  }

  private int guard() {
    var ledger = engine.erasureLedger();
    var now = clock.instant();
    var restored = 0;
    for (var entry : ledger.entries()) {
      if (entry.purgeStatus() == PurgeStatus.BEGUN) {
        try {
          sessions.exclusive(
              entry.segment(),
              () -> {
                rollForward(entry);
                return null;
              });
        } catch (RuntimeException failure) {
          // One store that cannot be reached must not keep the memory from starting, or stop the
          // guard for the other erasures (#445 review): this one stays BEGUN, never certified,
          // and the next pass tries its roll-forward again.
          guardFailed(entry, failure);
        }
        continue;
      }
      Removed removed;
      try {
        removed = eraseBelowEpoch(entry);
      } catch (RuntimeException failure) {
        // Counted and logged; a pending entry is certified only by a pass, whose backstop re-runs
        // the guards and fails rather than certify. A purged one is made pending again (fourth
        // review): a store its guard could not check may hold a restored backup, and the entry
        // must not stay certified while it might; the backstop retries the guard.
        guardFailed(entry, failure);
        if (entry.purgeStatus() == PurgeStatus.PURGED) {
          ledger.record(MemoryStore.pendingFrom(latest(entry), now.plus(engine.purgeWindow())));
        }
        continue;
      }
      if (removed.total() == 0) {
        continue;
      }
      restored++;
      LOG.log(
          System.Logger.Level.WARNING,
          "erasure {0}: segment {1}/{2} held {3} entries from before its erasure (epoch {4}), as a"
              + " restored backup would; erased them again",
          entry.requestId(),
          entry.segment().tenantId(),
          entry.segment().scopeId(),
          removed.total(),
          entry.segmentEpoch());
      // Pending again: the bytes the guard just deleted are on disk until the next pass. A
      // pending entry keeps its deadline; a purged one gets a fresh window from now.
      var deadline =
          entry.purgeStatus() == PurgeStatus.PENDING
              ? entry.purgeDeadline()
              : now.plus(engine.purgeWindow());
      ledger.record(MemoryStore.pendingFrom(latest(entry), deadline));
    }
    return restored;
  }

  private final java.util.concurrent.atomic.AtomicLong guardFailures =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many times the restore guard failed for an erasure on {@link #resume()} since this was
   * built: each was logged, left the erasure's state as it was, and did not stop the resume.
   */
  public long guardFailures() {
    return guardFailures.get();
  }

  private void guardFailed(ErasureCertificate entry, RuntimeException failure) {
    guardFailures.incrementAndGet();
    LOG.log(
        System.Logger.Level.ERROR,
        "erasure "
            + entry.requestId()
            + " of segment "
            + entry.segment().tenantId()
            + "/"
            + entry.segment().scopeId()
            + ": the restore guard failed on start; the erasure stays "
            + entry.purgeStatus(),
        failure);
  }

  /** What one erasure's epoch-based deletions removed, store by store. */
  private record Removed(long records, int sessions, java.util.OptionalInt journal, int others) {
    long total() {
      return records + sessions + journal.orElse(0) + others;
    }
  }

  private record Checked(ErasureCertificate certificate, long removed) {}

  /**
   * Re-runs the erasure's stamp-filtered deletions in every store but the journal (whose lines the
   * pass counts and removes itself), under the segment's exclusion and the purge lock's read side.
   */
  private ErasureCertificate backstop(ErasureCertificate entry) {
    var checked =
        erasing(
            () ->
                sessions.exclusive(
                    entry.segment(),
                    () -> {
                      if (entry.selection().isPresent()) {
                        requireRecordErasureSupport();
                      }
                      // Freeze restored copy identities while all provenance edges still exist.
                      long removed = sessions.eraseRestored(entry);
                      var current = latest(entry);
                      removed += engine.eraseRestored(current);
                      current = latest(current);
                      RuntimeException failed = null;
                      for (var store : guards) {
                        try {
                          removed += store.eraseRestored(current);
                        } catch (RuntimeException failure) {
                          // Every guard runs; the pass then fails and certifies nothing.
                          if (failed == null) {
                            failed = failure;
                          } else {
                            failed.addSuppressed(failure);
                          }
                        }
                      }
                      if (failed != null) {
                        throw failed;
                      }
                      return new Checked(latest(current), removed);
                    }));
    if (checked.removed() > 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "erasure {0} of segment {1}/{2}: the purge pass found {3} items below its epoch after"
              + " the erasure and deleted them",
          entry.requestId(),
          entry.segment().tenantId(),
          entry.segment().scopeId(),
          checked.removed());
    }
    return checked.certificate();
  }

  private ErasureCertificate latest(ErasureCertificate entry) {
    return engine.erasureLedger().find(entry.segment().tenantId(), entry.requestId()).orElse(entry);
  }

  /** Deletes, in every store, what is stamped below the erasure's epoch. */
  private Removed eraseBelowEpoch(ErasureCertificate entry) {
    if (entry.selection().isPresent()) {
      requireRecordErasureSupport();
    }
    var sessionCount = sessions.eraseRestored(entry);
    entry = latest(entry);
    var records = engine.eraseRestored(entry);
    entry = latest(entry);
    var journal = engine.reRedactJournal(entry);
    if (entry.selection().isPresent() && journal.isEmpty()) {
      throw new IllegalStateException("selected-record journal redaction failed");
    }
    var others = 0;
    // Every guard runs, even after one fails (fourth review): a guard that throws must not leave
    // the stores registered after it unchecked. The failures are thrown together at the end.
    RuntimeException failed = null;
    for (var store : guards) {
      try {
        others += store.eraseRestored(entry);
      } catch (RuntimeException failure) {
        if (failed == null) {
          failed = failure;
        } else {
          failed.addSuppressed(failure);
        }
      }
    }
    if (failed != null) {
      throw failed;
    }
    return new Removed(records, sessionCount, journal, others);
  }

  /**
   * Completes a {@code BEGUN} erasure whose immediate step threw (#317): its deletions are redone
   * by epoch in every store, and it is recorded {@code PENDING} with the counts of what was
   * actually removed, so the certificate says truthfully what this step did ({@code complete} is
   * false only if the journal could not be redacted).
   */
  private void rollForward(ErasureCertificate entry) {
    var removed = eraseBelowEpoch(entry);
    LOG.log(
        System.Logger.Level.WARNING,
        "erasure {0} of segment {1}/{2} had not completed its immediate step; rolled forward,"
            + " {3} records and review items removed",
        entry.requestId(),
        entry.segment().tenantId(),
        entry.segment().scopeId(),
        removed.records());
    engine
        .erasureLedger()
        .record(
            MemoryStore.rolledForward(
                latest(entry), entry.purgeDeadline(), removed.records(), removed.journal()));
  }

  /**
   * Rolls one {@code BEGUN} entry forward under its segment's exclusion, which an erasure in its
   * immediate step holds throughout: so a roll-forward waits for an erasure of the same segment
   * that is still running, and then finds it no longer {@code BEGUN}, and never runs alongside one.
   * Erasures of other segments do not wait.
   */
  private void rollForwardExclusively(ErasureCertificate entry) {
    erasing(
        () ->
            sessions.exclusive(
                entry.segment(),
                () -> {
                  var identity = com.integrallis.memory.api.erasure.ErasureLedger.identityOf(entry);
                  for (var now : engine.erasureLedger().entries()) {
                    if (com.integrallis.memory.api.erasure.ErasureLedger.identityOf(now)
                            .equals(identity)
                        && now.purgeStatus() == PurgeStatus.BEGUN) {
                      rollForward(now);
                    }
                  }
                  return null;
                }));
  }

  /**
   * Rolls forward every {@code BEGUN} entry whose immediate step threw. The roll-forward applies
   * the same epoch rule as the erasure, so it never touches what was written after the erasure's
   * epoch rose, a write after the failed erasure included. A roll-forward that throws leaves its
   * entry {@code BEGUN}, and the scheduler retries with backoff.
   *
   * @return how many could not be rolled forward
   */
  private int rollForwardFailed() {
    var failed = 0;
    for (var entry : engine.erasureLedger().entries()) {
      if (entry.purgeStatus() == PurgeStatus.BEGUN) {
        try {
          rollForwardExclusively(entry);
        } catch (RuntimeException failure) {
          failed++;
          LOG.log(
              System.Logger.Level.ERROR,
              "erasure " + entry.requestId() + " could not be rolled forward; it stays BEGUN",
              failure);
        }
      }
    }
    return failed;
  }

  /** Called after each erasure: a pass may now be due sooner. */
  void erased() {
    reschedule();
  }

  private synchronized void reschedule() {
    if (scheduler == null || scheduler.isShutdown()) {
      return;
    }
    var open =
        engine.erasureLedger().entries().stream()
            .filter(entry -> entry.purgeStatus() != PurgeStatus.PURGED)
            .sorted(java.util.Comparator.comparing(ErasureCertificate::purgeDeadline))
            .toList();
    if (open.isEmpty()) {
      return;
    }
    var now = clock.instant();
    var begun = open.stream().anyMatch(entry -> entry.purgeStatus() == PurgeStatus.BEGUN);
    // A BEGUN entry is rolled forward by the next pass: due at once, unless the last pass could
    // not, in which case the pass backs off as a failed one does.
    var due =
        open.size() >= batch || (begun && stuckBegun == 0)
            ? now
            : open.getFirst().purgeDeadline().minus(margin);
    if (begun && stuckBegun > 0) {
      var factor = 1L << Math.min(stuckBegun - 1, 10);
      var wait = FIRST_RETRY.multipliedBy(factor);
      if (wait.compareTo(LONGEST_RETRY) > 0) {
        wait = LONGEST_RETRY;
      }
      var retry = now.plus(wait);
      due = due.isBefore(retry) ? retry : due;
    }
    schedule(due.isBefore(now) ? now : due);
  }

  private synchronized void schedule(Instant due) {
    if (scheduler == null || scheduler.isShutdown()) {
      return;
    }
    if (next != null && !next.isDone() && nextDue != null && !nextDue.isAfter(due)) {
      return;
    }
    if (next != null) {
      next.cancel(false);
    }
    var delay = Math.max(0, Duration.between(clock.instant(), due).toMillis());
    nextDue = due;
    next = scheduler.schedule(this::scheduledPass, delay, TimeUnit.MILLISECONDS);
  }

  private void scheduledPass() {
    synchronized (this) {
      nextDue = null;
    }
    try {
      pass();
      synchronized (this) {
        consecutiveFailures = 0;
      }
      reschedule();
    } catch (RuntimeException failure) {
      Duration wait;
      synchronized (this) {
        consecutiveFailures++;
        var factor = 1L << Math.min(consecutiveFailures - 1, 10);
        wait = FIRST_RETRY.multipliedBy(factor);
        if (wait.compareTo(LONGEST_RETRY) > 0) {
          wait = LONGEST_RETRY;
        }
      }
      LOG.log(
          System.Logger.Level.ERROR,
          "erasure purge pass failed; the erasures stay pending and the pass is retried in " + wait,
          failure);
      schedule(clock.instant().plus(wait));
    }
  }

  /**
   * Stops scheduling passes and waits, up to 30 seconds, for a pass that is running to finish, so
   * the stores are not closed under it. A pass still running after that is abandoned; its rewrites
   * are crash-safe and its erasures stay pending.
   */
  @Override
  public void close() {
    synchronized (this) {
      if (scheduler != null) {
        scheduler.shutdown();
      }
    }
    try {
      if (scheduler != null) {
        scheduler.awaitTermination(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
      }
      if (passLock.tryLock(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
        passLock.unlock();
      } else {
        LOG.log(
            System.Logger.Level.WARNING,
            "closing while an erasure purge pass is still running; its erasures stay pending");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      if (scheduler != null) {
        scheduler.shutdownNow();
      }
    }
  }
}
