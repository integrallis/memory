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
 * How many current records the store held at start above {@link Trust#REPORTED} with nothing
 * recorded as having raised them (#515 review): raised before raised trust was bound to a
 * credential, when any writer holding the server token could raise trust through {@code source},
 * {@code /audit/verify} or an import, or by code that set trust directly. Those records keep their
 * trust; this count is how an operator learns they exist. {@code /api/v1/config} reports it as
 * {@code trust.raisedWithoutCredentialAtStart}, a number naming no record or segment.
 *
 * <p>A derived record (a summary, a trunk) takes its sources' weakest trust and follows them when
 * they are re-derived, so it is not counted. Counted once, when the server starts: no write the
 * server accepts afterwards raises trust without stamping {@link Trust#RAISED_BY_KEY}.
 */
public final class TrustAudit {

  private final long raisedWithoutCredential;

  private TrustAudit(long raisedWithoutCredential) {
    this.raisedWithoutCredential = raisedWithoutCredential;
  }

  /** Counts {@code store}'s current records raised without a recorded cause. */
  public static TrustAudit of(MemoryStore store) {
    var count = 0L;
    for (var segment : store.segments()) {
      for (var record : store.records(segment)) {
        if (raisedWithoutCause(record)) {
          count++;
        }
      }
    }
    return new TrustAudit(count);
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

  /** The count taken at start. */
  public long raisedWithoutCredential() {
    return raisedWithoutCredential;
  }
}
