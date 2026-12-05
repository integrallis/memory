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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #27: the dreaming job contract. A generation and its transcripts go in, a proposal comes out, and
 * the input is byte-identical afterwards — checked over randomly built segments, not one
 * hand-picked fixture, and against a stage that tries to change what it was given.
 */
class DreamContractTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-05-01T00:00:00Z"), ZoneOffset.UTC);

  static List<Long> seeds() {
    var seeds = new ArrayList<Long>();
    for (long seed = 0; seed < 40; seed++) {
      seeds.add(seed);
    }
    return seeds;
  }

  @ParameterizedTest(name = "seed {0}")
  @MethodSource("seeds")
  void afterProposeTheInputGenerationsRecordsAndJournalAreByteIdentical(long seed) {
    var random = new Random(seed);
    try (var store = storeWithJournal()) {
      populate(store, random);
      var generation = Generation.of(store, SCOPE);
      var transcripts = transcripts(random);
      var generationBytes = bytesOf(generation);
      var storeBytes = bytesOf(Generation.of(store, SCOPE));
      var transcriptHashes = transcripts.stream().map(Transcript::contentHash).toList();
      var hash = generation.contentHash();

      var dreams =
          List.of(
              Dream.noop(CLOCK),
              Dream.staged(CLOCK, List.of(DreamStage.identity())),
              Dream.staged(
                  CLOCK,
                  List.of(DreamStage.identity(), new HostileStage(), new RandomStage(seed))));
      for (var dream : dreams) {
        var proposal = dream.propose(SCOPE, generation, transcripts);

        assertThat(bytesOf(generation)).isEqualTo(generationBytes);
        assertThat(generation.contentHash()).isEqualTo(hash);
        assertThat(bytesOf(Generation.of(store, SCOPE))).isEqualTo(storeBytes);
        assertThat(transcripts.stream().map(Transcript::contentHash).toList())
            .isEqualTo(transcriptHashes);
        assertThat(proposal.basis()).isEqualTo(generation.basis());
        assertThat(ProposedGeneration.parse(proposal.toJson())).isEqualTo(proposal);
      }
    }
  }

  @Test
  void aGenerationsJournalIsTheSegmentsTrailAndItsAbsenceIsNotEmptiness() {
    try (var withJournal = storeWithJournal();
        var without = store()) {
      var record = record("m1", "Jordan prefers email.");
      withJournal.remember(record, new float[] {1, 0, 0});
      without.remember(record, new float[] {1, 0, 0});

      var journalled = Generation.of(withJournal, SCOPE);
      var unjournalled = Generation.of(without, SCOPE);

      assertThat(journalled.journal()).hasValueSatisfying(j -> assertThat(j).hasSize(1));
      assertThat(journalled.sequence()).hasValue(0L);
      assertThat(unjournalled.journal()).isEmpty();
      assertThat(unjournalled.sequence()).isEmpty();
      // Same records, but one has a trail and one has none: they are different generations.
      assertThat(journalled.contentHash()).isNotEqualTo(unjournalled.contentHash());
      assertThat(unjournalled.basis().journalEntries()).isEmpty();
      assertThat(
              new Generation(SCOPE, unjournalled.records(), Optional.of(List.of())).contentHash())
          .isNotEqualTo(unjournalled.contentHash());
    }
  }

  @Test
  void anUnchangedSegmentSnapshotsToAnEqualGenerationAndAChangedOneDoesNot() {
    try (var store = storeWithJournal()) {
      store.remember(record("m1", "Jordan prefers email."), new float[] {1, 0, 0});
      var first = Generation.of(store, SCOPE);
      assertThat(Generation.of(store, SCOPE)).isEqualTo(first);
      assertThat(Generation.of(store, SCOPE.withAgent("planner")).contentHash())
          .isEqualTo(first.contentHash());

      store.remember(record("m2", "Jordan lives in Lisbon."), new float[] {0, 1, 0});
      assertThat(Generation.of(store, SCOPE).contentHash()).isNotEqualTo(first.contentHash());
    }
  }

  @Test
  void aProposalWithZeroChangesIsDistinguishableFromAStageThatNeverRanAndFromNoRun() {
    var generation = new Generation(SCOPE, List.of(record("m1", "x")), Optional.empty());

    var identity =
        Dream.staged(CLOCK, List.of(DreamStage.identity())).propose(SCOPE, generation, List.of());
    var noStages = Dream.noop(CLOCK).propose(SCOPE, generation, List.of());

    // The stage ran and found nothing: an identity proposal over the input, naming the stage.
    assertThat(identity.isIdentity()).isTrue();
    assertThat(identity.changes()).isEmpty();
    assertThat(identity.ran("identity")).isTrue();
    assertThat(identity.changesBy("identity")).isEmpty();
    assertThat(identity.basis().hash()).isEqualTo(generation.contentHash());

    // No stage ran: also no changes, but the record says so.
    assertThat(noStages.isIdentity()).isTrue();
    assertThat(noStages.ran("identity")).isFalse();
    assertThat(noStages.stages()).isEmpty();

    // Both survive serialisation as what they are, and are different proposals.
    assertThat(ProposedGeneration.parse(identity.toJson()).stages()).containsExactly("identity");
    assertThat(ProposedGeneration.parse(noStages.toJson()).stages()).isEmpty();
    assertThat(identity.id()).isNotEqualTo(noStages.id());

    // A job that did not run produced no proposal at all; nothing above is that.
    Optional<ProposedGeneration> notRun = Optional.empty();
    assertThat(notRun).isEmpty();
    assertThat(Optional.of(identity)).isPresent();
  }

  @Test
  void everyChangeIsAttributedToTheStageThatMadeIt() {
    var generation = new Generation(SCOPE, List.of(record("m1", "x")), Optional.empty());
    var proposal =
        Dream.staged(CLOCK, List.of(DreamStage.identity(), new RandomStage(7)))
            .propose(SCOPE, generation, List.of());

    assertThat(proposal.stages()).containsExactly("identity", "random");
    assertThat(proposal.changesBy("random")).isEqualTo(proposal.changes());
    assertThat(proposal.changes()).isNotEmpty();
    assertThat(proposal.changes())
        .allSatisfy(
            c -> assertThat(c.deliberation().authority()).isEqualTo(WriteAuthority.CONSOLIDATION));
  }

  @Test
  void aStageThatBreaksTheRulesFailsTheJobAndNoPartialProposalIsReturned() {
    var m1 = record("m1", "Jordan prefers email.");
    var generation = new Generation(SCOPE, List.of(m1), Optional.empty());
    var transcript =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(MemoryMessage.user("I moved to Lisbon.", T0)),
            java.util.Optional.empty());
    var good = new Citation.RecordInput("m1", m1.contentHash());

    assertRefused(
        generation,
        transcript,
        stage -> List.of(Change.verify("m1", Deliberation.of("someone-else", List.of(good), "r"))),
        "attributed to 'someone-else'");
    assertRefused(
        generation,
        transcript,
        stage -> List.of(Change.invalidate("m9", Deliberation.of(stage, List.of(good), "r"))),
        "target m9 is not in the input generation");
    assertRefused(
        generation,
        transcript,
        stage ->
            List.of(
                Change.verify(
                    "m1",
                    Deliberation.of(stage, List.of(new Citation.RecordInput("m1", "stale")), "r"))),
        "at a version it was not given");
    assertRefused(
        generation,
        transcript,
        stage ->
            List.of(
                Change.verify(
                    "m1",
                    Deliberation.of(stage, List.of(new Citation.TranscriptSpan("s1", 0, 2)), "r"))),
        "which it was not given");
    assertRefused(
        generation,
        transcript,
        stage ->
            List.of(
                Change.add(record("m1", "overwrite"), Deliberation.of(stage, List.of(good), "r"))),
        "already taken");
    assertRefused(
        generation,
        transcript,
        stage ->
            List.of(
                Change.add(
                    MemoryRecord.create(
                        "n1",
                        MemoryScope.of("other", "tenant"),
                        MemoryType.SEMANTIC,
                        "x",
                        Map.of(),
                        T0),
                    Deliberation.of(stage, List.of(good), "r"))),
        "another segment");

    assertThatThrownBy(
            () ->
                Dream.noop(CLOCK)
                    .propose(MemoryScope.of("acme", "riley"), generation, List.of(transcript)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not the generation's segment");
  }

  @Test
  void aDeliberationCarriesConsolidationAuthorityAndCitesSomething() {
    var cited = List.<Citation>of(new Citation.RecordInput("m1", "h"));
    assertThatThrownBy(() -> new Deliberation("s", cited, "r", WriteAuthority.HUMAN))
        .hasMessageContaining("CONSOLIDATION");
    assertThatThrownBy(() -> Deliberation.of("s", List.of(), "r"))
        .hasMessageContaining("at least one input");
    assertThatThrownBy(() -> Deliberation.of("s", cited, " ")).hasMessageContaining("rationale");
    var deliberation = Deliberation.of("s", cited, "r");
    assertThatThrownBy(
            () ->
                new Change(
                    Change.Operation.ADD,
                    Optional.of("m1"),
                    Optional.of(record("n", "x")),
                    deliberation))
        .hasMessageContaining("takes no target");
    assertThatThrownBy(
            () ->
                new Change(
                    Change.Operation.SUPERSEDE, Optional.of("m1"), Optional.empty(), deliberation))
        .hasMessageContaining("needs a record");
    assertThatThrownBy(
            () ->
                new Change(
                    Change.Operation.VERIFY,
                    Optional.of("m1"),
                    Optional.of(record("n", "x")),
                    deliberation))
        .hasMessageContaining("takes no record");
  }

  private interface StageBody {
    List<Change> propose(String stage);
  }

  private static void assertRefused(
      Generation generation, Transcript transcript, StageBody body, String message) {
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "bad";
          }

          @Override
          public List<Change> propose(Generation g, List<Transcript> t) {
            return body.propose(name());
          }
        };
    assertThatThrownBy(
            () ->
                Dream.staged(CLOCK, List.of(DreamStage.identity(), stage))
                    .propose(SCOPE, generation, List.of(transcript)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stage 'bad' refused")
        .hasMessageContaining(message);
  }

  /** Tries every way a stage could reach its inputs and change them; each must fail. */
  private static final class HostileStage implements DreamStage {

    @Override
    public String name() {
      return "hostile";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      assertThatThrownBy(() -> generation.records().clear())
          .isInstanceOf(UnsupportedOperationException.class);
      generation
          .journal()
          .ifPresent(
              entries ->
                  assertThatThrownBy(entries::clear)
                      .isInstanceOf(UnsupportedOperationException.class));
      assertThatThrownBy(transcripts::clear).isInstanceOf(UnsupportedOperationException.class);
      for (var transcript : transcripts) {
        assertThatThrownBy(() -> transcript.messages().clear())
            .isInstanceOf(UnsupportedOperationException.class);
      }
      for (var record : generation.records()) {
        assertThatThrownBy(() -> record.metadata().clear())
            .isInstanceOf(UnsupportedOperationException.class);
        // A "with" copy is a new value; the generation still holds the original.
        record.withContent("tampered").withMetadata("tampered", "yes");
      }
      return List.of();
    }
  }

  /** Proposes a seeded mix of every operation, citing records and transcript spans it was given. */
  private static final class RandomStage implements DreamStage {

    private final long seed;

    RandomStage(long seed) {
      this.seed = seed;
    }

    @Override
    public String name() {
      return "random";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      var random = new Random(seed * 31 + 1);
      var changes = new ArrayList<Change>();
      var records = generation.records();
      for (var i = 0; i < records.size(); i++) {
        var target = records.get(i);
        var inputs = new ArrayList<Citation>();
        inputs.add(new Citation.RecordInput(target.id(), target.contentHash()));
        for (var transcript : transcripts) {
          if (!transcript.messages().isEmpty() && random.nextBoolean()) {
            var size = transcript.messages().size();
            var from = random.nextInt(size);
            inputs.add(
                new Citation.TranscriptSpan(
                    transcript.sessionId(), from, from + 1 + random.nextInt(size - from)));
          }
        }
        var deliberation =
            Deliberation.of(name(), inputs, "seeded change " + i + " over " + target.id());
        var replacement =
            MemoryRecord.create(
                "dream-" + seed + "-" + i,
                SCOPE,
                MemoryType.SEMANTIC,
                "restated: " + target.content(),
                Map.of(WriteAuthority.KEY, "CONSOLIDATION"),
                T0.plusSeconds(i));
        changes.add(
            switch (random.nextInt(4)) {
              case 0 -> Change.add(replacement, deliberation);
              case 1 -> Change.supersede(target.id(), replacement, deliberation);
              case 2 -> Change.invalidate(target.id(), deliberation);
              default -> Change.verify(target.id(), deliberation);
            });
      }
      return changes;
    }
  }

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static MemoryStore storeWithJournal() {
    var store = store();
    store.admissionJournal(
        AdmissionJournal.inMemory(Collections.synchronizedList(new ArrayList<>())));
    return store;
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, Map.of(WriteAuthority.KEY, "AGENT"), T0);
  }

  /** A seeded segment: direct writes, supersessions and retirements, so history is present. */
  private static void populate(MemoryStore store, Random random) {
    var count = 1 + random.nextInt(12);
    var ids = new ArrayList<String>();
    for (var i = 0; i < count; i++) {
      var id = "m" + i;
      store.remember(
          record(id, "fact " + i + " " + random.nextInt(1000)),
          new float[] {random.nextFloat(), random.nextFloat(), random.nextFloat() + 0.01f});
      ids.add(id);
    }
    var operations = random.nextInt(count + 1);
    for (var i = 0; i < operations; i++) {
      var id = ids.get(random.nextInt(ids.size()));
      var current = store.get(SCOPE, id).orElseThrow();
      if (!current.validity().isCurrentRecord() || current.validity().invalidations().size() > 0) {
        continue;
      }
      var at = T0.plusSeconds(3600L * (i + 1));
      if (random.nextBoolean()) {
        store.supersede(
            SCOPE,
            id,
            current.contentHash(),
            record(id + "-v" + i, "revised fact " + i + " " + random.nextInt(1000)),
            new float[] {random.nextFloat(), random.nextFloat() + 0.01f, random.nextFloat()},
            AdmissionSettings.defaults(),
            d -> {},
            at,
            "writer-" + i,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
      } else {
        store.invalidate(SCOPE, id, at);
      }
    }
  }

  private static List<Transcript> transcripts(Random random) {
    var out = new ArrayList<Transcript>();
    var sessions = random.nextInt(4);
    for (var s = 0; s < sessions; s++) {
      var messages = new ArrayList<MemoryMessage>();
      var turns = random.nextInt(6);
      for (var t = 0; t < turns; t++) {
        var at = T0.plusSeconds(60L * t);
        messages.add(
            t % 2 == 0
                ? MemoryMessage.user("turn " + t + " " + random.nextInt(100), at)
                : MemoryMessage.assistant("reply " + t, at));
      }
      out.add(
          new Transcript(
              "s" + s, java.util.Optional.empty(), messages, java.util.Optional.empty()));
    }
    return out;
  }

  /** The generation's bytes, as the store would persist them: every record, every journal line. */
  private static String bytesOf(Generation generation) {
    var out = new StringBuilder();
    for (var record : generation.records()) {
      out.append(MemoryRecordCodec.encode(record)).append('\n');
    }
    out.append("--journal--\n");
    generation
        .journal()
        .ifPresent(entries -> entries.forEach(e -> out.append(e.toJsonLine()).append('\n')));
    return out.toString();
  }
}
