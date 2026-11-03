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
package com.integrallis.memory.api.model;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The lifecycle stage an author declared for a memory (#58), under OKF's own key and values: {@code
 * status: draft | stable | deprecated}.
 *
 * <p><b>Authored, not derived.</b> The store derives whether a memory is <em>current</em> from its
 * validity window, and nothing here changes that: a {@code deprecated} memory is still current
 * until a claim closes it, and a {@code stable} one can be closed by a contradiction like any
 * other. What this records is the author's statement about the text: a draft not yet settled, a
 * stable reference, a deprecated one kept for whoever still meets it. Retrieval surfaces it so the
 * reader can weigh it; it does not filter on it. A deployment that wants a deprecated memory gone
 * closes it, which is a claim with a reason and a time, rather than having a label silently hide it
 * from recall.
 *
 * <p>Carried on the record's metadata under {@link #KEY}, like {@code Trust} and {@code
 * WriteAuthority}, so the record shape and its codec are untouched. It is part of the content hash:
 * see {@link MemoryRecord#contentHash()}.
 */
public enum AuthoredStatus {

  /** Written down but not yet settled. */
  DRAFT,

  /** Settled: the author stands behind it. */
  STABLE,

  /** Kept for reference; the author no longer recommends it. */
  DEPRECATED;

  /** Metadata key carrying the authored status. OKF's key, verbatim. Absent means unauthored. */
  public static final String KEY = "status";

  /**
   * The status a memory's metadata declares.
   *
   * @return the declared status, or empty when none is declared or the value is not one of OKF's
   *     three. Empty rather than a default, because "the author said nothing" and "the author said
   *     stable" are different statements; and empty rather than an exception, because nothing gates
   *     on this value, so an unreadable label must not make the memory unreadable.
   */
  public static Optional<AuthoredStatus> of(Map<String, String> metadata) {
    if (metadata == null) {
      return Optional.empty();
    }
    return parse(metadata.get(KEY));
  }

  /** One status by its OKF spelling, in any case, surrounding space ignored. */
  public static Optional<AuthoredStatus> parse(String declared) {
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    var wanted = declared.strip().toLowerCase(Locale.ROOT);
    for (var status : values()) {
      if (status.declared().equals(wanted)) {
        return Optional.of(status);
      }
    }
    return Optional.empty();
  }

  /** The status as OKF writes it, and as it is stored: lower case. */
  public String declared() {
    return name().toLowerCase(Locale.ROOT);
  }
}
