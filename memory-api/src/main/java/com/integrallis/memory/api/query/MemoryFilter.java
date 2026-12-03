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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A conjunctive predicate over memories: type, bi-temporal slice, minimum importance, and exact
 * metadata matches. Every declared constraint must hold.
 *
 * <p>{@link #matches(MemoryRecord)} is the <em>reference semantics</em>. A store that evaluates a
 * filter in its own engine — a columnar predicate pushed down to row-group statistics, a SQL {@code
 * WHERE}, or a vector-index metadata filter — must agree with it exactly, and is tested against it.
 * The bi-temporal constraints are the ones that matter most for pushdown: {@code validAt} and
 * {@code knownAt} compile to range comparisons over the validity columns, so a point-in-time query
 * prunes at the storage layer instead of loading every version of a memory.
 *
 * <p>Instances are immutable; each wither returns a new filter.
 *
 * @param scope if present, the segment (and optional agent/session) a memory must be in
 * @param typeIds the acceptable type identifiers; empty means any type
 * @param excludedTypeIds type identifiers never returned, whatever {@code typeIds} says (#266)
 * @param ownerAgents if non-empty, the agent components a memory may have, with {@code ""} for a
 *     memory no agent owns (#478): how a secured recall keeps another agent's private memories out
 *     of an index's hit budget
 * @param validAt if present, the memory must have been true in the world at this instant; with
 *     {@code knownAt}, as the system knew it then (claims recorded later do not count)
 * @param knownAt if present, the memory must have been the system's current record at this instant
 * @param minImportance the inclusive lower bound on importance, in {@code [0, 1]}
 * @param metadataEquals metadata pairs that must all be present with these exact values
 */
public record MemoryFilter(
    Optional<MemoryScope> scope,
    Set<String> typeIds,
    Optional<Instant> validAt,
    Optional<Instant> knownAt,
    double minImportance,
    Map<String, String> metadataEquals,
    Set<String> excludedTypeIds,
    Set<String> ownerAgents) {

  private static final MemoryFilter ANY =
      new MemoryFilter(
          Optional.empty(),
          Set.of(),
          Optional.empty(),
          Optional.empty(),
          0.0,
          Map.of(),
          Set.of(),
          Set.of());

  /** The seven-component form, for callers written before owner constraints existed (#478). */
  public MemoryFilter(
      Optional<MemoryScope> scope,
      Set<String> typeIds,
      Optional<Instant> validAt,
      Optional<Instant> knownAt,
      double minImportance,
      Map<String, String> metadataEquals,
      Set<String> excludedTypeIds) {
    this(
        scope, typeIds, validAt, knownAt, minImportance, metadataEquals, excludedTypeIds, Set.of());
  }

  /** The six-component form, for callers written before type exclusion existed (#266). */
  public MemoryFilter(
      Optional<MemoryScope> scope,
      Set<String> typeIds,
      Optional<Instant> validAt,
      Optional<Instant> knownAt,
      double minImportance,
      Map<String, String> metadataEquals) {
    this(scope, typeIds, validAt, knownAt, minImportance, metadataEquals, Set.of(), Set.of());
  }

  public MemoryFilter {
    Objects.requireNonNull(scope, "scope");
    typeIds = Set.copyOf(Objects.requireNonNull(typeIds, "typeIds"));
    excludedTypeIds = Set.copyOf(Objects.requireNonNull(excludedTypeIds, "excludedTypeIds"));
    ownerAgents = Set.copyOf(Objects.requireNonNull(ownerAgents, "ownerAgents"));
    Objects.requireNonNull(validAt, "validAt");
    Objects.requireNonNull(knownAt, "knownAt");
    metadataEquals = Map.copyOf(Objects.requireNonNull(metadataEquals, "metadataEquals"));
    if (!(minImportance >= 0.0 && minImportance <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException("minImportance must be in [0, 1]: " + minImportance);
    }
  }

  /** A filter that accepts every memory. */
  public static MemoryFilter any() {
    return ANY;
  }

  /** Whether this filter constrains nothing, so every memory matches. */
  public boolean isUnconstrained() {
    return equals(ANY);
  }

  /**
   * Restricts to memories in {@code scope}. Matching is hierarchical: constraining a segment
   * matches every memory in it, while additionally naming an agent or session narrows within that
   * segment. A scope constraint is the isolation boundary — it is what keeps one tenant's recall
   * from reaching another's memories.
   */
  public MemoryFilter inScope(MemoryScope required) {
    Objects.requireNonNull(required, "required");
    return new MemoryFilter(
        Optional.of(required),
        typeIds,
        validAt,
        knownAt,
        minImportance,
        metadataEquals,
        excludedTypeIds,
        ownerAgents);
  }

  /** Restricts to the given type identifiers, replacing any previously set types. */
  public MemoryFilter withTypeIds(String... ids) {
    Objects.requireNonNull(ids, "ids");
    var set = new LinkedHashSet<String>(Arrays.asList(ids));
    set.forEach(id -> Objects.requireNonNull(id, "typeId"));
    // Naming a type is how a caller reads what is hidden by default (#266): the inclusion wins
    // over an earlier exclusion of the same type.
    var excluded = new LinkedHashSet<>(excludedTypeIds);
    excluded.removeAll(set);
    return new MemoryFilter(
        scope, set, validAt, knownAt, minImportance, metadataEquals, excluded, ownerAgents);
  }

  /**
   * Drops records of the named types (#266). An exclusion narrows an inclusion list already set;
   * when it empties that list the filter reads "any type but these". Naming an excluded type again
   * with {@link #withTypeIds} lifts the exclusion for it.
   */
  public MemoryFilter withoutTypeIds(String... ids) {
    Objects.requireNonNull(ids, "ids");
    var excluded = new LinkedHashSet<>(excludedTypeIds);
    for (var id : ids) {
      excluded.add(Objects.requireNonNull(id, "typeId"));
    }
    var included = new LinkedHashSet<>(typeIds);
    included.removeAll(excluded);
    return new MemoryFilter(
        scope, included, validAt, knownAt, minImportance, metadataEquals, excluded, ownerAgents);
  }

  /**
   * Ask what was TRUE at an instant — the event-time axis.
   *
   * <p>A claim retired by a later correction still surfaces here as of a time before the correction
   * landed, which is how "what did the agent see when it decided" is answered.
   */
  public MemoryFilter validAt(Instant instant) {
    Objects.requireNonNull(instant, "instant");
    return new MemoryFilter(
        scope,
        typeIds,
        Optional.of(instant),
        knownAt,
        minImportance,
        metadataEquals,
        excludedTypeIds,
        ownerAgents);
  }

  /**
   * Ask what the system KNEW at an instant — the transaction-time axis.
   *
   * <p>Distinct from {@link #validAt}: a fact can have been true all along and only have been
   * recorded on Tuesday, and only this axis answers "why did the agent not know it on Monday".
   *
   * <p>This field existed on the record from the start and, until 2026-09-07, <b>no reader
   * consulted it</b> — a caller could set it and get a confident answer to a question it had not
   * asked. Pinned now by {@code KnownAtRecallTest}.
   */
  public MemoryFilter knownAt(Instant instant) {
    Objects.requireNonNull(instant, "instant");
    return new MemoryFilter(
        scope,
        typeIds,
        validAt,
        Optional.of(instant),
        minImportance,
        metadataEquals,
        excludedTypeIds,
        ownerAgents);
  }

  /**
   * Shorthand for {@link #validAt} and {@link #knownAt} at the same instant — "as the system sees
   * it now".
   */
  public MemoryFilter asOf(Instant instant) {
    return validAt(instant).knownAt(instant);
  }

  /** Requires importance at or above {@code threshold}. */
  public MemoryFilter minImportance(double threshold) {
    return new MemoryFilter(
        scope, typeIds, validAt, knownAt, threshold, metadataEquals, excludedTypeIds, ownerAgents);
  }

  /** Requires metadata to contain {@code key} with exactly {@code value}. */
  public MemoryFilter withMetadata(String key, String value) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    var merged = new LinkedHashMap<>(metadataEquals);
    merged.put(key, value);
    return new MemoryFilter(
        scope, typeIds, validAt, knownAt, minImportance, merged, excludedTypeIds, ownerAgents);
  }

  /**
   * Restricts to memories whose agent component is one of {@code agents}, {@code ""} standing for a
   * memory no agent owns (#478). Pushed into the index, so memories outside the set take no hit.
   */
  public MemoryFilter ownedByAnyOf(java.util.Collection<String> agents) {
    Objects.requireNonNull(agents, "agents");
    return new MemoryFilter(
        scope,
        typeIds,
        validAt,
        knownAt,
        minImportance,
        metadataEquals,
        excludedTypeIds,
        Set.copyOf(agents));
  }

  /** Whether {@code record} satisfies every declared constraint. */
  public boolean matches(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    if (scope.isPresent() && !matchesScope(scope.get(), record.scope())) {
      return false;
    }
    if (!ownerAgents.isEmpty() && !ownerAgents.contains(record.scope().agentId().orElse(""))) {
      return false;
    }
    if (!typeIds.isEmpty() && !typeIds.contains(record.typeId())) {
      return false;
    }
    if (excludedTypeIds.contains(record.typeId())) {
      return false;
    }
    // With both axes, validity is read as known at knownAt: a claim recorded after it (a
    // retraction learned later) does not close the window for that reading.
    if (validAt.isPresent()
        && !(knownAt.isPresent()
            ? record.validity().isValidAt(validAt.get(), knownAt.get())
            : record.validity().isValidAt(validAt.get()))) {
      return false;
    }
    if (knownAt.isPresent() && !record.validity().wasKnownAt(knownAt.get())) {
      return false;
    }
    if (record.importance() < minImportance) {
      return false;
    }
    for (var required : metadataEquals.entrySet()) {
      if (!required.getValue().equals(record.metadata().get(required.getKey()))) {
        return false;
      }
    }
    return true;
  }

  /**
   * A record matches when it is in the required segment and satisfies any agent or session the
   * constraint names. An unset agent or session in the constraint means "any".
   */
  private static boolean matchesScope(MemoryScope required, MemoryScope actual) {
    if (!required.sameSegment(actual)) {
      return false;
    }
    if (required.agentId().isPresent() && !required.agentId().equals(actual.agentId())) {
      return false;
    }
    return required.sessionId().isEmpty() || required.sessionId().equals(actual.sessionId());
  }

  private static void requireUnitInterval(double value, String name) {
    if (!(value >= 0.0 && value <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException(name + " must be in [0, 1]: " + value);
    }
  }
}
