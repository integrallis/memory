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
package com.integrallis.memory.server.access;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.core.MemoryStore;

/**
 * How many current records the store holds above {@link Trust#REPORTED} with nothing recorded as
 * having raised them (#515 review): raised before raised trust was bound to a credential, when any
 * writer holding the server token could raise trust through {@code source}, {@code /audit/verify}
 * or an import, or by code that set trust directly. Those records keep their trust; this count is
 * how an operator learns they exist. {@code /api/v1/config} reports it as {@code
 * trust.raisedWithoutCredentialAtStart}, a number naming no record or segment.
 *
 * <p>What the name's "at start" means (#537): the count is taken once per server run, on its own
 * thread, after the application is ready, so it reads the store as it stands then, while writes are
 * already accepted, not a snapshot from before the first request. No route the server serves raises
 * trust without stamping {@link Trust#RAISED_BY_KEY}, so writes during the count cannot add to it;
 * code in the same process that sets trust directly can, and a record superseded while the count
 * runs may or may not be counted. It is not refreshed afterwards. A closed store, a count that
 * throws, or a thread that cannot start is reported {@value #FAILED}, never a number.
 *
 * <p>A derived record (a summary, a trunk) takes its sources' weakest trust and follows them when
 * they are re-derived, so it is not counted.
 *
 * <p>The count decodes every record, history included, so its cost grows with the store. The server
 * takes it on its own thread once start-up is done ({@link #inBackground}, {@link #start}), never
 * while start-up waits (#529); until it is done {@link #report} says {@value #PENDING}, never a
 * number it has not counted. No write the server accepts raises trust without stamping {@link
 * Trust#RAISED_BY_KEY}, so records written while the count runs cannot add to it.
 */
public final class TrustAudit {

  /** What {@link #report} says until the count is done. */
  public static final String PENDING = "pending";

  /** What {@link #report} says when the count failed; the cause is logged. */
  public static final String FAILED = "failed";

  private final java.util.concurrent.CompletableFuture<Long> count;
  private final Runnable task;

  private TrustAudit(java.util.concurrent.CompletableFuture<Long> count, Runnable task) {
    this.count = count;
    this.task = task;
  }

  /**
   * Counts {@code store}'s current records raised without a recorded cause, now; a count that fails
   * (a closed store included) is {@value #FAILED}.
   */
  public static TrustAudit of(MemoryStore store) {
    var count = new java.util.concurrent.CompletableFuture<Long>();
    try {
      count.complete(countIn(store));
    } catch (RuntimeException e) {
      count.completeExceptionally(e);
    }
    return new TrustAudit(count, () -> {});
  }

  /**
   * An audit of {@code store} that counts on a thread from {@code threads} once {@link #start}ed,
   * and hands the count to {@code onCounted}.
   */
  public static TrustAudit inBackground(
      MemoryStore store,
      java.util.concurrent.ThreadFactory threads,
      java.util.function.LongConsumer onCounted) {
    var count = new java.util.concurrent.CompletableFuture<Long>();
    var started = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable run =
        () -> {
          long counted;
          try {
            counted = countIn(store);
          } catch (RuntimeException | Error e) {
            count.completeExceptionally(e);
            System.err.println("[memory-server] trust audit failed: " + e);
            return;
          }
          count.complete(counted);
          try {
            onCounted.accept(counted);
          } catch (RuntimeException e) {
            // The count stands; only reporting it failed (#537).
            System.err.println("[memory-server] trust audit: reporting the count failed: " + e);
          }
        };
    Runnable start =
        () -> {
          if (started.compareAndSet(false, true)) {
            // A thread that cannot be created or started (a null from the factory, the JVM out of
            // native threads) fails the audit, so /config says failed instead of pending for ever,
            // and never escapes to the caller: the server's ready listener (#537).
            try {
              var thread = threads.newThread(run);
              if (thread == null) {
                throw new IllegalStateException("the trust audit's thread factory made no thread");
              }
              thread.start();
            } catch (RuntimeException | Error e) {
              count.completeExceptionally(e);
              System.err.println(
                  "[memory-server] trust audit failed: its thread did not start: " + e);
            }
          }
        };
    return new TrustAudit(count, start);
  }

  /** Starts the count, once; a no-op for an audit already counted or started. */
  public void start() {
    task.run();
  }

  private static long countIn(MemoryStore store) {
    requireOpen(store);
    var count = 0L;
    for (var segment : store.segments()) {
      for (var record : store.records(segment)) {
        if (raisedWithoutCause(record)) {
          count++;
        }
      }
    }
    // Closed while counting: what was read may be partial, so it is not a count.
    requireOpen(store);
    return count;
  }

  private static void requireOpen(MemoryStore store) {
    if (store.isClosed()) {
      throw new IllegalStateException("the store is closed");
    }
  }

  /**
   * Whether {@code record} is current, above REPORTED, not derived, and names nothing that raised
   * it.
   */
  static boolean raisedWithoutCause(MemoryRecord record) {
    return record.validity().isCurrentRecord()
        && record.validity().isOpenValidity()
        && Trust.of(record.metadata()).compareTo(Trust.REPORTED) > 0
        && !record.metadata().containsKey(Trust.RAISED_BY_KEY)
        && !record.metadata().containsKey(Derivation.DERIVED_FROM_KEY);
  }

  /**
   * The count taken at start.
   *
   * @throws IllegalStateException while it is still {@value #PENDING}, or when it failed
   */
  public long raisedWithoutCredential() {
    if (!count.isDone() || count.isCompletedExceptionally()) {
      throw new IllegalStateException("trust audit is " + report());
    }
    return count.join();
  }

  /** What {@code /api/v1/config} reports: the count, {@value #PENDING} or {@value #FAILED}. */
  public String report() {
    if (!count.isDone()) {
      return PENDING;
    }
    if (count.isCompletedExceptionally()) {
      return FAILED;
    }
    return String.valueOf(count.join());
  }
}
