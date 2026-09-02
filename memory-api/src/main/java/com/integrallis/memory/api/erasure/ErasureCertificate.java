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
 */
public record ErasureCertificate(
    MemoryScope segment,
    String requestId,
    Instant erasedAt,
    long recordsErased,
    ErasureMethod method,
    String issuedBy) {

  public ErasureCertificate {
    Objects.requireNonNull(segment, "segment");
    requestId = requireNonBlank(requestId, "requestId");
    Objects.requireNonNull(erasedAt, "erasedAt");
    if (recordsErased < 0L) {
      throw new IllegalArgumentException("recordsErased must be non-negative: " + recordsErased);
    }
    Objects.requireNonNull(method, "method");
    issuedBy = requireNonBlank(issuedBy, "issuedBy");
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
