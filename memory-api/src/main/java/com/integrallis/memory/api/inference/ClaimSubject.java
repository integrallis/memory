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
package com.integrallis.memory.api.inference;

import java.util.Locale;
import java.util.Objects;

/**
 * Reduces a claim's subject to the key contradiction detection compares.
 *
 * <p>A claim is identified by {@code (subject, predicate)} and the two are compared literally, so
 * "Roy Rogers" and "roy rogers" naming the same person must produce one key or a later claim cannot
 * supersede the earlier one. The predicate half is {@link PredicateResolver}'s. This is the subject
 * half, the rule fact extraction has always applied, and lives here so that every writer of a claim
 * key (the extractor, a claim stated over REST, the command line's embedded store) applies the same
 * function rather than a copy of it (#193).
 */
public final class ClaimSubject {

  private ClaimSubject() {}

  /**
   * The subject as a claim key: trimmed, lowercased, each run of whitespace one hyphen.
   *
   * @param subject a subject as written
   * @return its key; empty when the subject is blank
   */
  public static String key(String subject) {
    return Objects.requireNonNull(subject, "subject")
        .trim()
        .toLowerCase(Locale.ROOT)
        .replaceAll("\\s+", "-");
  }
}
