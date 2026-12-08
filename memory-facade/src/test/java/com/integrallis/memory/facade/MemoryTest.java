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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The facade: everything the library does, reachable from one builder, secured by default.
 *
 * <p>The point under test is assembly, not the parts — every subsystem here has its own suite. What
 * the facade owes callers is that the defaults compose correctly, that a caller cannot reach the
 * engine except as a principal, and that the whole thing needs exactly one required argument to
 * stand up: something that can embed.
 */
class MemoryTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** Deterministic toy: direction from content hash, no model needed. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final MutableClock clock = new MutableClock(T0);
  private final Memory memory = Memory.builder().embedder(EMBEDDER).clock(clock).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }
  }

  /**
   * A text longer than the embedder's window is stored, not refused (#65). The toy refuses over 80
   * characters as the in-process models refuse over their token window; it embeds a bag of words so
   * a query made of the tail's words lands on the pooled vector.
   */
  @Test
  void aTextLongerThanTheEmbeddersWindowIsAdmittedAndRecalledByItsTail() {
    Embedder windowed =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.length() > 80) {
              throw new IllegalArgumentException(
                  "sequence of "
                      + text.length()
                      + " tokens exceeds the model's context length of 80");
            }
            var vector = new float[32];
            for (var word : text.split("\\s+")) {
              if (!word.isEmpty()) {
                vector[Math.floorMod(word.hashCode(), 32)] += 1;
              }
            }
            return vector;
          }

          @Override
          public int dimension() {
            return 32;
          }
        };
    var mem = Memory.builder().embedder(windowed).clock(clock).build();
    var head =
        "alpha bravo charlie delta echo foxtrot golf hotel india juliet kilo lima mike november";
    var tail = "oscar papa quebec romeo sierra tango uniform victor whiskey xray yankee zulu omega";
    var decision =
        mem.remember(
            SELF,
            MemoryRecord.create(
                "long-1",
                JORDAN,
                "semantic",
                head + " " + tail + " " + head + " " + tail,
                Map.of("authority", "AGENT"),
                T0));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(mem.recall(SELF, JORDAN, "whiskey xray yankee zulu", 5))
        .extracting(MemoryRecord::id)
        .contains("long-1");
    assertThat(mem.longTexts().splitTexts()).isEqualTo(1);
    assertThat(mem.longTexts().policy()).isEqualTo("split-and-pool");
    mem.close();
  }

  @Test
  void oneRequiredArgumentStandsUpAWorkingSystem() {
    var decision =
        memory.remember(
            SELF,
            MemoryRecord.create(
                "m1",
                JORDAN,
                "semantic",
                "Jordan prefers email.",
                Map.of("authority", "AGENT"),
                T0));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);

    var recalled = memory.recall(SELF, JORDAN, "email preference", 3);
    assertThat(recalled).extracting(MemoryRecord::id).contains("m1");
  }

  @Test
  void theBuilderRefusesToStandUpWithoutAnEmbedder() {
    assertThatIllegalStateException().isThrownBy(() -> Memory.builder().build());
  }

  @Test
  void securityIsOnByDefaultNotOptIn() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan's note.", Map.of("authority", "AGENT"), T0));

    var stranger = Principal.user("mallory", "globex");
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.recall(stranger, JORDAN, "note", 3));
  }

  @Test
  void admissionDisciplineAppliesThroughTheFacade() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "AGENT"), T0));
    var duplicate =
        memory.remember(
            SELF,
            MemoryRecord.create(
                "m2",
                JORDAN,
                "semantic",
                "Jordan prefers email.",
                Map.of("authority", "AGENT"),
                T0));

    assertThat(duplicate).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  void aConversationFlowsToLongTermMemoryThroughOneObject() {
    var session = JORDAN.withSession("s-1");
    memory.append(
        SessionOwner.of(session),
        session,
        MemoryMessage.user("I moved to Lisbon.", clock.instant()));
    memory.append(
        SessionOwner.of(session),
        session,
        MemoryMessage.user("I prefer suggestions in reviews.", clock.instant()));

    var staged =
        memory.extract(
            session,
            (messages, now) ->
                messages.stream()
                    .map(message -> ExtractedMemory.semantic("User said: " + message.content()))
                    .toList());
    assertThat(staged).hasSize(2);

    var result = memory.promote(SELF, session);
    assertThat(result.admitted()).isEqualTo(2);

    assertThat(memory.recall(SELF, JORDAN, "reviews suggestions", 5))
        .extracting(MemoryRecord::content)
        .anyMatch(content -> content.contains("suggestions"));
  }

  @Test
  void byDefaultMaintenanceRetiresNoEpisodicMemory() {
    // E119: the reference episodic decay shipped off, so the default facade keeps the memory.
    memory.remember(
        SELF,
        MemoryRecord.create(
            "e1",
            JORDAN,
            "episodic",
            "Attended the launch.",
            Map.of("authority", "AGENT"),
            clock.instant()));

    clock.advance(Duration.ofDays(8));
    var stats = memory.maintain(JORDAN);

    assertThat(stats.forType("episodic").expiredByTtl()).isZero();
    assertThat(stats.forType("episodic").belowThreshold()).isZero();
    assertThat(memory.recall(SELF, JORDAN, "launch", 3))
        .extracting(MemoryRecord::id)
        .containsExactly("e1");
  }

  @Test
  void configuredLifecyclesRunThroughTheFacadeAndRetireByClaim() {
    var clock = new MutableClock(T0);
    try (var decaying =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .types(
                com.integrallis.memory.core.types.TypeRegistry.withBuiltIns().withReferenceDecay())
            .build()) {
      decaying.remember(
          SELF,
          MemoryRecord.create(
              "e1",
              JORDAN,
              "episodic",
              "Attended the launch.",
              Map.of("authority", "AGENT"),
              clock.instant()));

      clock.advance(Duration.ofDays(8));
      var stats = decaying.maintain(JORDAN);

      assertThat(stats.forType("episodic").expiredByTtl()).isEqualTo(1);
      assertThat(decaying.recall(SELF, JORDAN, "launch", 3)).isEmpty();
      // Retired, not gone: the record still exists with its history.
      assertThat(decaying.get(SELF, JORDAN, "e1")).isPresent();
    }
  }

  @Test
  void invalidationRetiresFromRecallButNeverDeletes() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "AGENT"), T0));

    // A memory the caller may not read answers as a missing one (#469 review): nothing retired.
    var stranger = Principal.user("mallory", "acme");
    assertThat(
            memory.invalidate(
                stranger,
                JORDAN,
                "m1",
                com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
        .isFalse();
    assertThat(memory.engine().get(JORDAN, "m1").orElseThrow().validity().isOpenValidity())
        .isTrue();

    assertThat(
            memory.invalidate(
                SELF,
                JORDAN,
                "m1",
                com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
        .isTrue();
    assertThat(memory.recall(SELF, JORDAN, "email preference", 3)).isEmpty();
    // Retired, not gone — bi-temporal history remains answerable.
    assertThat(memory.get(SELF, JORDAN, "m1")).isPresent();
  }

  @Test
  void theWorkingMemoryBoundaryIsObservable() {
    var appended = new java.util.ArrayList<String>();
    var promoted = new java.util.ArrayList<Integer>();
    var observed =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .sessionListener(
                new com.integrallis.memory.api.extraction.WorkingMemoryListener() {
                  @Override
                  public void messageAppended(
                      MemoryScope session, com.integrallis.memory.api.model.MemoryMessage message) {
                    appended.add(message.content());
                  }

                  @Override
                  public void sessionPromoted(
                      MemoryScope session,
                      com.integrallis.memory.api.model.PromotionResult result) {
                    promoted.add(result.admitted());
                  }
                })
            .build();
    try (observed) {
      var session = JORDAN.withSession("s-observed");
      observed.append(
          SessionOwner.of(session),
          session,
          MemoryMessage.user("I moved to Lisbon.", clock.instant()));
      observed.extract(
          session,
          (messages, now) ->
              messages.stream()
                  .map(m -> ExtractedMemory.semantic("User said: " + m.content()))
                  .toList());
      observed.promote(SELF, session);
    }

    assertThat(appended).containsExactly("I moved to Lisbon.");
    assertThat(promoted).containsExactly(1);
  }

  @Test
  void aPersistentMemorySurvivesRestartAndStillRecalls(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) {
    try (var durable =
        Memory.builder().embedder(EMBEDDER).clock(clock).persistentIn(directory).build()) {
      durable.remember(
          SELF,
          MemoryRecord.create(
              "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "AGENT"), T0));
      durable.append(
          SessionOwner.of(JORDAN.withSession("s-1")),
          JORDAN.withSession("s-1"),
          MemoryMessage.user("hello", T0));
    }

    try (var reopened =
        Memory.builder().embedder(EMBEDDER).clock(clock).persistentIn(directory).build()) {
      // Records come back from the log...
      assertThat(reopened.get(SELF, JORDAN, "m1")).isPresent();
      assertThat(reopened.session(JORDAN.withSession("s-1")))
          .hasValueSatisfying(session -> assertThat(session.messages()).hasSize(1));

      // ...but recall needs the vectors rebuilt, which is the difference between a store that
      // remembers and one that only holds. Without reindex this returns nothing.
      assertThat(reopened.recall(SELF, JORDAN, "email preference", 3)).isEmpty();
      assertThat(reopened.reindexAll()).isEqualTo(1);
      assertThat(reopened.recall(SELF, JORDAN, "email preference", 3))
          .extracting(MemoryRecord::id)
          .containsExactly("m1");
      // Reindexing twice must not duplicate work or entries.
      assertThat(reopened.reindexAll()).isZero();
    }
  }

  @Test
  void erasureIsTheOnlyWayContentActuallyLeaves() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "To be erased.", Map.of("authority", "AGENT"), T0));

    var certificate = memory.erase(SELF, JORDAN, "gdpr-req-1");

    assertThat(certificate.recordsErased()).isEqualTo(1);
    assertThat(memory.get(SELF, JORDAN, "m1")).isEmpty();
  }

  // --- content-hash preconditions (#24) ---------------------------------------

  @Test
  void aFacadeSupersedeWithAStaleHashThrowsTheTypedConflictNamingTheCurrentHash() {
    var original =
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "AGENT"), T0);
    memory.remember(SELF, original);

    assertThatExceptionOfType(com.integrallis.memory.api.admission.StaleWriteException.class)
        .isThrownBy(
            () ->
                memory.supersede(
                    SELF,
                    JORDAN,
                    "m1",
                    "stale",
                    MemoryRecord.create(
                        "m2",
                        JORDAN,
                        "semantic",
                        "Jordan prefers phone.",
                        Map.of("authority", "HUMAN"),
                        T0)))
        .satisfies(e -> assertThat(e.currentHash()).contains(original.contentHash()));

    var decision =
        memory.supersede(
            SELF,
            JORDAN,
            "m1",
            original.contentHash(),
            MemoryRecord.create(
                "m2",
                JORDAN,
                "semantic",
                "Jordan prefers phone.",
                Map.of("authority", "HUMAN"),
                T0));
    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  /**
   * #128: recall without touch is a pure read. The two calls return the same memories in the same
   * order; afterwards only the touched store has moved, and only in access count and last access.
   */
  @Test
  void recallWithoutTouchWritesNothingAndDiffersFromATouchingRecallOnlyInAccessTimes() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "HUMAN"), T0));
    var before = memory.get(SELF, JORDAN, "m1").orElseThrow();
    clock.advance(Duration.ofHours(1));

    var pure =
        memory.recall(
            SELF, JORDAN, "email", 3, com.integrallis.memory.api.query.MemoryFilter.any(), false);
    assertThat(memory.get(SELF, JORDAN, "m1").orElseThrow()).isEqualTo(before);

    var touching =
        memory.recall(
            SELF, JORDAN, "email", 3, com.integrallis.memory.api.query.MemoryFilter.any(), true);
    assertThat(touching).isEqualTo(pure);
    var after = memory.get(SELF, JORDAN, "m1").orElseThrow();
    assertThat(after.accessCount()).isEqualTo(before.accessCount() + 1);
    assertThat(after.lastAccessedAt()).isEqualTo(T0.plus(Duration.ofHours(1)));
    assertThat(after.withAccess(before.lastAccessedAt()))
        .usingRecursiveComparison()
        .ignoringFields("accessCount")
        .isEqualTo(before);
  }

  /** #128: every version of an edited memory, from any of its ids, oldest first. */
  @Test
  void versionsFollowSupersessionBothWaysFromAnyVersion() {
    memory.remember(
        SELF,
        MemoryRecord.create(
            "v1", JORDAN, "semantic", "The office is in Leeds.", Map.of("authority", "HUMAN"), T0));
    clock.advance(Duration.ofHours(1));
    memory.supersede(
        SELF,
        JORDAN,
        "v1",
        null,
        MemoryRecord.create(
            "v2",
            JORDAN,
            "semantic",
            "The office is in York.",
            Map.of("authority", "HUMAN"),
            clock.instant()));
    clock.advance(Duration.ofHours(1));
    memory.supersede(
        SELF,
        JORDAN,
        "v2",
        null,
        MemoryRecord.create(
            "v3",
            JORDAN,
            "semantic",
            "The office is in Hull.",
            Map.of("authority", "HUMAN"),
            clock.instant()));
    memory.remember(
        SELF,
        MemoryRecord.create(
            "other", JORDAN, "semantic", "Unrelated.", Map.of("authority", "HUMAN"), T0));

    for (var id : java.util.List.of("v1", "v2", "v3")) {
      assertThat(memory.versions(SELF, JORDAN, id))
          .as(id)
          .extracting(MemoryRecord::id)
          .containsExactly("v1", "v2", "v3");
    }
    assertThat(memory.versions(SELF, JORDAN, "missing")).isEmpty();
  }

  /** #128: the journal as the caller reads it; empty, not a guess, when there is none. */
  @Test
  void theJournalIsReportedAbsentWithoutOneAndReadAsTheCallerWithOne() {
    assertThat(memory.journal(SELF, JORDAN)).isEmpty();
    var lines =
        new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
    memory
        .engine()
        .admissionJournal(com.integrallis.memory.api.admission.AdmissionJournal.inMemory(lines));
    memory.remember(
        SELF,
        MemoryRecord.create(
            "m1", JORDAN, "semantic", "Jordan prefers email.", Map.of("authority", "HUMAN"), T0));
    assertThat(memory.journal(SELF, JORDAN).orElseThrow())
        .extracting(com.integrallis.memory.api.admission.AdmissionJournal.Entry::recordId)
        .contains("m1");
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.journal(Principal.user("mallory", "acme"), JORDAN));
  }
}
