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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The second step of an erasure (#317): one batched pass that physically removes every pending
 * erasure's bytes from every file-backed store, by its deadline.
 *
 * <p>An erasure hides its segment at once and records itself in the {@link
 * com.integrallis.memory.api.erasure.ErasureLedger ledger} as pending, with a {@code purgeDeadline}
 * of {@code erasedAt} plus the purge window. A pass rewrites each store once, however many erasures
 * are pending: the long-term document log and vector index and the journal ({@link
 * MemoryStore#purgeErasedBytes}), the session log, and every {@linkplain #addStep step} a
 * deployment registered (memory-server registers {@code structured.log}). Each rewrite is
 * crash-safe (temporary file forced to the device, atomic rename, directory forced). Only when
 * every one has succeeded are the pending entries recorded {@code PURGED}, with {@code purgedAt}; a
 * pass that fails leaves them pending and is retried.
 *
 * <p><b>When a pass runs.</b> When the oldest pending deadline is {@code margin} away, or at once
 * when {@code batch} erasures are pending, on a daemon thread; or when {@link #runNow()} is called.
 * After a restart {@link #resume()} purges at once anything whose deadline passed while the process
 * was down, and logs it as late.
 *
 * <p><b>Restore guard.</b> {@link #resume()} also re-erases any data a ledger entry's segment holds
 * from before that erasure, which only a restored backup can hold, and records the entry pending
 * again.
 */
public final class ErasurePurge implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(ErasurePurge.class.getName());

  /** Wait after a failed pass before the next attempt, so a failing store is not hammered. */
  private static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(1);

  /** A store rewrite a deployment adds to every pass. */
  public record Step(String name, Runnable compaction) {
    public Step {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(compaction, "compaction");
    }
  }

  /** What {@link #resume()} found and did. */
  public record Resume(int segmentsRestored, int purgedLate, int stillPending) {}

  private final MemoryStore engine;
  private final WorkingMemorySessions sessions;
  private final Clock clock;
  private final Duration margin;
  private final int batch;
  private final List<Step> steps = new CopyOnWriteArrayList<>();

  /**
   * Erasures hold the read side, a pass the write side: a pass never runs between an erasure's
   * redaction of the journal and its ledger entry, so it cannot record an erasure purged whose
   * bytes it did not see.
   */
  final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

  private final ScheduledExecutorService scheduler;
  private ScheduledFuture<?> next;
  private Instant nextDue;
  private long passes;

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
    this.scheduler =
        scheduled
            ? Executors.newSingleThreadScheduledExecutor(
                runnable -> {
                  var thread = new Thread(runnable, "memory-erasure-purge");
                  thread.setDaemon(true);
                  return thread;
                })
            : null;
  }

  /**
   * Adds a store rewrite to every pass, after the built-in ones. It must remove what erasures
   * deleted from its store, crash-safely, and throw if it cannot; the pass then records nothing
   * purged.
   */
  public void addStep(String name, Runnable compaction) {
    steps.add(new Step(name, compaction));
  }

  /** The latest state of the erasure fulfilling {@code requestId}, if any. */
  public Optional<ErasureCertificate> status(String requestId) {
    return engine.erasureLedger().find(requestId);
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

  /**
   * Runs a pass now: rewrites every store once and records every pending erasure purged.
   *
   * @return the certificates the pass purged, now {@code PURGED}; empty when none was pending
   * @throws RuntimeException from a store that could not be rewritten; nothing is recorded purged
   */
  public List<ErasureCertificate> runNow() {
    try {
      return pass();
    } finally {
      reschedule();
    }
  }

  private List<ErasureCertificate> pass() {
    lock.writeLock().lock();
    try {
      var ledger = engine.erasureLedger();
      var pending = ledger.pending();
      if (pending.isEmpty()) {
        return List.of();
      }
      engine.purgeErasedBytes();
      sessions.compactStore();
      for (var step : steps) {
        step.compaction().run();
      }
      var at = clock.instant();
      var purged = new ArrayList<ErasureCertificate>(pending.size());
      for (var certificate : pending) {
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
      lock.writeLock().unlock();
    }
  }

  /**
   * Brings the erasures back after a start: re-erases what a restored backup brought back, then
   * purges at once if any deadline has passed, and schedules the rest.
   */
  public Resume resume() {
    var ledger = engine.erasureLedger();
    var now = clock.instant();
    var restored = 0;
    for (var entry : ledger.entries()) {
      var segment = entry.segment();
      var found =
          engine.eraseRestored(segment, entry.erasedAt())
              + sessions.eraseRestored(segment, entry.erasedAt());
      if (found > 0) {
        restored++;
        LOG.log(
            System.Logger.Level.WARNING,
            "erasure {0}: segment {1}/{2} held {3} records or sessions from before its erasure at"
                + " {4}, as a restored backup would; erased them again",
            entry.requestId(),
            segment.tenantId(),
            segment.scopeId(),
            found,
            entry.erasedAt());
        var deadline = now.plus(engine.purgeWindow());
        ledger.record(
            new ErasureCertificate(
                segment,
                entry.requestId(),
                entry.erasedAt(),
                entry.recordsErased(),
                entry.method(),
                entry.issuedBy(),
                entry.journalEntriesRedacted(),
                com.integrallis.memory.api.erasure.PurgeStatus.PENDING,
                deadline,
                Optional.empty()));
      }
    }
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
      pass();
    }
    reschedule();
    return new Resume(restored, late, ledger.pending().size());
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
      reschedule();
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.ERROR,
          "erasure purge pass failed; the erasures stay pending and the pass is retried",
          failure);
      schedule(clock.instant().plus(RETRY_AFTER_FAILURE));
    }
  }

  @Override
  public synchronized void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }
}
