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
package com.integrallis.memory.api.query;

import java.util.List;
import java.util.Objects;

/**
 * A recall replayed from its recorded {@link RecallManifest} (#523): the same request, read at the
 * recorded valid-time and known-at instants and scored at the recorded evaluation instant, without
 * touching, under the caller's authorisation as it is now, compared with what was recorded.
 *
 * <p>A known-at read rebuilds what the store held as current then: records written later are not
 * known then, and records retired, superseded or retracted later still hold as known then. It does
 * not rebuild everything a recall depended on, and each difference names which of these it is:
 *
 * <ul>
 *   <li>{@link Cause#ERASED}: the segment was erased since the recall (its erasure epoch moved).
 *       Erased records are gone, and a replay never brings them back.
 *   <li>{@link Cause#WRITTEN_IN_PLACE}: the record served is the same record, but metadata the
 *       store writes in place changed its content hash: a later supersession's {@code
 *       supersededBy}, a verification, a trust change. Known-at reads version validity, not
 *       metadata.
 *   <li>{@link Cause#RANKING}: the record is still readable and current as known then, but ranks
 *       differently: access-time write-back ({@code lastAccessedAt} and the access count are
 *       updated in place and feed recency and strength), a changed importance, or a different index
 *       build (an approximate index rebuilt or restored need not return the same neighbours).
 *   <li>{@link Cause#POLICY}: the recall policy or the caller's authorisation is not the one
 *       recorded, so the replay served what the caller may be served now.
 *   <li>{@link Cause#GONE}: not readable by this caller now, or no longer stored; the two are not
 *       told apart, so a replay cannot reveal which records exist.
 * </ul>
 *
 * <p>A replay writes nothing but journal lines, each dated when the replay ran, never at the
 * manifest's instants (review of #596): it never touches, and it runs the installed validator as a
 * pure check, withholding what the validator refutes exactly as a recall does but recording no
 * verification. A record recorded under a validator reads as {@link Cause#WRITTEN_IN_PLACE}: the
 * recorded recall wrote its verification into it. A manifest whose {@code evaluatedAt} is in the
 * future, or which holds more than {@link #MAX_ENTRIES} admitted or excluded entries, is refused.
 *
 * @param recorded the manifest the caller recorded
 * @param replayed the replay's own manifest, carrying the recorded request hash and instants
 * @param differences each record whose place, presence or version differs, in recorded order then
 *     replayed order
 */
public record RecallReplay(
    RecallManifest recorded, RecallManifest replayed, List<Difference> differences) {

  /**
   * The most entries a replayed manifest may carry in {@code admitted}, and separately in {@code
   * excluded} (review of #596). A recall's own manifest holds at most its budget admitted and its
   * retrievers' candidates excluded, far below this; a larger one was not recorded by a recall and
   * is refused before anything is compared.
   */
  public static final int MAX_ENTRIES = 10_000;

  /** How a record differs between the recorded recall and its replay. */
  public enum Kind {
    /** Served then, not served by the replay. */
    MISSING,
    /** Served by the replay, not then. */
    ADDED,
    /** Served by both, at another position. */
    MOVED,
    /** Served by both, at another version (content hash). */
    VERSION_CHANGED
  }

  /** Why a record differs; see the class description. */
  public enum Cause {
    ERASED,
    WRITTEN_IN_PLACE,
    RANKING,
    POLICY,
    GONE
  }

  /**
   * One record's difference.
   *
   * @param id the record
   * @param kind how it differs
   * @param cause why
   * @param detail the positions or versions compared
   */
  public record Difference(String id, Kind kind, Cause cause, String detail) {
    public Difference {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(cause, "cause");
      detail = detail == null ? "" : detail;
    }
  }

  public RecallReplay {
    Objects.requireNonNull(recorded, "recorded");
    Objects.requireNonNull(replayed, "replayed");
    differences = List.copyOf(differences);
  }

  /** Whether the replay served the same records, in the same order, at the same versions. */
  public boolean identical() {
    return differences.isEmpty();
  }
}
