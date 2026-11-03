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
package com.integrallis.memory.api.temporal;

import com.integrallis.memory.api.provenance.WriteAuthority;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Something happened in the world that ends some claims (#26): a fix merged, a deploy landed, a
 * ticket closed. "I updated it. The problem is solved. Go away." — the right expiry for a claim
 * about a bug is the fix, not a clock, and a TTL destroys the evidence that the claim ever held.
 *
 * <p>An event names the claims it ends by subject and a predicate pattern (exact, or with {@code *}
 * matching any run of characters; every other character is literal), and closes their validity with
 * its reason at {@code occurredAt}, known from {@code recordedAt}. Closure is never deletion: the
 * claims stay answerable as of earlier times, and a later claim reopens the fact.
 *
 * @param source what reported the event (a webhook name, "ci", a watcher)
 * @param subject the claims' subject
 * @param predicatePattern which of the subject's predicates the event ends
 * @param reason the closure's reason
 * @param occurredAt when it happened in the world (valid time)
 * @param recordedAt when this system learned of it (transaction time)
 * @param authority whose authority the closure carries (#22)
 * @param reference a pointer for an auditor — the PR, the deploy id
 */
public record InvalidationEvent(
    String source,
    String subject,
    String predicatePattern,
    InvalidationReason reason,
    Instant occurredAt,
    Instant recordedAt,
    WriteAuthority authority,
    String reference) {

  public InvalidationEvent {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(predicatePattern, "predicatePattern");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(recordedAt, "recordedAt");
    Objects.requireNonNull(authority, "authority");
    reference = reference == null ? "" : reference;
  }

  /** Whether the event ends a claim with this predicate. */
  public boolean matches(String predicate) {
    return predicate != null && Pattern.matches(regexOf(predicatePattern), predicate);
  }

  /** {@code *} is any run of characters; every other character, a dot included, is literal. */
  private static String regexOf(String pattern) {
    var out = new StringBuilder();
    var parts = pattern.split("\\*", -1);
    for (var i = 0; i < parts.length; i++) {
      if (i > 0) {
        out.append(".*");
      }
      out.append(Pattern.quote(parts[i]));
    }
    return out.toString();
  }
}
