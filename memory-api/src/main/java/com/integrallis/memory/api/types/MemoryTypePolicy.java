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
package com.integrallis.memory.api.types;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * How one memory type is handled — the techniques, parameterised per type rather than per server.
 *
 * <p><b>Why this exists.</b> Everything this project has measured as mattering is currently a
 * <em>server-wide</em> setting: claim extraction (+0.335 on multi-hop, E71), retrieval breadth
 * (+0.110 at k=40, E75), graph depth (+0.065, saturating at 1–2 hops, E71), and narration (33%
 * fewer tokens for identical evidence, E50). A deployment that wants contracts stored as
 * superseding claims <em>and</em> support tickets stored as plain episodic text cannot have both:
 * it picks one configuration and lives with it.
 *
 * <p>The support-ticket case is the one that makes the feature. It needs to say <b>"do not atomise
 * this"</b> — a ticket body is not a set of claims, and supersession over it would be wrong. Being
 * able to decline a technique is worth as much as being able to apply it.
 *
 * <p><b>Every field is optional and unset means inherit.</b> A type that overrides nothing behaves
 * exactly as the server does today, which is the configuration every row in {@code EVIDENCE.md} was
 * measured under. There is no "default policy" that quietly differs from the server default.
 *
 * <p><b>Only knobs that are actually applied appear here.</b> This project has twice measured a
 * stage that turned out never to have run, and the rule it wrote down is that a toggle which
 * silently does nothing is worse than no toggle: it yields a number that reads "this does not
 * matter" when the truth is "this never happened". Contradiction detection, trust floors and
 * consolidation are deliberately <em>absent</em> until they are wired and their effect is pinned by
 * a test — see {@code docs/proposals/vertical-memory-types.md} §5.
 *
 * <p><b>Two knobs today, and the reason for exactly two.</b> Graph depth and trunk narration are
 * equally worth parameterising — E71 and E50 measure both — but {@code Memory.recall} takes no
 * per-call {@link com.integrallis.memory.api.query.RetrievalSettings}, so a per-type value could be
 * declared and could not be honoured. Declaring it anyway would produce precisely the artefact this
 * project has been burned by twice: a setting that reads as configured and does nothing. They
 * arrive when the settings are plumbed through retrieval, not before.
 *
 * @param extractClaims whether documents of this type are atomised into claims. Unset inherits the
 *     server's fact-extraction setting.
 * @param retrieveNum how many records a search of this type returns. Unset inherits the request.
 * @param conflictBearing whether memories of this type participate in claim supersession. When
 *     {@code false}, a candidate with the same subject and predicate as an incumbent is stored
 *     beside it, not retiring it. Unset defaults to {@code false} for safety: a type that does not
 *     declare itself conflict-bearing is treated as episodic, which is the conservative default per
 *     #39.
 */
public record MemoryTypePolicy(
    Optional<Boolean> extractClaims,
    Optional<Integer> retrieveNum,
    Optional<Boolean> conflictBearing) {

  public MemoryTypePolicy {
    if (extractClaims == null || retrieveNum == null || conflictBearing == null) {
      throw new IllegalArgumentException("policy fields are Optional and must not be null");
    }
    retrieveNum.ifPresent(
        value -> {
          if (value < 1) {
            throw new IllegalArgumentException("retrieveNum must be positive: " + value);
          }
        });
  }

  /** Overrides nothing — the server's configuration, unchanged. The default for every built-in. */
  public static MemoryTypePolicy inherit() {
    return new MemoryTypePolicy(Optional.empty(), Optional.empty(), Optional.empty());
  }

  /** Whether this policy changes anything at all. */
  public boolean inheritsEverything() {
    return extractClaims.isEmpty() && retrieveNum.isEmpty() && conflictBearing.isEmpty();
  }

  public MemoryTypePolicy withExtractClaims(boolean value) {
    return new MemoryTypePolicy(Optional.of(value), retrieveNum, conflictBearing);
  }

  public MemoryTypePolicy withRetrieveNum(int value) {
    return new MemoryTypePolicy(extractClaims, Optional.of(value), conflictBearing);
  }

  /** Whether memories of this type participate in claim supersession (#39). */
  public MemoryTypePolicy withConflictBearing(boolean value) {
    return new MemoryTypePolicy(extractClaims, retrieveNum, Optional.of(value));
  }

  /**
   * The overrides, as ordered key/value pairs, for reporting.
   *
   * <p>Reported rather than merely stored: a per-type policy that changes extraction without saying
   * so is the same failure as a stage that never runs, arriving through configuration instead of
   * through a bug. `/api/v1/config` prints this table, and any result measured under a type that
   * overrides something must record which.
   */
  public Map<String, String> overrides() {
    var out = new LinkedHashMap<String, String>();
    extractClaims.ifPresent(v -> out.put("extractClaims", String.valueOf(v)));
    retrieveNum.ifPresent(v -> out.put("retrieveNum", String.valueOf(v)));
    conflictBearing.ifPresent(v -> out.put("conflictBearing", String.valueOf(v)));
    return out;
  }

  /** One line naming every override, or {@code inherits} when there are none. */
  public String describe() {
    var overrides = overrides();
    if (overrides.isEmpty()) {
      return "inherits";
    }
    var out = new StringBuilder();
    overrides.forEach(
        (key, value) -> {
          if (!out.isEmpty()) {
            out.append(' ');
          }
          out.append(key).append('=').append(value);
        });
    return out.toString();
  }
}
