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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A proposal read as a diff against the segment as it is now (#29): for each change, the record it
 * acts on as the segment holds it ({@link Entry#before()}), what the change would leave ({@link
 * Entry#after()}), and the deliberation behind it. What a reviewer reads before accepting or
 * rejecting, and what the workbench renders.
 *
 * <p>A value computed from two values; reading it changes nothing. {@link #current()} says whether
 * the segment is still at the proposal's basis, in which case accepting it would apply exactly
 * these entries; when it is not, acceptance will be refused, and {@code before} shows the segment's
 * present version of each target (or nothing, when the target is gone), not the version the job
 * read.
 *
 * @param proposal the proposal
 * @param currentState the segment's {@link Generation#stateHash()} now
 * @param current whether that equals the state the proposal recorded
 * @param entries one per change, in the proposal's order
 */
public record ProposalDiff(
    ProposedGeneration proposal, String currentState, boolean current, List<Entry> entries) {

  public ProposalDiff {
    Objects.requireNonNull(proposal, "proposal");
    Objects.requireNonNull(currentState, "currentState");
    entries = List.copyOf(entries);
  }

  /**
   * One change, as a reviewer reads it.
   *
   * @param index the change's position in the proposal, zero-based
   * @param operation what it does
   * @param target the id it acts on, for every operation but ADD
   * @param before the target as the segment holds it now; empty for ADD or a target that is gone
   * @param after the record the change writes: the new record for ADD, the replacement for
   *     SUPERSEDE, or for a SUPERSEDE with a survivor the survivor as the segment holds it now
   *     (written by nothing); empty for INVALIDATE and VERIFY, which change the target in place
   * @param deliberation why
   */
  public record Entry(
      int index,
      Change.Operation operation,
      Optional<String> target,
      Optional<MemoryRecord> before,
      Optional<MemoryRecord> after,
      Deliberation deliberation) {

    public Entry {
      Objects.requireNonNull(operation, "operation");
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(before, "before");
      Objects.requireNonNull(after, "after");
      Objects.requireNonNull(deliberation, "deliberation");
    }
  }

  /** The proposal as a diff against {@code current}, the segment's generation now. */
  public static ProposalDiff of(ProposedGeneration proposal, Generation current) {
    Objects.requireNonNull(proposal, "proposal");
    Objects.requireNonNull(current, "current");
    if (!proposal.scope().sameSegment(current.scope())) {
      throw new IllegalArgumentException("the proposal and the generation are different segments");
    }
    var entries = new ArrayList<Entry>(proposal.changes().size());
    var changes = proposal.changes();
    for (var i = 0; i < changes.size(); i++) {
      var change = changes.get(i);
      entries.add(
          new Entry(
              i,
              change.operation(),
              change.target(),
              change.target().flatMap(current::record),
              change.record().or(() -> change.survivor().flatMap(current::record)),
              change.deliberation()));
    }
    var state = current.stateHash();
    return new ProposalDiff(
        proposal, state, proposal.basis().state().filter(state::equals).isPresent(), entries);
  }

  /** How many entries carry this operation. */
  public long count(Change.Operation operation) {
    Objects.requireNonNull(operation, "operation");
    return entries.stream().filter(entry -> entry.operation() == operation).count();
  }
}
