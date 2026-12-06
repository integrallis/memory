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
            .retrieval(com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly())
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
      assertThat(replay.replayed().unreadable()).isZero();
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
}
