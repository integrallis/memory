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

  /**
   * When the transcripts' turns were said: after every fixture record (stale-invalidation acts only
   * on what was recorded before the turn that retracts it).
   */
  private static final Instant TURN = Instant.parse("2026-03-03T00:00:00Z");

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
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("no, berlin", TURN), MemoryMessage.assistant("ack", T0)),
            java.util.Optional.empty());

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
    var transcript =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("berlin", T0)),
            java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).staleInvalidation();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void verificationBackfillAloneProducesAVerifyWhenATranscriptConfirmsARecord() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("yes, berlin", TURN)),
            java.util.Optional.empty());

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
    var transcript =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("berlin", T0)),
            java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).verificationBackfill();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void patternNotesAloneProducesAnAddWhenTheRecordTextAppearsInTwoSessionTranscripts() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("visited berlin", T0)),
            java.util.Optional.empty());
    var t2 =
        new Transcript(
            "s2",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("also in berlin", T0)),
            java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).patternNotes();
    var changes = stage.propose(generation, List.of(t1, t2));

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.ADD);
    assertThat(changes.getFirst().record()).isPresent();
    assertThat(changes.getFirst().record().get().content())
        .isEqualTo("Recurs across 2 sessions (s1,s2) from a: berlin");
  }

  /**
   * A pattern note restates its source, so it is believed no more than the source (#651 review): an
   * UNTRUSTED record recurring in two sessions gives a note that is not above UNTRUSTED, and a
   * REPORTED or more trusted source gives one at REPORTED, which carries no key.
   */
  @Test
  void aPatternNoteIsNotBelievedMoreThanItsSource() {
    for (var source : com.integrallis.memory.api.provenance.Trust.values()) {
      var r1 =
          MemoryRecord.create(
              "a",
              SCOPE,
              MemoryType.EPISODIC,
              "berlin",
              Map.of(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, source.declared()),
              T0);
      var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
      var t1 =
          new Transcript(
              "s1",
              java.util.Optional.empty(),
              List.of(MemoryMessage.user("visited berlin", T0)),
              java.util.Optional.empty());
      var t2 =
          new Transcript(
              "s2",
              java.util.Optional.empty(),
              List.of(MemoryMessage.user("also in berlin", T0)),
              java.util.Optional.empty());

      var note =
          DreamStages.of(CLOCK)
              .patternNotes()
              .propose(generation, List.of(t1, t2))
              .getFirst()
              .record()
              .orElseThrow();

      var noted = com.integrallis.memory.api.provenance.Trust.of(note.metadata());
      assertThat(noted).as("note of a %s source", source).isLessThanOrEqualTo(source);
      assertThat(noted).isLessThanOrEqualTo(com.integrallis.memory.api.provenance.Trust.REPORTED);
    }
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
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("no, berlin", TURN)),
            java.util.Optional.empty());

    assertThat(DreamStages.of(CLOCK).staleInvalidation().propose(generation, List.of(t1)))
        .isEmpty();
  }

  @Test
  void verificationBackfillSkipsAClosedRecordAndOneItAlreadyVerifiedFromTheSameTurn() {
    var stage = DreamStages.of(CLOCK).verificationBackfill();
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("yes, berlin", TURN)),
            java.util.Optional.empty());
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
    var t2 =
        new Transcript(
            "s2",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("yes, berlin", TURN)),
            java.util.Optional.empty());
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
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("visited berlin", T0)),
            java.util.Optional.empty());
    var t2 =
        new Transcript(
            "s2",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("also in berlin", T0)),
            java.util.Optional.empty());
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
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("visited berlin", T0)),
            java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).patternNotes();
    var changes = stage.propose(generation, List.of(t1));

    assertThat(changes).isEmpty();
  }

  @Test
  void aStagedDreamComposesTheFourStagesInOrder() {
    // One record pair per stage, so no stage's change touches another's (where they do, the job's
    // precedence applies: aJobComposesItsStagesSoNoRecordIsClosedTwiceAndNoSurvivorIsClosed).
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "paris", Map.of(), T0);
    var r2 = MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "paris", Map.of(), T1);
    var r3 = MemoryRecord.create("c", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var r4 = MemoryRecord.create("d", SCOPE, MemoryType.EPISODIC, "rome", Map.of(), T0);
    var r5 = MemoryRecord.create("e", SCOPE, MemoryType.EPISODIC, "oslo", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1, r2, r3, r4, r5), java.util.Optional.empty());
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("no, berlin", TURN), MemoryMessage.user("yes, rome", TURN)),
            java.util.Optional.empty());
    var t2 =
        new Transcript(
            "s2",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("visited oslo", TURN)),
            java.util.Optional.empty());
    var t3 =
        new Transcript(
            "s3",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("back in oslo", TURN)),
            java.util.Optional.empty());

    var dream =
        Dream.staged(
            CLOCK,
            List.of(
                DreamStages.of(CLOCK).duplicateMerge(),
                DreamStages.of(CLOCK).staleInvalidation(),
                DreamStages.of(CLOCK).verificationBackfill(),
                DreamStages.of(CLOCK).patternNotes()));
    var proposal = dream.propose(SCOPE, generation, List.of(t1, t2, t3));

    // Each stage found exactly its own change, in stage order.
    assertThat(proposal.changes()).hasSize(4);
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

  // ------------------------------------------------------------------ review of #452

  @Test
  void duplicateMergeNeverMergesAcrossAgentsOrAccessPolicies() {
    var a =
        MemoryRecord.create(
            "a", SCOPE.withAgent("planner"), MemoryType.EPISODIC, "x", Map.of(), T0);
    var b =
        MemoryRecord.create("b", SCOPE.withAgent("coder"), MemoryType.EPISODIC, "x", Map.of(), T1);
    var c =
        MemoryRecord.create("c", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T0)
            .withAccess(com.integrallis.memory.api.security.AccessPolicy.ownedBy("jordan"));
    var d = MemoryRecord.create("d", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T1);
    var generation = new Generation(SCOPE, List.of(a, b, c, d), java.util.Optional.empty());

    assertThat(DreamStages.of(CLOCK).duplicateMerge().propose(generation, List.of()))
        .as("no record is closed in favour of one its owner may not read")
        .isEmpty();
  }

  @Test
  void staleInvalidationReachesOnlyWhatWasRecordedBeforeTheRetractingTurn() {
    var before = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var after =
        MemoryRecord.create(
            "b",
            SCOPE,
            MemoryType.EPISODIC,
            "berlin",
            Map.of("topics", "again"),
            TURN.plusSeconds(1));
    var generation = new Generation(SCOPE, List.of(before, after), java.util.Optional.empty());
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("no, berlin", TURN)),
            java.util.Optional.empty());

    assertThat(DreamStages.of(CLOCK).staleInvalidation().propose(generation, List.of(t1)))
        .extracting(c -> c.target().orElseThrow())
        .containsExactly("a");
  }

  @Test
  void patternNoteIdsDoNotCollideWhereListHashCodesDo() {
    // "Aa" and "BB" share String.hashCode, so List.of("Aa", "s9") and List.of("BB", "s9") share
    // List.hashCode: the old id scheme gave both session sets one note id.
    assertThat(List.of("Aa", "s9").hashCode()).isEqualTo(List.of("BB", "s9").hashCode());
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var stage = DreamStages.of(CLOCK).patternNotes();
    var one =
        stage.propose(
            generation,
            List.of(
                new Transcript(
                    "Aa",
                    java.util.Optional.empty(),
                    List.of(MemoryMessage.user("berlin", TURN)),
                    java.util.Optional.empty()),
                new Transcript(
                    "s9",
                    java.util.Optional.empty(),
                    List.of(MemoryMessage.user("berlin", TURN)),
                    java.util.Optional.empty())));
    var two =
        stage.propose(
            generation,
            List.of(
                new Transcript(
                    "BB",
                    java.util.Optional.empty(),
                    List.of(MemoryMessage.user("berlin", TURN)),
                    java.util.Optional.empty()),
                new Transcript(
                    "s9",
                    java.util.Optional.empty(),
                    List.of(MemoryMessage.user("berlin", TURN)),
                    java.util.Optional.empty())));
    assertThat(one.getFirst().record().orElseThrow().id())
        .isNotEqualTo(two.getFirst().record().orElseThrow().id());
  }

  @Test
  void aJobComposesItsStagesSoNoRecordIsClosedTwiceAndNoSurvivorIsClosed() {
    var a = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T0);
    var b = MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "y", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(a, b), java.util.Optional.empty());
    var aIn = new Citation.RecordInput("a", a.contentHash());
    var bIn = new Citation.RecordInput("b", b.contentHash());
    DreamStage merge = fixed("merge", why -> List.of(Change.supersedeBy("b", "a", why.apply(aIn))));
    DreamStage retract =
        fixed(
            "retract",
            why ->
                List.of(
                    Change.invalidate("a", why.apply(aIn)),
                    Change.invalidate("a", why.apply(aIn)),
                    Change.invalidate("b", why.apply(bIn))));
    DreamStage confirm = fixed("confirm", why -> List.of(Change.verify("a", why.apply(aIn))));

    var proposal =
        Dream.staged(CLOCK, List.of(merge, retract, confirm)).propose(SCOPE, generation, List.of());

    // INVALIDATE takes precedence: the merge keeps a survivor the retraction closes, so it goes;
    // each target is closed once; a verification of a closed record goes.
    assertThat(proposal.changes())
        .extracting(Change::operation, c -> c.target().orElseThrow())
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(Change.Operation.INVALIDATE, "a"),
            org.assertj.core.groups.Tuple.tuple(Change.Operation.INVALIDATE, "b"));
    assertThat(proposal.stages()).containsExactly("merge", "retract", "confirm");
  }

  private static DreamStage fixed(
      String name,
      java.util.function.Function<java.util.function.Function<Citation, Deliberation>, List<Change>>
          changes) {
    return new DreamStage() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public List<Change> propose(Generation g, List<Transcript> t) {
        return changes.apply(input -> Deliberation.of(name, List.of(input), name));
      }
    };
  }

  @Test
  void aTurnRetractingTheTextIsNotARecurrence() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var stage = DreamStages.of(CLOCK).patternNotes();
    var retracted =
        List.of(
            new Transcript(
                "s1",
                java.util.Optional.empty(),
                List.of(MemoryMessage.user("no, berlin", TURN)),
                java.util.Optional.empty()),
            new Transcript(
                "s2",
                java.util.Optional.empty(),
                List.of(MemoryMessage.user("wrong: berlin", TURN)),
                java.util.Optional.empty()));
    assertThat(stage.propose(generation, retracted)).as("two retractions").isEmpty();
    var once =
        List.of(
            new Transcript(
                "s1",
                java.util.Optional.empty(),
                List.of(MemoryMessage.user("visited berlin", TURN)),
                java.util.Optional.empty()),
            new Transcript(
                "s2",
                java.util.Optional.empty(),
                List.of(MemoryMessage.user("correction: berlin", TURN)),
                java.util.Optional.empty()));
    assertThat(stage.propose(generation, once)).as("one recurrence and one retraction").isEmpty();
  }

  // ------------------------------------------------------------------ review of #467

  @Test
  void markersAreWholeWords() {
    assertThat(DreamStages.retracts("No, berlin", "berlin")).isTrue();
    assertThat(DreamStages.retracts("wrong: berlin", "berlin")).isTrue();
    assertThat(DreamStages.retracts("In Reno, berlin", "berlin")).as("reno").isFalse();
    assertThat(DreamStages.retracts("Casino berlin", "berlin")).as("casino").isFalse();
    assertThat(DreamStages.confirms("Yes, berlin", "berlin")).isTrue();
    assertThat(DreamStages.confirms("That's right, berlin", "berlin")).isTrue();
    assertThat(DreamStages.confirms("Incorrect, berlin", "berlin")).as("incorrect").isFalse();
    assertThat(DreamStages.confirms("Untrue: berlin", "berlin")).as("untrue").isFalse();
    assertThat(DreamStages.retracts("Incorrect, berlin", "berlin")).isTrue();
  }

  @Test
  void aSessionsTurnsActOnlyOnItsOwnersRecords() {
    var planners =
        MemoryRecord.create(
            "p", SCOPE.withAgent("planner"), MemoryType.EPISODIC, "berlin", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(planners), java.util.Optional.empty());
    var coder = java.util.Optional.of("coder");
    var retract =
        new Transcript(
            "c1",
            coder,
            List.of(MemoryMessage.user("no, berlin", TURN)),
            java.util.Optional.empty());
    var confirm =
        new Transcript(
            "c2",
            coder,
            List.of(MemoryMessage.user("yes, berlin", TURN)),
            java.util.Optional.empty());
    var mention =
        new Transcript(
            "c3", coder, List.of(MemoryMessage.user("berlin", TURN)), java.util.Optional.empty());
    var stages = DreamStages.of(CLOCK);
    assertThat(stages.staleInvalidation().propose(generation, List.of(retract))).isEmpty();
    assertThat(stages.verificationBackfill().propose(generation, List.of(confirm))).isEmpty();
    assertThat(stages.patternNotes().propose(generation, List.of(confirm, mention))).isEmpty();
    var planner = java.util.Optional.of("planner");
    assertThat(
            stages
                .staleInvalidation()
                .propose(
                    generation,
                    List.of(
                        new Transcript(
                            "p1",
                            planner,
                            List.of(MemoryMessage.user("no, berlin", TURN)),
                            java.util.Optional.empty()))))
        .hasSize(1);
  }

  @Test
  void aRetractedSurvivorHandsItsGroupToTheNextEarliestMember() {
    var d1 = MemoryRecord.create("d1", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T0);
    var d2 =
        MemoryRecord.create(
            "d2", SCOPE, MemoryType.EPISODIC, "x", Map.of("k", "2"), TURN.plusSeconds(1));
    var d3 =
        MemoryRecord.create(
            "d3", SCOPE, MemoryType.EPISODIC, "x", Map.of("k", "3"), TURN.plusSeconds(2));
    var generation = new Generation(SCOPE, List.of(d1, d2, d3), java.util.Optional.empty());
    var t1 =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("no, x", TURN)),
            java.util.Optional.empty());
    var proposal =
        Dream.staged(
                CLOCK,
                List.of(
                    DreamStages.of(CLOCK).duplicateMerge(),
                    DreamStages.of(CLOCK).staleInvalidation()))
            .propose(SCOPE, generation, List.of(t1));
    assertThat(proposal.changes())
        .extracting(Change::operation, c -> c.target().orElseThrow(), c -> c.survivor().orElse(""))
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(Change.Operation.INVALIDATE, "d1", ""),
            org.assertj.core.groups.Tuple.tuple(Change.Operation.SUPERSEDE, "d3", "d2"));
  }

  @Test
  void aReplacingSupersedeCitingARecordAnotherStageClosesIsDropped() {
    var a = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "x", Map.of(), T0);
    var n = MemoryRecord.create("n", SCOPE, MemoryType.EPISODIC, "note", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(a, n), java.util.Optional.empty());
    var aIn = new Citation.RecordInput("a", a.contentHash());
    var nIn = new Citation.RecordInput("n", n.contentHash());
    var replacement = MemoryRecord.create("n2", SCOPE, MemoryType.EPISODIC, "note 2", Map.of(), T1);
    DreamStage retract = fixed("retract", why -> List.of(Change.invalidate("a", why.apply(aIn))));
    DreamStage renote =
        new DreamStage() {
          @Override
          public String name() {
            return "renote";
          }

          @Override
          public List<Change> propose(Generation g, List<Transcript> t) {
            return List.of(
                Change.supersede(
                    "n", replacement, Deliberation.of("renote", List.of(aIn, nIn), "grown")));
          }
        };
    var proposal =
        Dream.staged(CLOCK, List.of(retract, renote)).propose(SCOPE, generation, List.of());
    assertThat(proposal.changes())
        .extracting(Change::operation)
        .containsExactly(Change.Operation.INVALIDATE);
  }
}
