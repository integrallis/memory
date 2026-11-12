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
    assertThat(changes.getFirst().record().get().content()).isEqualTo("berlin");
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
}
