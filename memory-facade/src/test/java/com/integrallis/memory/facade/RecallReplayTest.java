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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RecallReplay;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * #523, the differential test: record a recall and its manifest, then write, supersede, retract,
 * touch and erase, and replay the recall at the recorded instants. Each step states which
 * difference it can cause and why; a step that causes none is asserted to cause none.
 */
class RecallReplayTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String QUERY = "release";

  /** A clock the test moves forward. */
  static final class Moving extends Clock {
    Instant now = T0;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** Every release note points at the query, a little less each; anything else is orthogonal. */
  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          if (text.equals(QUERY)) {
            v[0] = 1;
          } else if (text.contains("release")) {
            var lean = 0.1f * (Math.floorMod(text.hashCode(), 5) + 1);
            v[0] = 1;
            v[1] = lean;
          } else {
            v[2] = 1;
          }
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  static MemoryRecord note(String id, String text, Instant at) {
    return MemoryRecord.create(
        id,
        JORDAN,
        MemoryType.SEMANTIC,
        text,
        Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
        at);
  }

  /**
   * A replay as the REST route runs one: the recall at the recorded instants, then the comparison.
   */
  static RecallReplay replay(
      Memory memory,
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      String context,
      com.integrallis.memory.api.query.RecallManifest recorded) {
    var replayed = memory.replayRecall(who, scope, query, k, filter, context, recorded);
    return memory.compareReplay(who, scope, recorded, replayed.manifest());
  }

  static Map<String, RecallReplay.Difference> byId(RecallReplay replay) {
    return replay.differences().stream()
        .collect(Collectors.toMap(RecallReplay.Difference::id, Function.identity()));
  }

  @Test
  void aReplayAfterWritesSupersessionAndRetractionRebuildsTheResultAndNamesWhatMoved() {
    var clock = new Moving();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      memory.remember(USER, note("b", "The release notes are drafted.", T0));
      memory.remember(USER, note("c", "The release owner is Dana.", T0));

      clock.now = T0.plusSeconds(60);
      var recorded =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(recorded.admitted()).hasSize(2);
      var served = recorded.admitted().stream().map(each -> each.id()).toList();

      // An immediate replay is identical: nothing changed, and the replay itself writes nothing.
      clock.now = T0.plusSeconds(61);
      var same = replay(memory, USER, JORDAN, QUERY, 2, MemoryFilter.any(), "", recorded);
      assertThat(same.differences()).isEmpty();
      assertThat(same.identical()).isTrue();

      // A write after the recall is not known at the recorded instant: no difference.
      clock.now = T0.plusSeconds(120);
      memory.remember(USER, note("d", "The release is the release of the release.", clock.now));
      // A retraction after the recall: the known-at read still holds the record as it was.
      memory.invalidate(USER, JORDAN, served.get(1), InvalidationReason.RETRACTED);
      // A supersession after the recall: the superseded version is still current as known then,
      // but the store wrote supersededBy into it in place, so its content hash moved.
      memory.supersede(
          USER,
          JORDAN,
          served.getFirst(),
          null,
          note("a2", "The release ships Thursday.", clock.now));

      clock.now = T0.plusSeconds(180);
      var replay = replay(memory, USER, JORDAN, QUERY, 2, MemoryFilter.any(), "", recorded);
      var replayedIds = replay.replayed().admitted().stream().map(each -> each.id()).toList();
      assertThat(replayedIds).as("the same records, in the same order").isEqualTo(served);
      assertThat(replayedIds).doesNotContain("d", "a2");
      var differences = byId(replay);
      assertThat(differences).containsOnlyKeys(served.getFirst());
      var changed = differences.get(served.getFirst());
      assertThat(changed.kind()).isEqualTo(RecallReplay.Kind.VERSION_CHANGED);
      assertThat(changed.cause()).isEqualTo(RecallReplay.Cause.WRITTEN_IN_PLACE);
    }
  }

  /**
   * Two notes the query ranks level: on embeddings alone each is at cosine 0.707 from the query, so
   * the id breaks the tie for a and recency is the only thing that can move them. "drafted" points
   * at b alone.
   */
  static final String TWIN_QUERY = "release";

  static final String TWIN_A = "The release ships Friday";

  static final String TWIN_B = "The release notes drafted";

  static final Embedder TWINS =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return switch (text) {
            case TWIN_QUERY -> new float[] {1, 0, 0, 0};
            case TWIN_A -> new float[] {1, 1, 0, 0};
            case TWIN_B -> new float[] {1, 0, 1, 0};
            case "drafted" -> new float[] {0, 0, 1, 0};
            default -> new float[] {0, 0, 0, 1};
          };
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  @Test
  void accessTimeWriteBackIsADifferenceAKnownAtReadCannotUndo() {
    var clock = new Moving();
    try (var memory =
        Memory.builder()
            .embedder(TWINS)
            // Recency on (off by default since #842): the test is about its novelty half.
            .retrieval(
                com.integrallis.memory.api.query.RetrievalSettings.defaults()
                    .semanticOnly()
                    .withRecency(0.8))
            .clock(clock)
            .build()) {
      memory.remember(USER, note("a", TWIN_A, T0));
      memory.remember(USER, note("b", TWIN_B, T0));

      // Both fit the budget of two, so blending decides their order; on a tie, the id puts a first.
      clock.now = T0.plusSeconds(30L * 86_400);
      var recorded =
          memory
              .recallWithManifest(USER, JORDAN, TWIN_QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(recorded.admitted()).extracting(each -> each.id()).containsExactly("a", "b");

      // A later recall reads only b ("drafted" points at b alone) and writes its access time back,
      // in place: nothing versions lastAccessedAt, and recency's novelty half scores it.
      clock.now = T0.plusSeconds(31L * 86_400);
      assertThat(memory.recall(USER, JORDAN, "drafted", 1, MemoryFilter.any(), true))
          .extracting(MemoryRecord::id)
          .containsExactly("b");

      // The replay reads as known then and scores at the recorded instant, and b still comes first:
      // its access time is a day after that instant, which no known-at read can take back.
      var replay = replay(memory, USER, JORDAN, TWIN_QUERY, 2, MemoryFilter.any(), "", recorded);
      assertThat(replay.replayed().admitted())
          .extracting(each -> each.id())
          .containsExactly("b", "a");
      var differences = byId(replay);
      assertThat(differences).containsOnlyKeys("a", "b");
      assertThat(differences.values())
          .allSatisfy(
              difference -> {
                assertThat(difference.kind()).isEqualTo(RecallReplay.Kind.MOVED);
                assertThat(difference.cause()).isEqualTo(RecallReplay.Cause.RANKING);
              });
    }
  }

  @Test
  void anErasureIsADifferenceAndNothingErasedComesBack() {
    var clock = new Moving();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      memory.remember(USER, note("b", "The release notes are drafted.", T0));
      clock.now = T0.plusSeconds(60);
      var recorded =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();

      clock.now = T0.plusSeconds(120);
      memory.erase(USER, JORDAN, "DSAR-523");

      clock.now = T0.plusSeconds(180);
      var replay = replay(memory, USER, JORDAN, QUERY, 2, MemoryFilter.any(), "", recorded);
      assertThat(replay.replayed().admitted()).isEmpty();
      assertThat(replay.replayed().excluded()).isEmpty();
      assertThat(replay.replayed().unreadable()).hasValue(0);
      assertThat(replay.differences())
          .hasSize(2)
          .allSatisfy(
              difference -> {
                assertThat(difference.kind()).isEqualTo(RecallReplay.Kind.MISSING);
                assertThat(difference.cause()).isEqualTo(RecallReplay.Cause.ERASED);
              });
    }
  }

  @Test
  void aReplayOfAnotherRequestIsRefused() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      var recorded =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThatIllegalArgumentException()
          .isThrownBy(
              () -> replay(memory, USER, JORDAN, "another", 2, MemoryFilter.any(), "", recorded))
          .withMessageContaining("request hash");
    }
  }

  // ---------------------------------------------------------------- review of #596

  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");

  /** Confirms every record: a check on read, which records a verification each time it runs. */
  static final com.integrallis.memory.api.provenance.Validator CONFIRMS =
      new com.integrallis.memory.api.provenance.Validator() {
        @Override
        public String id() {
          return "calendar";
        }

        @Override
        public com.integrallis.memory.api.provenance.Validation validate(
            MemoryRecord record, Instant now) {
          return new com.integrallis.memory.api.provenance.Validation(
              com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED, "");
        }
      };

  /**
   * Jordan's note, and one of the planner's the coder reads through a grant, so a coder's recall
   * writes GRANT_USED journal lines; a validator that records a verification on every read.
   */
  static Memory granted(
      Moving clock,
      java.util.List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> lines) {
    var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build();
    memory
        .engine()
        .admissionJournal(com.integrallis.memory.api.admission.AdmissionJournal.inMemory(lines));
    memory.remember(USER, note("a", "The release ships Friday.", T0));
    memory.remember(
        PLANNER,
        MemoryRecord.create(
            "p",
            JORDAN.withAgent("planner"),
            MemoryType.SEMANTIC,
            "Planner: the release notes are drafted.",
            Map.of(WriteAuthority.KEY, "AGENT"),
            T0));
    memory
        .secured()
        .isolation(
            new com.integrallis.memory.api.security.IsolationPolicy(
                false,
                false,
                true,
                java.util.List.of(
                    new com.integrallis.memory.api.security.AgentGrant("coder", "planner", 10))));
    memory.secured().validator(CONFIRMS);
    return memory;
  }

  static int verifications(Memory memory, MemoryScope scope, String id) {
    return com.integrallis.memory.api.provenance.Verification.allOf(
            memory.engine().get(scope, id).orElseThrow().metadata())
        .size();
  }

  @Test
  void aReplayWritesNoVerificationAndDatesEveryJournalLineNow() {
    var clock = new Moving();
    var lines =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    try (var memory = granted(clock, lines)) {
      clock.now = T0.plusSeconds(60);
      var recorded =
          memory
              .recallWithManifest(CODER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(recorded.admitted()).extracting(each -> each.id()).contains("a", "p");
      var before = verifications(memory, JORDAN, "a");
      var beforeHash = memory.engine().get(JORDAN, "a").orElseThrow().contentHash();

      clock.now = T0.plusSeconds(3600);
      lines.clear();
      var first = replay(memory, CODER, JORDAN, QUERY, 2, MemoryFilter.any(), "", recorded);
      var second = replay(memory, CODER, JORDAN, QUERY, 2, MemoryFilter.any(), "", recorded);

      assertThat(verifications(memory, JORDAN, "a"))
          .as("no verification written")
          .isEqualTo(before);
      assertThat(memory.engine().get(JORDAN, "a").orElseThrow().contentHash())
          .isEqualTo(beforeHash);
      assertThat(second.differences())
          .as("a replay does not move the next")
          .isEqualTo(first.differences());
      assertThat(second.replayed().admitted()).isEqualTo(first.replayed().admitted());
      // An agent is not told how many candidates it may not read (owner decision 2026-12-06).
      assertThat(first.replayed().unreadable()).isEmpty();
      assertThat(lines)
          .as(
              "journal lines a replay writes are dated when it ran, never at the manifest's instant")
          .allSatisfy(line -> assertThat(line.at()).isEqualTo(clock.now));
    }
  }

  @Test
  void aManifestFromTheFutureIsRefusedAndWritesNothing() {
    var clock = new Moving();
    var lines =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    try (var memory = granted(clock, lines)) {
      clock.now = T0.plusSeconds(60);
      var recorded =
          memory
              .recallWithManifest(CODER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      var future = Instant.parse("2099-01-01T00:00:00Z");
      var forged =
          new com.integrallis.memory.api.query.RecallManifest(
              recorded.requestHash(),
              recorded.policyVersion(),
              recorded.budget(),
              future,
              recorded.validAt(),
              recorded.knownAt(),
              recorded.erasureEpoch(),
              recorded.admitted(),
              recorded.excluded(),
              recorded.unreadable());
      var before = verifications(memory, JORDAN, "a");
      lines.clear();
      assertThatIllegalArgumentException()
          .isThrownBy(
              () -> memory.replayRecall(CODER, JORDAN, QUERY, 2, MemoryFilter.any(), "", forged))
          .withMessageContaining("future");
      assertThat(verifications(memory, JORDAN, "a")).isEqualTo(before);
      assertThat(lines).noneMatch(line -> line.at().equals(future));
      assertThat(lines).isEmpty();
    }
  }

  @Test
  void aManifestLargerThanTheCapIsRefusedBeforeItIsCompared() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      var recorded =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      var many =
          new java.util.ArrayList<com.integrallis.memory.api.query.RecallManifest.Admitted>();
      for (var i = 0; i <= RecallReplay.MAX_ENTRIES; i++) {
        many.add(
            new com.integrallis.memory.api.query.RecallManifest.Admitted(
                "id-" + i, "semantic", "", T0, "v", 1));
      }
      var oversized =
          new com.integrallis.memory.api.query.RecallManifest(
              recorded.requestHash(),
              recorded.policyVersion(),
              recorded.budget(),
              recorded.evaluatedAt(),
              recorded.validAt(),
              recorded.knownAt(),
              recorded.erasureEpoch(),
              many,
              java.util.List.of(),
              java.util.OptionalInt.of(0));
      assertThatIllegalArgumentException()
          .isThrownBy(
              () -> memory.replayRecall(USER, JORDAN, QUERY, 2, MemoryFilter.any(), "", oversized))
          .withMessageContaining(String.valueOf(RecallReplay.MAX_ENTRIES));
      var excludedMany =
          new java.util.ArrayList<com.integrallis.memory.api.query.RecallManifest.Excluded>();
      for (var i = 0; i <= RecallReplay.MAX_ENTRIES; i++) {
        excludedMany.add(
            new com.integrallis.memory.api.query.RecallManifest.Excluded(
                "id-" + i, com.integrallis.memory.api.query.RecallManifest.Rule.BUDGET, ""));
      }
      var oversizedExcluded =
          new com.integrallis.memory.api.query.RecallManifest(
              recorded.requestHash(),
              recorded.policyVersion(),
              recorded.budget(),
              recorded.evaluatedAt(),
              recorded.validAt(),
              recorded.knownAt(),
              recorded.erasureEpoch(),
              recorded.admitted(),
              excludedMany,
              java.util.OptionalInt.of(0));
      assertThatIllegalArgumentException()
          .isThrownBy(() -> memory.compareReplay(USER, JORDAN, oversizedExcluded, recorded))
          .withMessageContaining(String.valueOf(RecallReplay.MAX_ENTRIES));
    }
  }

  @Test
  void aMissingRecordStillStoredIsRankingEvenAfterTheEpochMoved() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      var empty =
          new com.integrallis.memory.api.query.RecallManifest(
              "h",
              "v",
              2,
              T0,
              T0,
              T0,
              1,
              java.util.List.of(),
              java.util.List.of(),
              java.util.OptionalInt.of(0));
      var recorded =
          new com.integrallis.memory.api.query.RecallManifest(
              "h",
              "v",
              2,
              T0,
              T0,
              T0,
              0,
              java.util.List.of(
                  new com.integrallis.memory.api.query.RecallManifest.Admitted(
                      "a", "semantic", "", T0, "x", 1),
                  new com.integrallis.memory.api.query.RecallManifest.Admitted(
                      "gone", "semantic", "", T0, "y", 1)),
              java.util.List.of(),
              java.util.OptionalInt.of(0));
      var differences = byId(memory.compareReplay(USER, JORDAN, recorded, empty));
      assertThat(differences.get("a").cause()).isEqualTo(RecallReplay.Cause.RANKING);
      assertThat(differences.get("gone").cause()).isEqualTo(RecallReplay.Cause.ERASED);
    }
  }

  /** Refutes "a" against its source of truth; confirms everything else. */
  static final com.integrallis.memory.api.provenance.Validator REFUTES_A =
      new com.integrallis.memory.api.provenance.Validator() {
        @Override
        public String id() {
          return "factcheck";
        }

        @Override
        public com.integrallis.memory.api.provenance.Validation validate(
            MemoryRecord record, Instant now) {
          return new com.integrallis.memory.api.provenance.Validation(
              record.id().equals("a")
                  ? com.integrallis.memory.api.provenance.Validation.Outcome.REFUTED
                  : com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED,
              "probe");
        }
      };

  /**
   * Review of #596, round 2: a replay withholds what the validator refutes, exactly as recall does,
   * without recording a verification. Serving it would hand out a refuted memory and show a
   * difference the recorded recall never had.
   */
  @Test
  void aReplayWithholdsWhatTheValidatorRefutesAndRecordsNoVerification() {
    var clock = new Moving();
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      memory.remember(USER, note("a", "The release ships Friday.", T0));
      memory.remember(USER, note("b", "The release notes are drafted.", T0));
      memory.secured().validator(REFUTES_A);
      clock.now = T0.plusSeconds(60);
      var recorded =
          memory.recallWithManifest(USER, JORDAN, QUERY, 5, MemoryFilter.any(), false, "");
      assertThat(recorded.records()).extracting(MemoryRecord::id).containsExactly("b");
      var before =
          java.util.List.of(verifications(memory, JORDAN, "a"), verifications(memory, JORDAN, "b"));

      clock.now = T0.plusSeconds(120);
      var replayed =
          memory.replayRecall(USER, JORDAN, QUERY, 5, MemoryFilter.any(), "", recorded.manifest());

      assertThat(replayed.records()).extracting(MemoryRecord::id).containsExactly("b");
      assertThat(replayed.manifest().excluded())
          .anySatisfy(
              e -> {
                assertThat(e.id()).isEqualTo("a");
                assertThat(e.rule())
                    .isEqualTo(com.integrallis.memory.api.query.RecallManifest.Rule.CONFLICT);
              });
      assertThat(
              memory
                  .compareReplay(USER, JORDAN, recorded.manifest(), replayed.manifest())
                  .differences())
          .extracting(RecallReplay.Difference::id)
          .doesNotContain("a");
      assertThat(
              java.util.List.of(
                  verifications(memory, JORDAN, "a"), verifications(memory, JORDAN, "b")))
          .as("the replay's check records no verification")
          .isEqualTo(before);
    }
  }
}
