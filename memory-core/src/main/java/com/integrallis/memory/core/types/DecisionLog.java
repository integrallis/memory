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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.core.types.AgentTypes.Problem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The decision log of a scope (#40): what was decided, why, and from what evidence.
 *
 * <p><b>Vocabulary.</b> A decision's content is the decision. Its metadata carries {@value
 * #RATIONALE_KEY} and {@value #DERIVED_FROM_KEY}, the comma-separated ids of the records it was
 * decided on. The evidence edge is the store's own derivation edge ({@link Derivation}), not a new
 * one, so the store already enforces what a derivation owes: evidence must live in the decision's
 * segment, or erasing that segment would leave the decision restating it. A decision missing either
 * field is still logged — it was decided — and reported.
 *
 * <p><b>Evidence ages.</b> {@link #evidenceOf} splits a decision's evidence into what is still
 * believed, what has since been superseded or retracted, and what is no longer in the store at all.
 * The middle group is the reason a decision log is worth keeping: a decision whose evidence was
 * retracted is the one to revisit.
 */
public final class DecisionLog {

  /** Metadata key holding why the decision was made. */
  public static final String RATIONALE_KEY = "rationale";

  /** Metadata key listing the evidence a decision was derived from: the store's derivation key. */
  public static final String DERIVED_FROM_KEY = Derivation.DERIVED_FROM_KEY;

  /**
   * One entry in the log.
   *
   * @param key the key the decision is known by: its id with any write-path reading suffix removed
   * @param rationale why it was made, empty when the record gives none
   * @param evidenceIds the records it was derived from
   * @param record the reading believed when the log was assembled
   */
  public record Decision(
      String key, String rationale, List<String> evidenceIds, MemoryRecord record) {
    public Decision {
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(rationale, "rationale");
      evidenceIds = List.copyOf(evidenceIds);
      Objects.requireNonNull(record, "record");
    }

    /** What was decided: the record's content. */
    public String decision() {
      return record.content();
    }
  }

  /**
   * A decision's evidence, as it stands at the log's instant.
   *
   * @param believed evidence still believed
   * @param noLongerBelieved evidence since superseded or retracted
   * @param missing ids no record in the segment holds: forgotten or erased since
   */
  public record Evidence(
      List<MemoryRecord> believed, List<MemoryRecord> noLongerBelieved, List<String> missing) {
    public Evidence {
      believed = List.copyOf(believed);
      noLongerBelieved = List.copyOf(noLongerBelieved);
      missing = List.copyOf(missing);
    }
  }

  private final List<Decision> decisions;
  private final Map<String, MemoryRecord> segment;
  private final Instant believedAt;
  private final List<Problem> problems;

  private DecisionLog(
      List<Decision> decisions,
      Map<String, MemoryRecord> segment,
      Instant believedAt,
      List<Problem> problems) {
    this.decisions = decisions;
    this.segment = segment;
    this.believedAt = believedAt;
    this.problems = problems;
  }

  /**
   * The log of the {@code decision} records among {@code records} believed at {@code believedAt}.
   * Evidence is resolved against all of {@code records}, closed readings included, so pass the
   * whole segment.
   */
  public static DecisionLog of(Collection<MemoryRecord> records, Instant believedAt) {
    var decisions = new ArrayList<Decision>();
    var problems = new ArrayList<Problem>();
    for (var record : AgentTypes.believed(records, AgentTypes.DECISION, believedAt)) {
      var key = AgentTypes.stableKey(record, null);
      var rationale = record.metadata().getOrDefault(RATIONALE_KEY, "").strip();
      var evidence = Derivation.sourceIdsOf(record);
      if (rationale.isEmpty()) {
        problems.add(new Problem(record.id(), "decision " + key + " has no " + RATIONALE_KEY));
      }
      if (evidence.isEmpty()) {
        // Not "derivedFrom is empty": a log assembled for a reader holds the records as that
        // reader is shown them, with ids of records it may not read left out (#493), so an empty
        // list may be evidence hidden from it (#614). One wording for both cases, so the problem
        // tells nothing about which.
        problems.add(
            new Problem(
                record.id(),
                "decision "
                    + key
                    + " cites no evidence its reader may read ("
                    + DERIVED_FROM_KEY
                    + " is empty, or names only records the reader may not read)"));
      }
      decisions.add(new Decision(key, rationale, evidence, record));
    }
    decisions.sort(
        Comparator.comparing((Decision d) -> d.record().validity().validFrom())
            .thenComparing(Decision::key));
    var segment = new HashMap<String, MemoryRecord>();
    for (var record : records) {
      segment.put(record.id(), record);
    }
    return new DecisionLog(
        List.copyOf(decisions),
        java.util.Collections.unmodifiableMap(segment),
        believedAt,
        List.copyOf(problems));
  }

  /** Every decision, in the order they were made (valid-from, then key). */
  public List<Decision> decisions() {
    return List.copyOf(decisions);
  }

  /** The decision known by {@code key}. */
  public Optional<Decision> decision(String key) {
    return decisions.stream().filter(d -> d.key().equals(key)).findFirst();
  }

  /** Where {@code decision}'s evidence stands at this log's instant. */
  public Evidence evidenceOf(Decision decision) {
    Objects.requireNonNull(decision, "decision");
    var believed = new ArrayList<MemoryRecord>();
    var stale = new ArrayList<MemoryRecord>();
    var missing = new ArrayList<String>();
    for (var id : decision.evidenceIds()) {
      var record = segment.get(id);
      if (record == null) {
        missing.add(id);
      } else if (record.validity().isValidAt(believedAt)) {
        believed.add(record);
      } else {
        stale.add(record);
      }
    }
    return new Evidence(believed, stale, missing);
  }

  /** Decisions logged without a rationale or without evidence. */
  public List<Problem> problems() {
    return List.copyOf(problems);
  }
}
