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

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * What a dreaming job produces (#27): the changes it would make to one generation, each with its
 * deliberation — a value to review, accept or discard, never a change already applied.
 *
 * <p><b>Relative to a basis.</b> A proposal does not carry a copy of the next generation; it
 * carries the {@link Generation.Basis} it was computed from (hashes, sizes, journal position) and
 * the changes. Accepting it (#29) means applying those changes to a store whose current generation
 * still has the basis's {@link Generation#stateHash() state hash}; a store that moved since is a
 * conflict, not a merge ({@link StaleProposalException}).
 *
 * <p><b>"Ran and changed nothing" is not "never ran".</b> A run always produces a proposal, and the
 * proposal names every stage that ran, in order ({@link #stages()}). A proposal whose stages ran
 * and found nothing has an empty {@link #changes()} and is {@link #isIdentity() the identity}; a
 * stage that is not listed did not run; and a job that did not run produced no proposal at all —
 * the caller holds {@code Optional.empty()}, not an empty proposal. Those are three different facts
 * and a measurement (#31) must be able to tell them apart.
 *
 * <p><b>Every change is attributable.</b> Each change's deliberation names its stage, and that
 * stage must be one of {@link #stages()}; a change no stage claims is refused at construction.
 *
 * <p><b>Serialised form.</b> {@link #toJson()} writes one line of JSON, format {@value
 * #FORMAT_VERSION}, pinned by a committed fixture and documented in {@code docs/dreaming.md}.
 * {@link #id()} is the SHA-256 of that line with the id left out, so the id is a function of the
 * content: two runs that propose the same thing from the same inputs at the same instant have the
 * same id, and an edited serialisation no longer matches its id ({@link #parse} refuses it).
 *
 * @param scope the segment the proposal is for
 * @param basis the generation it was computed from
 * @param transcripts the transcripts it read, in the order given
 * @param proposedAt when the job ran
 * @param stages the stages that ran, in order; names unique
 * @param changes the proposed changes, in the order the stages produced them
 */
public record ProposedGeneration(
    MemoryScope scope,
    Generation.Basis basis,
    List<Transcript.Ref> transcripts,
    Instant proposedAt,
    List<String> stages,
    List<Change> changes) {

  /**
   * The serialised format's version. Bumped when a field changes meaning, not when one is added.
   */
  public static final int FORMAT_VERSION = 1;

  /**
   * The metadata key acceptance stamps on every record a proposal writes, with the proposal's id:
   * engine provenance a caller's write may not state, by which dreaming recognises its own records.
   */
  public static final String PROPOSAL_KEY = "proposal";

  public ProposedGeneration {
    scope = Objects.requireNonNull(scope, "scope").segment();
    Objects.requireNonNull(basis, "basis");
    transcripts = List.copyOf(transcripts);
    Objects.requireNonNull(proposedAt, "proposedAt");
    stages = List.copyOf(stages);
    changes = List.copyOf(changes);
    if (new HashSet<>(stages).size() != stages.size()) {
      throw new IllegalArgumentException("stage names must be unique: " + stages);
    }
    for (var change : changes) {
      var stage = change.deliberation().stage();
      if (!stages.contains(stage)) {
        throw new IllegalArgumentException(
            "a change is attributed to stage '" + stage + "', which is not among " + stages);
      }
      var record = change.record();
      if (record.isPresent() && !record.get().scope().sameSegment(scope)) {
        throw new IllegalArgumentException(
            "proposed record " + record.get().id() + " belongs to another segment");
      }
    }
  }

  /** Whether accepting this proposal would change nothing: its stages ran and proposed nothing. */
  public boolean isIdentity() {
    return changes.isEmpty();
  }

  /** Whether the named stage ran in the job that produced this proposal. */
  public boolean ran(String stage) {
    return stages.contains(stage);
  }

  /** The changes the named stage proposed; empty when it ran and found nothing, or did not run. */
  public List<Change> changesBy(String stage) {
    Objects.requireNonNull(stage, "stage");
    return changes.stream().filter(c -> c.deliberation().stage().equals(stage)).toList();
  }

  /** The proposal's identity: the SHA-256 of its serialised form with the id left out. */
  public String id() {
    return ProposalJson.idOf(this);
  }

  /**
   * The proposal as one line of JSON, format {@value #FORMAT_VERSION}; see {@code
   * docs/dreaming.md}.
   */
  public String toJson() {
    return ProposalJson.write(this);
  }

  /**
   * Reads a proposal written by {@link #toJson()}. Strict: another format version, a malformed
   * line, or an id that does not match the content is refused rather than half-read.
   *
   * @throws IllegalArgumentException when the text is not a readable version-{@value
   *     #FORMAT_VERSION} proposal
   */
  public static ProposedGeneration parse(String json) {
    return ProposalJson.read(json);
  }
}
