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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.model.MemoryRecord;
import java.util.Objects;
import java.util.Optional;

/**
 * One change a dreaming job proposes against its input generation (#27), and the deliberation
 * behind it.
 *
 * <p>There is no delete. A proposal can add a record, supersede one with a replacement, invalidate
 * one, or record a verification of one; every one of those leaves the original readable as of when
 * it was believed, which is what keeps an accepted proposal reviewable afterwards and makes "an
 * accepted proposal can lose no record" (#29) a property of this type rather than a rule a stage
 * has to remember.
 *
 * <p>A change is a value: it says what accepting the proposal would do. Nothing here touches a
 * store. Which fields an operation carries is checked at construction:
 *
 * <ul>
 *   <li>{@link Operation#ADD} — a {@code record}, no {@code target}
 *   <li>{@link Operation#SUPERSEDE} — a {@code target} and either its replacement {@code record} or
 *       a {@code survivor}: an input-generation record that already says what the target says,
 *       which the target is closed in favour of and nothing new is written (#28's duplicate merge,
 *       as {@code Compaction.deduplicate} retires a restatement in favour of the earlier memory)
 *   <li>{@link Operation#INVALIDATE}, {@link Operation#VERIFY} — a {@code target}, no {@code
 *       record}
 * </ul>
 *
 * @param operation what the change does
 * @param target the id of the input-generation record it acts on, for every operation but ADD
 * @param record the record it proposes, for ADD and SUPERSEDE
 * @param deliberation why
 * @param survivor for a SUPERSEDE with no {@code record}, the id of the input-generation record the
 *     target is closed in favour of; empty otherwise
 */
public record Change(
    Operation operation,
    Optional<String> target,
    Optional<MemoryRecord> record,
    Deliberation deliberation,
    Optional<String> survivor) {

  /** What a change does to the generation. None of them deletes. */
  public enum Operation {
    /** A new record: a pattern note, a merged statement, a backfilled fact. */
    ADD,
    /** The target is closed and the proposed record, or an existing survivor, replaces it. */
    SUPERSEDE,
    /** The target is closed: what it says is no longer true, and nothing replaces it. */
    INVALIDATE,
    /** The target is confirmed by the cited inputs; it stays as it is and gains a verification. */
    VERIFY
  }

  public Change {
    Objects.requireNonNull(operation, "operation");
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(deliberation, "deliberation");
    Objects.requireNonNull(survivor, "survivor");
    var wantsTarget = operation != Operation.ADD;
    if (target.isPresent() != wantsTarget) {
      throw new IllegalArgumentException(
          operation + (wantsTarget ? " needs a target" : " takes no target"));
    }
    if (operation == Operation.SUPERSEDE) {
      if (record.isPresent() == survivor.isPresent()) {
        throw new IllegalArgumentException(
            "SUPERSEDE needs a record or a survivor, exactly one of them");
      }
      if (survivor.equals(target)) {
        throw new IllegalArgumentException("SUPERSEDE cannot name its target as its survivor");
      }
    } else {
      var wantsRecord = operation == Operation.ADD;
      if (record.isPresent() != wantsRecord) {
        throw new IllegalArgumentException(
            operation + (wantsRecord ? " needs a record" : " takes no record"));
      }
      if (survivor.isPresent()) {
        throw new IllegalArgumentException(operation + " takes no survivor");
      }
    }
  }

  /** A change with no survivor: every operation as it was before survivors existed. */
  public Change(
      Operation operation,
      Optional<String> target,
      Optional<MemoryRecord> record,
      Deliberation deliberation) {
    this(operation, target, record, deliberation, Optional.empty());
  }

  /** Proposes a new record. */
  public static Change add(MemoryRecord record, Deliberation deliberation) {
    return new Change(Operation.ADD, Optional.empty(), Optional.of(record), deliberation);
  }

  /** Proposes closing {@code target} in favour of {@code replacement}. */
  public static Change supersede(
      String target, MemoryRecord replacement, Deliberation deliberation) {
    return new Change(
        Operation.SUPERSEDE, Optional.of(target), Optional.of(replacement), deliberation);
  }

  /**
   * Proposes closing {@code target} as superseded by {@code survivor}, a record the input
   * generation already holds; nothing new is written.
   */
  public static Change supersedeBy(String target, String survivor, Deliberation deliberation) {
    return new Change(
        Operation.SUPERSEDE,
        Optional.of(target),
        Optional.empty(),
        deliberation,
        Optional.of(survivor));
  }

  /** Proposes closing {@code target} with no replacement. */
  public static Change invalidate(String target, Deliberation deliberation) {
    return new Change(Operation.INVALIDATE, Optional.of(target), Optional.empty(), deliberation);
  }

  /** Proposes recording that the cited inputs confirm {@code target}. */
  public static Change verify(String target, Deliberation deliberation) {
    return new Change(Operation.VERIFY, Optional.of(target), Optional.empty(), deliberation);
  }
}
