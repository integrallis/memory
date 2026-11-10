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
        var done = certificate.purged(at);
        ledger.record(done);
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
    // The guard runs between passes, never alongside one, so a pass cannot record purged an entry
    // the guard has just made pending again.
    passLock.lock();
    try {
      restored = erasing(this::guard);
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
      try {
        pass();
      } catch (RuntimeException failure) {
        LOG.log(
            System.Logger.Level.ERROR,
            "the late purge on start failed; the erasures stay pending and the pass is retried",
            failure);
      }
    }
    reschedule();
    return new Resume(restored, late, ledger.pending().size());
  }

  private int guard() {
    var ledger = engine.erasureLedger();
    var now = clock.instant();
    var restored = 0;
    for (var entry : ledger.entries()) {
      var segment = entry.segment();
      var epoch = entry.segmentEpoch();
      var found =
          engine.eraseRestored(segment, epoch)
              + sessions.eraseRestored(segment, epoch)
              + engine.reRedactJournal(entry);
      for (var store : guards) {
        found += store.eraseRestored(entry);
      }
      if (entry.purgeStatus() == PurgeStatus.BEGUN) {
        // Rolled forward: the deletions are redone by epoch above, in every store, so the
        // obligation is now an ordinary pending purge.
        LOG.log(
            System.Logger.Level.WARNING,
            "erasure {0} of segment {1}/{2} had not completed its immediate step; rolled forward",
            entry.requestId(),
            segment.tenantId(),
            segment.scopeId());
        ledger.record(MemoryStore.pendingFrom(entry, entry.purgeDeadline()));
        continue;
      }
      if (found == 0) {
        continue;
      }
      restored++;
      LOG.log(
          System.Logger.Level.WARNING,
          "erasure {0}: segment {1}/{2} held {3} entries from before its erasure (epoch {4}), as a"
              + " restored backup or a crash before its deletions would; erased them again",
          entry.requestId(),
          segment.tenantId(),
          segment.scopeId(),
          found,
          epoch);
      // Pending again: the bytes the guard just deleted are on disk until the next pass. A
      // pending entry keeps its deadline; a purged one gets a fresh window from now.
      var deadline =
          entry.purgeStatus() == PurgeStatus.PENDING
              ? entry.purgeDeadline()
              : now.plus(engine.purgeWindow());
      ledger.record(MemoryStore.pendingFrom(entry, deadline));
    }
    return restored;
  }

  /** Called after each erasure: a pass may now be due sooner. */
  void erased() {
    reschedule();
  }

  private synchronized void reschedule() {
    if (scheduler == null || scheduler.isShutdown()) {
      return;
    }
    var pending = engine.erasureLedger().pending();
    if (pending.isEmpty()) {
      return;
    }
    var now = clock.instant();
    var due = pending.size() >= batch ? now : pending.getFirst().purgeDeadline().minus(margin);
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
