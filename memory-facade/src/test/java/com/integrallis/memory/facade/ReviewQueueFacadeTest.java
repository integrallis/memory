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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #84 on the facade: who may list the review queue and who may settle it. Listing is a read, so a
 * read-only attachment lists; resolving is a write, so it is refused exactly as the other write
 * paths refuse it (#157), and every resolution names its resolver in the journal.
 */
class ReviewQueueFacadeTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-02T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static Memory.Builder builder() {
    return Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static void claim(Memory memory, String id, String text, String trust, Instant at) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            id,
            JORDAN,
            "semantic",
            text,
            Map.of(
                "subject", "jordan", "predicate", "employer", "trust", trust, "authority", "AGENT"),
            at));
  }

  /** A memory with the queue on and one open conflict: an untrusted challenge to Acme. */
  private static Memory withAConflict(Memory memory) {
    memory.engine().reviewQueue(true);
    claim(memory, "old", "Jordan works at Acme.", "authoritative", T0);
    claim(memory, "new", "Jordan works at Globex.", "untrusted", T1);
    return memory;
  }

  private static String openItem(Memory memory) {
    return memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN).getFirst().id();
  }

  @Test
  void theOwnerResolvesAndTheJournalNamesThemAndHow() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = builder().build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      withAConflict(memory);
      var id = openItem(memory);

      var resolved =
          memory.resolve(
              SELF,
              JORDAN,
              id,
              ReviewResolution.Action.ACCEPT_CANDIDATE,
              WriteAuthority.HUMAN,
              // The incumbent is AUTHORITATIVE: the owner vouches at that trust (#518).
              com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE,
              "confirmed");

      assertThat(resolved.resolution().orElseThrow().by()).isEqualTo("jordan");
      assertThat(resolved.resolution().orElseThrow().at()).isEqualTo(NOW);
      assertThat(lines.getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.SUPERSEDED);
      assertThat(lines.getLast().authority()).contains(WriteAuthority.HUMAN);
      assertThat(lines.getLast().detail())
          .contains(id)
          .contains("ACCEPT_CANDIDATE")
          .contains("by jordan")
          .contains("confirmed");
    }
  }

  @Test
  void aReadOnlyAttachmentListsButCannotResolve() {
    try (var memory = withAConflict(builder().build())) {
      var assistant = Principal.agent("assistant", "acme", "jordan");
      memory.attach(assistant, JORDAN, AccessMode.READ_ONLY);
      var id = openItem(memory);

      assertThat(memory.reviewItems(assistant, JORDAN, ReviewItem.Status.OPEN))
          .extracting(ReviewItem::id)
          .containsExactly(id);
      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(
              () ->
                  memory.resolve(
                      assistant,
                      JORDAN,
                      id,
                      ReviewResolution.Action.DISMISS,
                      WriteAuthority.AGENT,
                      com.integrallis.memory.api.provenance.Trust.REPORTED,
                      ""));
      assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN))
          .as("the refusal changed nothing")
          .hasSize(1);
    }
  }

  @Test
  void aPrincipalThatDoesNotActForTheScopeCanNeitherListNorResolve() {
    try (var memory = withAConflict(builder().build())) {
      var id = openItem(memory);
      for (var outsider :
          List.of(Principal.user("kim", "acme"), Principal.user("jordan", "globex"))) {
        assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
            .isThrownBy(() -> memory.reviewItems(outsider, JORDAN, ReviewItem.Status.OPEN));
        assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
            .isThrownBy(
                () ->
                    memory.resolve(
                        outsider,
                        JORDAN,
                        id,
                        ReviewResolution.Action.DISMISS,
                        WriteAuthority.HUMAN,
                        com.integrallis.memory.api.provenance.Trust.REPORTED,
                        ""));
      }
      assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN)).hasSize(1);
    }
  }

  @Test
  void itemsAreListedByHowLongTheyHaveWaited() {
    var clock = new MovableClock(NOW);
    try (var memory = withAConflict(Memory.builder().embedder(EMBEDDER).clock(clock).build())) {
      // Queued when admission ran, at NOW; a day passes before anyone looks.
      clock.now = NOW.plus(Duration.ofDays(1));
      assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN, Duration.ofHours(12)))
          .hasSize(1);
      assertThat(memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN, Duration.ofDays(2)))
          .isEmpty();
      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(
              () ->
                  memory.reviewItems(
                      SELF, JORDAN, ReviewItem.Status.OPEN, Duration.ofHours(1).negated()));
    }
  }

  /** A clock a test moves forward by hand. */
  private static final class MovableClock extends Clock {
    private volatile Instant now;

    MovableClock(Instant start) {
      this.now = start;
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void anOpenItemSurvivesARestartAndCanBeResolvedAfterIt(@TempDir Path directory) {
    String id;
    try (var memory = withAConflict(builder().persistentIn(directory).build())) {
      id = openItem(memory);
    }
    try (var reopened = builder().persistentIn(directory).build()) {
      reopened.engine().reviewQueue(true);
      assertThat(reopened.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN))
          .extracting(ReviewItem::id)
          .containsExactly(id);

      reopened.resolve(
          SELF,
          JORDAN,
          id,
          ReviewResolution.Action.DISMISS,
          WriteAuthority.HUMAN,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          "noise");

      assertThat(reopened.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN)).isEmpty();
      assertThat(reopened.reviewItems(SELF, JORDAN, ReviewItem.Status.RESOLVED))
          .singleElement()
          .satisfies(
              item -> assertThat(item.resolution().orElseThrow().reason()).isEqualTo("noise"));
    }
  }
}
