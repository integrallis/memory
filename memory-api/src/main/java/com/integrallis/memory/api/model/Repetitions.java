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

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * "Strengthen on repetition" as an admission counter (#85, owner decision "all three"): how many
 * times a memory was stated again after it was stored, and when last. Written only while the
 * store's repetition counter is on ({@code MemoryStore.repetitionCounter}), on the memory an exact
 * duplicate repeats, so the repeat stays one memory. Both keys are bookkeeping, not content: like
 * the write authority they are outside {@link MemoryRecord#contentHash()}, so counting never turns
 * a memory into a new version and never stops it deduplicating. Decay reads the count as strength:
 * a memory stated {@code n} extra times decays with {@code n + 1} times its type's half-life, from
 * the later of its last access and its last repetition. An update is a new version, and a new
 * version starts its own count: the keys are reserved to the engine, so they are not carried onto
 * it, even when the text is unchanged.
 */
public final class Repetitions {

  /** Metadata key: the number of exact repetitions counted after the first statement. */
  public static final String KEY = "memory.repetitions";

  /** Metadata key: the ISO-8601 instant of the last counted repetition. */
  public static final String REPEATED_AT_KEY = "memory.repeatedAt";

  private Repetitions() {}

  /** The counted repetitions; 0 when none were counted or the value is unreadable. */
  public static long count(Map<String, String> metadata) {
    var value = metadata == null ? null : metadata.get(KEY);
    if (value == null) {
      return 0;
    }
    try {
      return Math.max(0, Long.parseLong(value.strip()));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /** When the last counted repetition was admitted, when one was. */
  public static Optional<Instant> lastRepeatedAt(Map<String, String> metadata) {
    var value = metadata == null ? null : metadata.get(REPEATED_AT_KEY);
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(value.strip()));
    } catch (java.time.format.DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /** Whether {@code key} is one of this counter's bookkeeping keys, outside content identity. */
  public static boolean isKey(String key) {
    return KEY.equals(key) || REPEATED_AT_KEY.equals(key);
  }
}
