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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Each dreaming stage switch is observable: turning it on changes the proposal on a fixture built
 * to exercise exactly that stage (#28).
 *
 * <p>A stage with no observable delta on its fixture fails the test. This is the ablation pattern
 * from {@link com.integrallis.memory.core.AblationTest} applied to dreaming.
 */
class DreamStageAblationTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-04-01T00:00:00Z"), java.time.ZoneOffset.UTC);

  @Test
  void duplicateMergeAloneProducesASupersedeWhenTwoRecordsCarryIdenticalText() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "hello world", Map.of(), T0);
    var r2 = MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "hello world", Map.of(), T1);
    var generation = new Generation(SCOPE, List.of(r1, r2), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).duplicateMerge();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.SUPERSEDE);
    assertThat(changes.getFirst().target()).isPresent().hasValue("b");
    assertThat(changes.getFirst().deliberation().stage()).isEqualTo("duplicate-merge");
    // Closed in favour of the earlier record itself, not of a new copy of it (#28 reuses
    // Compaction.deduplicate's rule), so acceptance leaves one current holder of the text.
    assertThat(changes.getFirst().survivor()).hasValue("a");
    assertThat(changes.getFirst().record()).isEmpty();
  }

  @Test
  void duplicateMergeComparesOnlyWithinATypeAndSkipsClosedRecords() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "hello world", Map.of(), T0);
    var r2 = MemoryRecord.create("b", SCOPE, MemoryType.SEMANTIC, "hello world", Map.of(), T1);
    var closed =
        MemoryRecord.create("c", SCOPE, MemoryType.EPISODIC, "hello world", Map.of(), T1)
            .withValidity(
                MemoryRecord.create("c", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T1)
                    .validity()
                    .invalidate(
                        com.integrallis.memory.api.temporal.InvalidationClaim.of(
                            T1,
                            com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED,
                            "test",
                            T1)));
    var generation = new Generation(SCOPE, List.of(r1, r2, closed), java.util.Optional.empty());

    assertThat(DreamStages.of(CLOCK).duplicateMerge().propose(generation, List.of())).isEmpty();
  }

  @Test
  void aSupersedeNamesExactlyOneOfARecordOrASurvivorAndNeverItsTarget() {
    var why = Deliberation.of("s", List.of(new Citation.RecordInput("a", "h")), "r");
    var record = MemoryRecord.create("n", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T0);
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new Change(
                    Change.Operation.SUPERSEDE,
                    java.util.Optional.of("a"),
                    java.util.Optional.of(record),
                    why,
                    java.util.Optional.of("b")));
    assertThatIllegalArgumentException().isThrownBy(() -> Change.supersedeBy("a", "a", why));
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new Change(
                    Change.Operation.INVALIDATE,
                    java.util.Optional.of("a"),
                    java.util.Optional.empty(),
                    why,
                    java.util.Optional.of("b")));
  }

  @Test
  void aJobRefusesASurvivorTheGenerationDoesNotHold() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "hello", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "rogue";
          }

          @Override
          public List<Change> propose(Generation g, List<Transcript> t) {
            return List.of(
                Change.supersedeBy(
                    "a",
                    "ghost",
                    Deliberation.of(
                        name(), List.of(new Citation.RecordInput("a", r1.contentHash())), "r")));
          }
        };
    org.assertj.core.api.Assertions.assertThatIllegalStateException()
        .isThrownBy(() -> Dream.staged(CLOCK, List.of(stage)).propose(SCOPE, generation, List.of()))
        .withMessageContaining("survivor ghost");
  }

  @Test
  void duplicateMergeAloneProducesNothingWhenAllTextsAreUnique() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "first", Map.of(), T0);
    var r2 = MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "second", Map.of(), T1);
    var generation = new Generation(SCOPE, List.of(r1, r2), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).duplicateMerge();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void staleInvalidationAloneProducesAnInvalidateWhenATranscriptContradictsARecord() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript =
        new Transcript(
            "s1",
            List.of(MemoryMessage.user("no, berlin", T0), MemoryMessage.assistant("ack", T0)));

    var stage = DreamStages.of(CLOCK).staleInvalidation();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.INVALIDATE);
    assertThat(changes.getFirst().target()).isPresent().hasValue("a");
  }

  @Test
  void staleInvalidationAloneProducesNothingWhenNoContradictionMarkerIsPresent() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript = new Transcript("s1", List.of(MemoryMessage.user("berlin", T0)));

    var stage = DreamStages.of(CLOCK).staleInvalidation();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void verificationBackfillAloneProducesAVerifyWhenATranscriptConfirmsARecord() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript = new Transcript("s1", List.of(MemoryMessage.user("yes, berlin", T0)));

    var stage = DreamStages.of(CLOCK).verificationBackfill();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.VERIFY);
    assertThat(changes.getFirst().target()).isPresent().hasValue("a");
  }

  @Test
  void verificationBackfillAloneProducesNothingWhenNoConfirmationMarkerIsPresent() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript = new Transcript("s1", List.of(MemoryMessage.user("berlin", T0)));

    var stage = DreamStages.of(CLOCK).verificationBackfill();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void patternNotesAloneProducesAnAddWhenTheRecordTextAppearsInTwoSessionTranscripts() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("visited berlin", T0)));
    var t2 = new Transcript("s2", List.of(MemoryMessage.user("also in berlin", T0)));

    var stage = DreamStages.of(CLOCK).patternNotes();
    var changes = stage.propose(generation, List.of(t1, t2));

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.ADD);
    assertThat(changes.getFirst().record()).isPresent();
    assertThat(changes.getFirst().record().get().content())
        .isEqualTo("Recurs across 2 sessions (s1,s2): berlin");
  }

  // ------------------------------------------------------------------ what acceptance left behind

  private static MemoryRecord closed(MemoryRecord record) {
    return record.withValidity(
        record
            .validity()
            .invalidate(
                com.integrallis.memory.api.temporal.InvalidationClaim.of(
                    T1,
                    com.integrallis.memory.api.temporal.InvalidationReason.CONTRADICTED,
                    "test",
                    T1)));
  }

  @Test
  void staleInvalidationSkipsARecordAlreadyClosed() {
    var r1 = closed(MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0));
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("no, berlin", T0)));

    assertThat(DreamStages.of(CLOCK).staleInvalidation().propose(generation, List.of(t1)))
        .isEmpty();
  }

  @Test
  void verificationBackfillSkipsAClosedRecordAndOneItAlreadyVerifiedFromTheSameTurn() {
    var stage = DreamStages.of(CLOCK).verificationBackfill();
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("yes, berlin", T0)));
    var open = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var proposed =
        stage.propose(
            new Generation(SCOPE, List.of(open), java.util.Optional.empty()), List.of(t1));
    assertThat(proposed).hasSize(1);

    // As acceptance records it (ProposalReview): the proposal, the stage, then the rationale.
    var note =
        "proposal p1 (verification-backfill): " + proposed.getFirst().deliberation().rationale();
    var verified =
        open.withMetadata(
            com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY,
            com.integrallis.memory.api.provenance.Verification.encode(
                List.of(
                    new com.integrallis.memory.api.provenance.Verification(
                        "jordan",
                        T1,
                        com.integrallis.memory.api.provenance.Trust.REPORTED,
                        java.util.Optional.of(note)))));
    assertThat(
            stage.propose(
                new Generation(SCOPE, List.of(verified), java.util.Optional.empty()), List.of(t1)))
        .as("already verified from this turn")
        .isEmpty();
    var t2 = new Transcript("s2", List.of(MemoryMessage.user("yes, berlin", T0)));
    assertThat(
            stage.propose(
                new Generation(SCOPE, List.of(verified), java.util.Optional.empty()),
                List.of(t1, t2)))
        .as("a confirmation in another session is another cause")
        .hasSize(1);
    assertThat(
            stage.propose(
                new Generation(SCOPE, List.of(closed(open)), java.util.Optional.empty()),
                List.of(t1)))
        .isEmpty();
  }

  @Test
  void patternNotesSkipANoteTheGenerationHoldsAndNeverNoteANote() {
    var stage = DreamStages.of(CLOCK).patternNotes();
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("visited berlin", T0)));
    var t2 = new Transcript("s2", List.of(MemoryMessage.user("also in berlin", T0)));
    var note =
        stage
            .propose(
                new Generation(SCOPE, List.of(r1), java.util.Optional.empty()), List.of(t1, t2))
            .getFirst()
            .record()
            .orElseThrow();

    var accepted = new Generation(SCOPE, List.of(r1, note), java.util.Optional.empty());
    assertThat(stage.propose(accepted, List.of(t1, t2))).isEmpty();
  }

  @Test
  void patternNotesAloneProducesNothingWhenTheRecordAppearsInOnlyOneSession() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("visited berlin", T0)));

    var stage = DreamStages.of(CLOCK).patternNotes();
    var changes = stage.propose(generation, List.of(t1));

    assertThat(changes).isEmpty();
  }

  @Test
  void aStagedDreamComposesTheFourStagesInOrder() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var r2 = MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T1);
    var generation = new Generation(SCOPE, List.of(r1, r2), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("no, berlin", T0)));
    var t2 = new Transcript("s2", List.of(MemoryMessage.user("yes, berlin", T0)));

    var dream =
        Dream.staged(
            CLOCK,
            List.of(
                DreamStages.of(CLOCK).duplicateMerge(),
                DreamStages.of(CLOCK).staleInvalidation(),
                DreamStages.of(CLOCK).verificationBackfill(),
                DreamStages.of(CLOCK).patternNotes()));
    var proposal = dream.propose(SCOPE, generation, List.of(t1, t2));

    // Each stage found changes on this fixture; the total is more than the stage count because
    // some stages match both records.
    assertThat(proposal.changes()).isNotEmpty();
    assertThat(proposal.changes().stream().map(c -> c.deliberation().stage()).distinct().toList())
        .containsExactlyInAnyOrder(
            "duplicate-merge", "stale-invalidation", "verification-backfill", "pattern-notes");
  }

  // ------------------------------------------------------------------ selection by name (surfaces)

  @Test
  void aJobBuiltFromNamesRunsThemInCanonicalOrderAndReportsThem() {
    var dream =
        DreamStages.of(CLOCK).dream(List.of("pattern-notes", "duplicate-merge", "pattern-notes"));
    assertThat(dream.stageNames()).hasValue(List.of("duplicate-merge", "pattern-notes"));
    var generation = new Generation(SCOPE, List.of(), java.util.Optional.empty());
    assertThat(dream.propose(SCOPE, generation, List.of()).stages())
        .containsExactly("duplicate-merge", "pattern-notes");
  }

  @Test
  void everyNameIsAStageThatRecordsThatName() {
    for (var name : DreamStages.NAMES) {
      assertThat(DreamStages.of(CLOCK).stage(name).name()).isEqualTo(name);
    }
  }

  @Test
  void anUnknownOrEmptySelectionIsRefusedNamingTheStages() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DreamStages.of(CLOCK).dream(List.of("dedup")))
        .withMessageContaining("'dedup'")
        .withMessageContaining("duplicate-merge");
    assertThatIllegalArgumentException().isThrownBy(() -> DreamStages.of(CLOCK).dream(List.of()));
  }

  @Test
  void aJobThatDoesNotSayReportsNoStageNames() {
    Dream lambda =
        (scope, generation, transcripts) ->
            Dream.noop(CLOCK).propose(scope, generation, transcripts);
    assertThat(lambda.stageNames()).isEmpty();
    assertThat(Dream.noop(CLOCK).stageNames()).hasValue(List.of());
  }
}
