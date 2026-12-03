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
import com.integrallis.memory.api.model.MemoryScope;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A dreaming job that runs its stages in order over one input generation and assembles their
 * changes into a proposal (#27).
 *
 * <p>Every stage sees the same input, not the previous stage's output: the proposal is relative to
 * one basis, so a change from a later stage can be read, and rejected, without knowing what an
 * earlier stage proposed. Composition across stages — a merge that makes a later invalidation moot
 * — is acceptance's problem (#29), not the job's.
 *
 * <p>What a stage returns is checked before it enters the proposal, because a proposal is what a
 * reviewer trusts: every change names the stage that made it; every target and cited record is in
 * the input generation at the cited version; every cited transcript span exists; and no proposed
 * record reuses an id the generation already holds or another change already proposed, since that
 * would be an overwrite dressed as an addition. A stage that breaks a rule fails the job with
 * {@link IllegalStateException} naming the stage; a partial proposal is never returned.
 *
 * <p><b>Composition.</b> Stages that each make sense alone can together propose what acceptance
 * must refuse whole: one record closed twice, or a record kept as a survivor that another change
 * closes. The job resolves that before it returns, so every proposal it makes is one acceptance can
 * take, by this precedence:
 *
 * <ol>
 *   <li>An INVALIDATE wins on its target: the record is no longer true, which settles every other
 *       question about it. Of several on one target the first is kept (stage order, then the
 *       stage's own order).
 *   <li>A SUPERSEDE is dropped when its target or its survivor is closed by an INVALIDATE or by an
 *       earlier SUPERSEDE, or when its target is an earlier SUPERSEDE's survivor.
 *   <li>A VERIFY of a record another stage's change closes is dropped: the closing stage has said
 *       the record no longer holds.
 *   <li>An ADD citing a record that another stage's change closes is dropped: a note about a
 *       retracted or merged-away memory restates what the same proposal retires.
 * </ol>
 *
 * A stage's own changes about one record are its own judgment and are kept together: a
 * consolidation that adds a summary citing the records it closes, or a stage that verifies the
 * record it supersedes, is proposed as the stage made it.
 *
 * <p>Dropped changes are checked like any other first, so a stage breaking a rule still fails the
 * job.
 */
final class StagedDream implements Dream {

  private final List<DreamStage> stages;
  private final Clock clock;

  StagedDream(List<DreamStage> stages, Clock clock) {
    this.stages = List.copyOf(stages);
    this.clock = Objects.requireNonNull(clock, "clock");
    var names = new HashSet<String>();
    for (var stage : this.stages) {
      if (!names.add(stage.name())) {
        throw new IllegalArgumentException("two stages are named '" + stage.name() + "'");
      }
    }
  }

  @Override
  public java.util.Optional<List<String>> stageNames() {
    return java.util.Optional.of(stages.stream().map(DreamStage::name).toList());
  }

  @Override
  public ProposedGeneration propose(
      MemoryScope scope, Generation generation, List<Transcript> transcripts) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(generation, "generation");
    var inputs = List.copyOf(transcripts);
    if (!scope.sameSegment(generation.scope())) {
      throw new IllegalArgumentException(
          "scope "
              + scope.segment().segmentKey()
              + " is not the generation's segment "
              + generation.scope().segmentKey());
    }
    var sessions = new HashMap<String, Transcript>();
    for (var transcript : inputs) {
      if (sessions.put(transcript.sessionId(), transcript) != null) {
        throw new IllegalArgumentException(
            "two transcripts for session '" + transcript.sessionId() + "'");
      }
    }
    var held = new HashMap<String, MemoryRecord>();
    generation.records().forEach(record -> held.put(record.id(), record));

    var proposedAt = clock.instant();
    var ran = new ArrayList<String>();
    var changes = new ArrayList<Change>();
    var newIds = new HashSet<String>();
    for (var stage : stages) {
      var proposed = stage.propose(generation, inputs);
      if (proposed == null) {
        throw new IllegalStateException("stage '" + stage.name() + "' returned null");
      }
      for (var change : proposed) {
        check(stage.name(), change, generation, held, sessions, newIds);
        changes.add(change);
      }
      ran.add(stage.name());
    }
    return new ProposedGeneration(
        generation.scope(),
        generation.basis(),
        inputs.stream().map(Transcript::ref).toList(),
        proposedAt,
        ran,
        coherent(changes));
  }

  /** The changes acceptance can take whole, by the precedence in the class comment. */
  static List<Change> coherent(List<Change> changes) {
    var invalidated = new HashSet<String>();
    for (var change : changes) {
      if (change.operation() == Change.Operation.INVALIDATE) {
        invalidated.add(change.target().orElseThrow());
      }
    }
    // Who closes what: an INVALIDATE's target, then each SUPERSEDE kept, in order.
    var closedBy = new HashMap<String, String>();
    var survivors = new HashSet<String>();
    var kept = new ArrayList<Change>();
    for (var change : changes) {
      var stage = change.deliberation().stage();
      switch (change.operation()) {
        case INVALIDATE -> {
          var target = change.target().orElseThrow();
          if (!closedBy.containsKey(target)) {
            closedBy.put(target, stage);
            kept.add(change);
          }
        }
        case SUPERSEDE -> {
          var target = change.target().orElseThrow();
          var survivor = change.survivor();
          var keeps =
              !invalidated.contains(target)
                  && !closedBy.containsKey(target)
                  && !survivors.contains(target)
                  && survivor
                      .map(id -> !invalidated.contains(id) && !closedBy.containsKey(id))
                      .orElse(true);
          if (keeps) {
            closedBy.put(target, stage);
            survivor.ifPresent(survivors::add);
            kept.add(change);
          }
        }
        default -> kept.add(change);
      }
    }
    var out = new ArrayList<Change>(kept.size());
    for (var change : kept) {
      switch (change.operation()) {
        case VERIFY -> {
          var closer = closedBy.get(change.target().orElseThrow());
          if (closer == null || closer.equals(change.deliberation().stage())) {
            out.add(change);
          }
        }
        case ADD -> {
          var stage = change.deliberation().stage();
          var citesRetired =
              change.deliberation().inputs().stream()
                  .anyMatch(
                      input ->
                          input instanceof Citation.RecordInput cited
                              && closedBy.containsKey(cited.recordId())
                              && !closedBy.get(cited.recordId()).equals(stage));
          if (!citesRetired) {
            out.add(change);
          }
        }
        default -> out.add(change);
      }
    }
    return List.copyOf(out);
  }

  private static void check(
      String stage,
      Change change,
      Generation generation,
      Map<String, MemoryRecord> held,
      Map<String, Transcript> sessions,
      Set<String> newIds) {
    Objects.requireNonNull(change, "a change from stage '" + stage + "'");
    if (!change.deliberation().stage().equals(stage)) {
      throw refused(
          stage, "a change is attributed to '" + change.deliberation().stage() + "' instead");
    }
    change
        .target()
        .ifPresent(
            target -> {
              if (!held.containsKey(target)) {
                throw refused(stage, "target " + target + " is not in the input generation");
              }
            });
    change
        .survivor()
        .ifPresent(
            survivor -> {
              if (!held.containsKey(survivor)) {
                throw refused(stage, "survivor " + survivor + " is not in the input generation");
              }
            });
    var record = change.record();
    if (record.isPresent()) {
      var id = record.get().id();
      if (!record.get().scope().sameSegment(generation.scope())) {
        throw refused(stage, "proposed record " + id + " belongs to another segment");
      }
      if (held.containsKey(id) || !newIds.add(id)) {
        throw refused(stage, "proposed record id " + id + " is already taken");
      }
    }
    for (var input : change.deliberation().inputs()) {
      switch (input) {
        case Citation.RecordInput cited -> {
          var source = held.get(cited.recordId());
          if (source == null) {
            throw refused(stage, "cites record " + cited.recordId() + ", not in the generation");
          }
          if (!source.contentHash().equals(cited.contentHash())) {
            throw refused(
                stage, "cites record " + cited.recordId() + " at a version it was not given");
          }
        }
        case Citation.TranscriptSpan span -> {
          var transcript = sessions.get(span.sessionId());
          if (transcript == null || span.to() > transcript.messages().size()) {
            throw refused(
                stage,
                "cites ["
                    + span.from()
                    + ", "
                    + span.to()
                    + ") of session "
                    + span.sessionId()
                    + ", which it was not given");
          }
        }
      }
    }
  }

  private static IllegalStateException refused(String stage, String why) {
    return new IllegalStateException("stage '" + stage + "' refused: " + why);
  }
}
