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
package com.integrallis.memory.api.extraction;

/**
 * Whether extracted records carry speaker attribution, and whether the speaker decides a
 * contradiction (#269).
 *
 * <ul>
 *   <li>{@code off} — no attribution metadata; the default.
 *   <li>{@code record} — {@value #ASSERTED_BY_KEY} on every extracted record: {@code document} on
 *       the document path; on the session path the role of the turns the memory came from when they
 *       share one ({@code user}, {@code assistant}, {@code tool}), otherwise {@code unknown}. A
 *       restatement merged as support takes {@link #merged} speakers, so an assistant's echo of a
 *       user's claim never demotes it. No behaviour changes.
 *   <li>{@code speaker-precedence} — as {@code record}, and in addition an assistant-asserted claim
 *       never overrides a user-asserted claim: the contradiction is written beside the user's
 *       claim, which stays current, and goes to review. No trust level changes. A speaker that is
 *       neither ({@code document}, {@code tool}, {@code unknown}, or none recorded) neither gains
 *       precedence over a user claim nor is blocked by it.
 * </ul>
 */
public enum ExtractionAttribution {
  OFF("off"),
  RECORD("record"),
  SPEAKER_PRECEDENCE("speaker-precedence");

  /** Metadata key naming who asserted an extracted record. */
  public static final String ASSERTED_BY_KEY = "assertedBy";

  /** {@value #ASSERTED_BY_KEY} of a claim the application user made. */
  public static final String USER = "user";

  /** {@value #ASSERTED_BY_KEY} of a claim the assistant made. */
  public static final String ASSISTANT = "assistant";

  /** {@value #ASSERTED_BY_KEY} of a claim a tool result made. */
  public static final String TOOL = "tool";

  /** {@value #ASSERTED_BY_KEY} of a claim extracted from a stored document. */
  public static final String DOCUMENT = "document";

  /**
   * {@value #ASSERTED_BY_KEY} of a claim whose extraction pass mixed speakers and that names no
   * single turn, so no one speaker can be said to have made it.
   */
  public static final String UNKNOWN = "unknown";

  private final String id;

  ExtractionAttribution(String id) {
    this.id = id;
  }

  /** The value as it is configured and reported. */
  public String id() {
    return id;
  }

  /**
   * The value {@code value} names, ignoring case and surrounding space.
   *
   * @throws IllegalArgumentException naming the valid values, for any other name
   */
  public static ExtractionAttribution parse(String value) {
    var wanted = value == null ? "" : value.strip();
    for (var candidate : values()) {
      if (candidate.id.equalsIgnoreCase(wanted)) {
        return candidate;
      }
    }
    throw new IllegalArgumentException(
        "unknown extraction attribution '" + value + "'; valid values: " + validValues());
  }

  /** The valid values, comma-separated, in declaration order. */
  public static String validValues() {
    return String.join(
        ", ", java.util.Arrays.stream(values()).map(ExtractionAttribution::id).toList());
  }

  /**
   * Whether this policy keeps {@code incumbent}'s claim current against {@code candidate}'s: only
   * under {@link #SPEAKER_PRECEDENCE}, and only for an assistant-asserted candidate against a
   * user-asserted incumbent.
   */
  public boolean holdsAgainst(
      java.util.Map<String, String> candidate, java.util.Map<String, String> incumbent) {
    return this == SPEAKER_PRECEDENCE
        && ASSISTANT.equals(candidate.get(ASSERTED_BY_KEY))
        && USER.equals(incumbent.get(ASSERTED_BY_KEY));
  }

  /**
   * Who asserted a claim two statements of it name (#269): the user when either is the user's, so
   * an assistant's echo or restatement never takes a user's claim from them; their speaker when
   * they agree; {@link #UNKNOWN} when they differ and neither is the user. A side with no speaker
   * recorded (attribution off when it was stored) leaves the other's.
   *
   * @return the merged speaker, or null when neither records one
   */
  public static String merged(String first, String second) {
    if (first == null) {
      return second;
    }
    if (second == null) {
      return first;
    }
    if (USER.equals(first) || USER.equals(second)) {
      return USER;
    }
    return first.equals(second) ? first : UNKNOWN;
  }
}
