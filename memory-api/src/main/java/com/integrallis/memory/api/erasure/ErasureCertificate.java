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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * Evidence that a subject's memories were erased: what was covered, when, how, and on whose
 * request.
 *
 * <p>Erasure is the one operation whose <em>completion</em> has to be demonstrable to someone other
 * than the system that performed it, so it returns a record rather than nothing. The certificate is
 * the stable contract across storage tiers: an embedded store deletes records and an encrypted
 * store destroys a key, but both answer the same question in the same shape.
 *
 * @param segment the segment erased
 * @param requestId the erasure request this fulfils, for correlation with the original demand
 * @param erasedAt when erasure completed
 * @param recordsErased how many memories were covered
 * @param method how the data was rendered unrecoverable
 * @param issuedBy who performed the erasure
 * @param journalEntriesRedacted how many admission-journal entries naming the segment were removed,
 *     or empty if the journal could not be redacted and may still name the subject. See {@link
 *     #complete()} — this is the field that distinguishes a finished erasure from one with a manual
 *     step outstanding, and it is reported rather than thrown because the records are already gone
 *     by the time it is known.
 */
public record ErasureCertificate(
    MemoryScope segment,
    String requestId,
    Instant erasedAt,
    long recordsErased,
    ErasureMethod method,
    String issuedBy,
    OptionalInt journalEntriesRedacted) {

  public ErasureCertificate {
    Objects.requireNonNull(segment, "segment");
    requestId = requireNonBlank(requestId, "requestId");
    Objects.requireNonNull(erasedAt, "erasedAt");
    if (recordsErased < 0L) {
      throw new IllegalArgumentException("recordsErased must be non-negative: " + recordsErased);
    }
    Objects.requireNonNull(method, "method");
    issuedBy = requireNonBlank(issuedBy, "issuedBy");
    Objects.requireNonNull(journalEntriesRedacted, "journalEntriesRedacted");
  }

  /**
   * Whether every place the subject was written down was actually reached.
   *
   * <p>An erasure can destroy every record and still be incomplete, because the admission journal
   * records {@code subject} and {@code predicate} for the decisions it describes. When this is
   * false the records are gone and the trail is not, and the difference is exactly what an operator
   * has to act on. It exists so that "we erased them" cannot be said without checking.
   */
  public boolean complete() {
    return journalEntriesRedacted.isPresent();
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
