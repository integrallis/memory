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
package com.integrallis.memory.store.vectors;

import com.integrallis.vectors.db.GenerationCommitEvent;
import com.integrallis.vectors.db.GenerationShippingSubscriber;
import com.integrallis.vectors.db.GenerationSubscriber;

/**
 * Keeps the latest checkpoint alive for a later floor attempt to retry. The ordinary shipper
 * releases failed uploads too; without this extra lifetime, a quiet floor could never retry one.
 * Only the latest generation needs retaining: every newer generation includes the earlier writes.
 */
final class FloorVectorShipping implements GenerationSubscriber, AutoCloseable {
  private final GenerationShippingSubscriber delegate;
  private Pending latest;
  private boolean closed;

  FloorVectorShipping(GenerationShippingSubscriber delegate) {
    this.delegate = delegate;
  }

  @Override
  public void onGenerationCommitted(GenerationCommitEvent event) {
    onGenerationCommitted(event, () -> {});
  }

  @Override
  public synchronized void onGenerationCommitted(GenerationCommitEvent event, Lease lease) {
    if (closed) {
      lease.close();
      throw new IllegalStateException("floor vector shipper is closed");
    }
    if (latest != null) latest.retire();
    latest = new Pending(event, lease);
    latest.submit();
  }

  /**
   * Called only when this producer has not confirmed this checkpoint; never duplicates an active
   * put.
   */
  synchronized void retry(long generation) {
    if (!closed
        && latest != null
        && latest.event.generationNumber() == generation
        && !latest.inFlight) {
      latest.submit();
    }
  }

  synchronized boolean finished(long generation) {
    // Uploads run in order. Once a newer upload finishes, no earlier upload is still pending.
    // The floor may have captured an older target before an erasure published the newer one;
    // if both failed, that waiter must release so the next floor attempt can retry the latest.
    // Completion is never proof of durability: the caller separately checks confirmed shipping.
    return latest != null && latest.event.generationNumber() >= generation && !latest.inFlight;
  }

  @Override
  public void close() {
    synchronized (this) {
      if (closed) return;
      closed = true;
      if (latest != null) latest.retire();
    }
    // No monitor held while draining: completion callbacks acquire it to release their leases.
    delegate.close();
  }

  private final class Pending {
    private final GenerationCommitEvent event;
    private final Lease lease;
    private boolean inFlight;
    private boolean retired;

    private Pending(GenerationCommitEvent event, Lease lease) {
      this.event = event;
      this.lease = lease;
    }

    private void submit() {
      inFlight = true;
      try {
        delegate.onGenerationCommitted(event, this::finished);
      } catch (RuntimeException e) {
        inFlight = false;
        retire();
        throw e;
      }
    }

    private void retire() {
      retired = true;
      if (!inFlight) lease.close();
    }

    private void finished() {
      synchronized (FloorVectorShipping.this) {
        inFlight = false;
        if (retired) lease.close();
      }
    }
  }
}
