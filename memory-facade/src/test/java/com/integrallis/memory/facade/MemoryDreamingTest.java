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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.DreamCadence;
import com.integrallis.memory.core.dreaming.DreamCadence.Cause;
import com.integrallis.memory.core.dreaming.DreamTriggers;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * #30 through the facade: each trigger is observed on the path a caller actually uses (append,
 * remember and promote, clearSession, the schedule's ticker), fires once per condition, and never
 * when its setting is off. A run proposes and applies nothing.
 */
class MemoryDreamingTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private final MovableClock clock = new MovableClock(T0);

  private Memory.Builder builder(DreamTriggers triggers) {
    return Memory.builder().embedder(EMBEDDER).clock(clock).dreaming(triggers);
  }

  private static MemoryRecord note(String id) {
    return MemoryRecord.create(
        id, JORDAN, "semantic", "Note number " + id + ".", Map.of("authority", "AGENT"), T0);
  }

  @Test
  void byDefaultNoTriggerIsOnAndNothingFires() {
    try (var memory = Memory.builder().embedder(EMBEDDER).clock(clock).build()) {
      assertThat(memory.dreaming().triggers()).isEqualTo(DreamTriggers.off());
      var session = JORDAN.withSession("s1");
      for (var i = 0; i < 30; i++) {
        memory.append(
            SessionOwner.of(session), session, MemoryMessage.user("turn " + i, clock.instant()));
        memory.remember(SELF, note("m" + i));
      }
      memory.clearSession(session);
      for (var cause : Cause.values()) {
        assertThat(memory.dreaming().fired(cause)).as(cause.name()).isZero();
      }
      assertThat(memory.dreaming().lastRun()).isEmpty();
    }
  }

  @Test
  void everyNTurnsCountsAppendsThroughTheFacadeAndTheSessionsTier() {
    try (var memory = builder(DreamTriggers.off().withEveryTurns(2)).build()) {
      var session = JORDAN.withSession("s1");
      memory.append(SessionOwner.of(session), session, MemoryMessage.user("one", clock.instant()));
      assertThat(memory.dreaming().fired(Cause.TURNS)).isZero();
      // Adapters append through the sessions tier; that is the same write path.
      memory
          .sessions()
          .append(
              session,
              MemoryMessage.assistant("two", clock.instant()),
              T0,
              com.integrallis.memory.api.provenance.Trust.REPORTED);
      assertThat(memory.dreaming().fired(Cause.TURNS)).isEqualTo(1);
      var proposal =
          memory
              .dreaming()
              .proposal(memory.dreaming().lastRun().orElseThrow().proposalId())
              .orElseThrow();
      assertThat(proposal.transcripts())
          .extracting(Transcript.Ref::sessionId)
          .containsExactly("s1");
      assertThat(proposal.transcripts().getFirst().messages()).isEqualTo(2);
      assertThat(proposal.stages()).containsExactly("identity");
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS)).isZero();
    }
  }

  @Test
  void everyMAdmissionsCountsRememberAndPromoteAndKeepsTheCallersGovernor() {
    var observed = new AtomicInteger();
    try (var memory =
        builder(DreamTriggers.off().withEveryAdmissions(3))
            .governor(decision -> observed.incrementAndGet())
            .build()) {
      memory.remember(SELF, note("a"));
      memory.remember(SELF, note("b"));
      // An exact duplicate stores nothing and is not an admitted memory.
      assertThat(memory.remember(SELF, note("b")))
          .isInstanceOf(AdmissionDecision.ExactDuplicate.class);
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS)).isZero();
      var session = JORDAN.withSession("s1");
      memory.append(
          SessionOwner.of(session),
          session,
          MemoryMessage.user("I moved to Lisbon.", clock.instant()));
      memory.extract(
          session,
          (messages, now) ->
              messages.stream()
                  .map(m -> ExtractedMemory.semantic("User said: " + m.content()))
                  .toList());
      memory.promote(SELF, session);
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS)).isEqualTo(1);
      assertThat(observed.get()).as("the caller's governor still sees every decision").isEqualTo(4);
    }
  }

  @Test
  void anAdmissionTriggeredRunSeesTheJournalLineOfTheAdmissionThatTriggeredIt() {
    try (var memory = builder(DreamTriggers.off().withEveryAdmissions(1)).build()) {
      memory
          .engine()
          .admissionJournal(
              com.integrallis.memory.api.admission.AdmissionJournal.inMemory(
                  java.util.Collections.synchronizedList(new ArrayList<>())));
      memory.remember(SELF, note("a"));
      var proposal =
          memory
              .dreaming()
              .proposal(memory.dreaming().lastRun().orElseThrow().proposalId())
              .orElseThrow();
      // The basis is the generation the admission completed, journal line included, so a
      // proposal made on the write is not stale before anything else has happened.
      var now = Generation.of(memory.engine(), JORDAN);
      assertThat(proposal.basis().journalEntries()).hasValue(1);
      assertThat(proposal.basis().hash()).isEqualTo(now.contentHash());
    }
  }

  @Test
  void concurrentRemembersFireExactlyOncePerMultiple() throws Exception {
    var threads = 8;
    var each = 40;
    var every = 5;
    try (var memory = builder(DreamTriggers.off().withEveryAdmissions(every)).build();
        var pool = Executors.newFixedThreadPool(threads)) {
      var start = new CountDownLatch(1);
      var futures = new ArrayList<Future<?>>();
      for (var t = 0; t < threads; t++) {
        var thread = t;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  for (var i = 0; i < each; i++) {
                    memory.remember(SELF, note(thread + "-" + i));
                  }
                  return null;
                }));
      }
      start.countDown();
      for (var future : futures) {
        future.get(120, TimeUnit.SECONDS);
      }
      assertThat(memory.engine().records(JORDAN)).hasSize(threads * each);
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS)).isEqualTo(threads * each / every);
      assertThat(memory.dreaming().runs()).isEqualTo(threads * each / every);
      assertThat(memory.dreaming().failures()).isZero();
    }
  }

  @Test
  void clearingALiveSessionFiresOnceAndTheRunReadsItsTranscript() {
    try (var memory = builder(DreamTriggers.off().withOnSessionEnd(true)).build()) {
      var session = JORDAN.withSession("s1");
      memory.append(
          SessionOwner.of(session), session, MemoryMessage.user("goodbye", clock.instant()));
      memory.clearSession(session);
      assertThat(memory.session(session)).isEmpty();
      assertThat(memory.dreaming().fired(Cause.SESSION_END)).isEqualTo(1);
      var proposal =
          memory
              .dreaming()
              .proposal(memory.dreaming().lastRun().orElseThrow().proposalId())
              .orElseThrow();
      assertThat(proposal.transcripts())
          .extracting(Transcript.Ref::sessionId)
          .containsExactly("s1");
      // A session that is already gone does not end again; one that never existed never ends.
      memory.clearSession(session);
      memory.clearSession(JORDAN.withSession("never"));
      assertThat(memory.dreaming().fired(Cause.SESSION_END)).isEqualTo(1);
    }
  }

  @Test
  void theScheduleIsDrivenByTheInjectedTickerAndClock() {
    var ticks = new ArrayList<Runnable>();
    var stopped = new AtomicInteger();
    DreamCadence.Ticker manual =
        (interval, tick) -> {
          ticks.add(tick);
          return stopped::incrementAndGet;
        };
    var memory =
        builder(DreamTriggers.off().withSchedule(Duration.ofHours(1))).dreamTicker(manual).build();
    try (memory) {
      memory.remember(SELF, note("a"));
      assertThat(ticks).hasSize(1);
      ticks.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isZero();
      clock.advance(Duration.ofHours(1));
      ticks.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isEqualTo(1);
      ticks.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isEqualTo(1);
    }
    assertThat(stopped.get()).as("closing the memory stops the schedule").isEqualTo(1);
  }

  @Test
  void aManualRunIsTheCallersOwnAndAppliesNothing() {
    try (var memory = builder(DreamTriggers.off()).build()) {
      memory.remember(SELF, note("a"));
      var before = Generation.of(memory.engine(), JORDAN).contentHash();
      var proposal = memory.dream(SELF, JORDAN);
      assertThat(proposal.isIdentity()).isTrue();
      assertThat(proposal.basis().hash()).isEqualTo(before);
      assertThat(Generation.of(memory.engine(), JORDAN).contentHash()).isEqualTo(before);
      assertThat(memory.proposal(SELF, JORDAN, proposal.id())).contains(proposal);
      assertThat(memory.dreaming().fired(Cause.MANUAL)).isEqualTo(1);
      // Someone who does not act for the segment can neither dream over it nor read its proposals.
      var stranger = Principal.user("riley", "acme");
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> memory.dream(stranger, JORDAN));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> memory.proposal(stranger, JORDAN, proposal.id()));
      // A proposal is found only under its own segment.
      assertThat(
              memory.proposal(
                  Principal.user("riley", "acme"), MemoryScope.of("acme", "riley"), proposal.id()))
          .isEmpty();
      assertThat(memory.dreaming().fired(Cause.MANUAL)).isEqualTo(1);
    }
  }

  @Test
  void aConfiguredDreamReplacesTheIdentity() {
    var stage =
        new com.integrallis.memory.core.dreaming.DreamStage() {
          @Override
          public String name() {
            return "custom";
          }

          @Override
          public List<com.integrallis.memory.core.dreaming.Change> propose(
              Generation generation, List<Transcript> transcripts) {
            return List.of();
          }
        };
    try (var memory =
        builder(DreamTriggers.off())
            .dream(com.integrallis.memory.core.dreaming.Dream.staged(clock, List.of(stage)))
            .build()) {
      assertThat(memory.dream(SELF, JORDAN).stages()).containsExactly("custom");
      assertThat(memory.dreaming().dreamDescription()).isEqualTo("configured");
    }
  }

  private static final class MovableClock extends Clock {
    private volatile Instant now;

    MovableClock(Instant now) {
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
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
