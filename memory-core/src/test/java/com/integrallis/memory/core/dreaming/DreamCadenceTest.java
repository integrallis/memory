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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.dreaming.DreamCadence.Cause;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #30: each dreaming trigger fires exactly once per condition, never while its setting is off, and
 * never twice for one condition however many threads meet it at once. Time is driven by a clock the
 * test moves and a ticker the test calls, so nothing here sleeps.
 */
class DreamCadenceTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope OTHER = MemoryScope.of("acme", "riley");
  private static final MemoryScope SESSION = SEGMENT.withSession("s1");
  private static final Instant T0 = Instant.parse("2026-05-01T00:00:00Z");

  private MemoryStore store;
  private MovableClock clock;
  private ManualTicker ticker;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    clock = new MovableClock(T0);
    ticker = new ManualTicker();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private DreamCadence cadence(DreamTriggers triggers) {
    return new DreamCadence(
        triggers,
        DreamCadence.defaultDream(clock),
        store,
        segment ->
            List.of(
                new Transcript(
                    "s1",
                    java.util.Optional.empty(),
                    List.of(MemoryMessage.user("hello", T0)),
                    java.util.Optional.empty())),
        clock,
        ticker);
  }

  private static MemoryRecord record(MemoryScope scope, String id, WriteAuthority authority) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        "note " + id,
        Map.of(WriteAuthority.KEY, authority.name()),
        T0);
  }

  private static AdmissionDecision admitted(MemoryScope scope, String id) {
    return new AdmissionDecision.Admitted(record(scope, id, WriteAuthority.AGENT));
  }

  // ------------------------------------------------------------------ off by default

  @Test
  void theDefaultTriggersAreAllOffAndNothingFires() {
    var triggers = DreamTriggers.off();
    assertThat(triggers.anyActive()).isFalse();
    assertThat(triggers.describe()).isEqualTo("none");
    try (var cadence = cadence(triggers)) {
      for (var i = 0; i < 100; i++) {
        cadence.turnAppended(SESSION);
        cadence.admitted(admitted(SEGMENT, "m" + i));
      }
      cadence.endSession(SESSION, () -> true, () -> {});
      clock.advance(Duration.ofDays(400));
      cadence.tick();
      for (var cause : Cause.values()) {
        assertThat(cadence.fired(cause)).as(cause.name()).isZero();
      }
      assertThat(cadence.runs()).isZero();
      assertThat(cadence.lastRun()).isEmpty();
      assertThat(ticker.scheduled).as("no schedule, no ticker").isEmpty();
    }
  }

  // ------------------------------------------------------------------ every N turns

  @Test
  void everyNTurnsFiresOnceAtEachMultipleOfNPerSegment() {
    try (var cadence = cadence(DreamTriggers.off().withEveryTurns(3))) {
      cadence.turnAppended(SESSION);
      cadence.turnAppended(SESSION);
      assertThat(cadence.fired(Cause.TURNS)).isZero();
      cadence.turnAppended(SESSION);
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(1);
      // Another session of the same segment counts toward the same segment.
      cadence.turnAppended(SEGMENT.withSession("s2"));
      cadence.turnAppended(SEGMENT.withSession("s2"));
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(1);
      cadence.turnAppended(SESSION);
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(2);
      // A different segment counts on its own.
      cadence.turnAppended(OTHER.withSession("x"));
      cadence.turnAppended(OTHER.withSession("x"));
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(2);
      cadence.turnAppended(OTHER.withSession("x"));
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(3);
      assertThat(cadence.runs()).isEqualTo(3);
      assertThat(cadence.lastRun().orElseThrow().segment()).isEqualTo(OTHER);
      assertThat(cadence.lastRun().orElseThrow().cause()).isEqualTo(Cause.TURNS);
      // Only this trigger moved.
      assertThat(cadence.fired(Cause.ADMISSIONS)).isZero();
      assertThat(cadence.fired(Cause.SESSION_END)).isZero();
      assertThat(cadence.fired(Cause.SCHEDULE)).isZero();
      assertThat(cadence.fired(Cause.MANUAL)).isZero();
    }
  }

  // ------------------------------------------------------------------ every M admissions

  @Test
  void everyMAdmissionsCountsOnlyRecordsThatWereWritten() {
    try (var cadence = cadence(DreamTriggers.off().withEveryAdmissions(2))) {
      var candidate = record(SEGMENT, "dup", WriteAuthority.AGENT);
      // Nothing new was stored by these two, so they are not admitted memories.
      cadence.admitted(new AdmissionDecision.ExactDuplicate(candidate, "m0"));
      cadence.admitted(new AdmissionDecision.Refused(candidate, "policy"));
      assertThat(cadence.fired(Cause.ADMISSIONS)).isZero();
      // A dream's own output must not schedule the next dream.
      cadence.admitted(
          new AdmissionDecision.Admitted(record(SEGMENT, "c1", WriteAuthority.CONSOLIDATION)));
      cadence.admitted(
          new AdmissionDecision.Admitted(record(SEGMENT, "c2", WriteAuthority.CONSOLIDATION)));
      assertThat(cadence.fired(Cause.ADMISSIONS)).isZero();
      // Every decision that wrote the candidate counts.
      cadence.admitted(admitted(SEGMENT, "m1"));
      assertThat(cadence.fired(Cause.ADMISSIONS)).isZero();
      cadence.admitted(
          new AdmissionDecision.NearDuplicate(
              record(SEGMENT, "m2", WriteAuthority.AGENT), "m1", .9));
      assertThat(cadence.fired(Cause.ADMISSIONS)).isEqualTo(1);
      cadence.admitted(
          new AdmissionDecision.Contradicts(record(SEGMENT, "m3", WriteAuthority.AGENT), "m1"));
      cadence.admitted(
          new AdmissionDecision.SupersessionDenied(
              record(SEGMENT, "m4", WriteAuthority.AGENT), "m1", WriteAuthority.AGENT));
      assertThat(cadence.fired(Cause.ADMISSIONS)).isEqualTo(2);
      assertThat(cadence.fired(Cause.TURNS)).isZero();
    }
  }

  @Test
  void concurrentAdmissionsNeverDoubleFireOrLoseACount() throws Exception {
    var threads = 8;
    var each = 250;
    var every = 10;
    try (var cadence = cadence(DreamTriggers.off().withEveryAdmissions(every));
        var pool = Executors.newFixedThreadPool(threads)) {
      var start = new CountDownLatch(1);
      var ids = new AtomicInteger();
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (var t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  for (var i = 0; i < each; i++) {
                    cadence.admitted(admitted(SEGMENT, "m" + ids.incrementAndGet()));
                  }
                  return null;
                }));
      }
      start.countDown();
      for (var future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
      assertThat(cadence.fired(Cause.ADMISSIONS)).isEqualTo(threads * each / every);
      assertThat(cadence.runs()).isEqualTo(threads * each / every);
      assertThat(cadence.failures()).isZero();
    }
  }

  @Test
  void concurrentTurnsNeverDoubleFire() throws Exception {
    var threads = 6;
    var each = 100;
    var every = 7;
    try (var cadence = cadence(DreamTriggers.off().withEveryTurns(every));
        var pool = Executors.newFixedThreadPool(threads)) {
      var start = new CountDownLatch(1);
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (var t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  for (var i = 0; i < each; i++) {
                    cadence.turnAppended(SESSION);
                  }
                  return null;
                }));
      }
      start.countDown();
      for (var future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(threads * each / every);
    }
  }

  // ------------------------------------------------------------------ on session end

  @Test
  void sessionEndFiresOnceForALiveSessionAndRunsBeforeItIsDiscarded() {
    var live = new java.util.concurrent.atomic.AtomicBoolean(true);
    var transcriptsSeen = new ArrayList<List<Transcript>>();
    var cadence =
        new DreamCadence(
            DreamTriggers.off().withOnSessionEnd(true),
            DreamCadence.defaultDream(clock),
            store,
            segment -> {
              // What a run reads: the ending session must still be there to be read.
              var seen =
                  live.get()
                      ? List.of(
                          new Transcript(
                              "s1",
                              java.util.Optional.empty(),
                              List.of(MemoryMessage.user("bye", T0)),
                              java.util.Optional.empty()))
                      : List.<Transcript>of();
              transcriptsSeen.add(seen);
              return seen;
            },
            clock,
            ticker);
    try (cadence) {
      cadence.endSession(SESSION, live::get, () -> live.set(false));
      assertThat(cadence.fired(Cause.SESSION_END)).isEqualTo(1);
      assertThat(live.get()).as("the session was ended").isFalse();
      assertThat(transcriptsSeen).hasSize(1);
      assertThat(transcriptsSeen.getFirst())
          .extracting(Transcript::sessionId)
          .containsExactly("s1");
      var proposal = cadence.proposal(cadence.lastRun().orElseThrow().proposalId()).orElseThrow();
      assertThat(proposal.transcripts())
          .extracting(Transcript.Ref::sessionId)
          .containsExactly("s1");
      // Ending a session that is already gone is not a session end.
      cadence.endSession(SESSION, live::get, () -> live.set(false));
      assertThat(cadence.fired(Cause.SESSION_END)).isEqualTo(1);
    }
  }

  @Test
  void concurrentEndsOfOneSessionFireOnce() throws Exception {
    var live = new java.util.concurrent.atomic.AtomicBoolean(true);
    var threads = 8;
    try (var cadence = cadence(DreamTriggers.off().withOnSessionEnd(true));
        var pool = Executors.newFixedThreadPool(threads)) {
      var start = new CountDownLatch(1);
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (var t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  cadence.endSession(SESSION, live::get, () -> live.set(false));
                  return null;
                }));
      }
      start.countDown();
      for (var future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
      assertThat(cadence.fired(Cause.SESSION_END)).isEqualTo(1);
      assertThat(live.get()).isFalse();
    }
  }

  @Test
  void aConcurrentEndWaitsForTheClaimantsRunBeforeDiscardingTheSession() throws Exception {
    // The losing call must not discard the session while the claimant is still deciding whether
    // it is live: that ended the session unrun, and the session-end trigger silently did nothing.
    var live = new java.util.concurrent.atomic.AtomicBoolean(true);
    var claimed = new CountDownLatch(1);
    var secondCalled = new CountDownLatch(1);
    try (var cadence = cadence(DreamTriggers.off().withOnSessionEnd(true));
        var pool = Executors.newFixedThreadPool(2)) {
      var claimant =
          pool.submit(
              () -> {
                cadence.endSession(
                    SESSION,
                    () -> {
                      claimed.countDown();
                      try {
                        secondCalled.await(10, TimeUnit.SECONDS);
                        // Give a non-waiting second call ample time to discard the session.
                        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                        while (live.get() && System.nanoTime() < deadline) {
                          Thread.onSpinWait();
                        }
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return live.get();
                    },
                    () -> live.set(false));
                return null;
              });
      var second =
          pool.submit(
              () -> {
                claimed.await(10, TimeUnit.SECONDS);
                secondCalled.countDown();
                cadence.endSession(SESSION, live::get, () -> live.set(false));
                return null;
              });
      claimant.get(60, TimeUnit.SECONDS);
      second.get(60, TimeUnit.SECONDS);

      assertThat(cadence.fired(Cause.SESSION_END)).isEqualTo(1);
      assertThat(live.get()).isFalse();
    }
  }

  @Test
  void sessionEndOffStillEndsTheSession() {
    var live = new java.util.concurrent.atomic.AtomicBoolean(true);
    try (var cadence = cadence(DreamTriggers.off())) {
      cadence.endSession(SESSION, live::get, () -> live.set(false));
      assertThat(live.get()).isFalse();
      assertThat(cadence.fired(Cause.SESSION_END)).isZero();
    }
  }

  // ------------------------------------------------------------------ on a schedule

  @Test
  void theScheduleFiresOncePerElapsedPeriodPerSegmentDrivenByTheClock() {
    store.remember(record(SEGMENT, "a", WriteAuthority.AGENT), new float[] {1, 0, 0});
    store.remember(record(OTHER, "b", WriteAuthority.AGENT), new float[] {0, 1, 0});
    try (var cadence = cadence(DreamTriggers.off().withSchedule(Duration.ofHours(24)))) {
      assertThat(ticker.scheduled).hasSize(1);
      assertThat(ticker.interval).isEqualTo(Duration.ofSeconds(1));
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).as("nothing is due at start").isZero();
      clock.advance(Duration.ofHours(23).plusMinutes(59));
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).isZero();
      clock.advance(Duration.ofMinutes(1));
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).as("one run per segment").isEqualTo(2);
      // The same period is not fired again however often the ticker polls.
      ticker.tick();
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).isEqualTo(2);
      // Missed periods are not replayed: a clock that jumps three days fires once.
      clock.advance(Duration.ofDays(3));
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).isEqualTo(4);
      ticker.tick();
      assertThat(cadence.fired(Cause.SCHEDULE)).isEqualTo(4);
      assertThat(cadence.fired(Cause.TURNS)).isZero();
    }
    assertThat(ticker.closed).as("closing the cadence stops its ticker").isTrue();
  }

  @Test
  void concurrentTicksFireAPeriodOnce() throws Exception {
    store.remember(record(SEGMENT, "a", WriteAuthority.AGENT), new float[] {1, 0, 0});
    var threads = 8;
    try (var cadence = cadence(DreamTriggers.off().withSchedule(Duration.ofMinutes(5)));
        var pool = Executors.newFixedThreadPool(threads)) {
      clock.advance(Duration.ofMinutes(5));
      var start = new CountDownLatch(1);
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (var t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  cadence.tick();
                  return null;
                }));
      }
      start.countDown();
      for (var future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
      assertThat(cadence.fired(Cause.SCHEDULE)).isEqualTo(1);
    }
  }

  @Test
  void aShortPeriodPollsAtThePeriod() {
    try (var cadence = cadence(DreamTriggers.off().withSchedule(Duration.ofMillis(200)))) {
      assertThat(cadence.triggers().schedule()).contains(Duration.ofMillis(200));
      assertThat(ticker.interval).isEqualTo(Duration.ofMillis(200));
    }
  }

  // ------------------------------------------------------------------ manual

  @Test
  void aManualRunProducesARetrievableIdentityProposalAndAppliesNothing() {
    store.remember(record(SEGMENT, "a", WriteAuthority.AGENT), new float[] {1, 0, 0});
    var before = Generation.of(store, SEGMENT).contentHash();
    try (var cadence = cadence(DreamTriggers.off())) {
      var proposal = cadence.runNow(SEGMENT.withSession("ignored"));
      assertThat(cadence.fired(Cause.MANUAL)).isEqualTo(1);
      assertThat(proposal.isIdentity()).isTrue();
      assertThat(proposal.stages()).containsExactly("identity");
      assertThat(proposal.basis().hash()).isEqualTo(before);
      assertThat(proposal.scope()).isEqualTo(SEGMENT);
      assertThat(cadence.proposal(proposal.id())).contains(proposal);
      assertThat(cadence.proposal("no-such-id")).isEmpty();
      var last = cadence.lastRun().orElseThrow();
      assertThat(last.proposalId()).isEqualTo(proposal.id());
      assertThat(last.cause()).isEqualTo(Cause.MANUAL);
      assertThat(Generation.of(store, SEGMENT).contentHash())
          .as("a run proposes; it never applies")
          .isEqualTo(before);
    }
  }

  @Test
  void aConfiguredDreamIsTheOneThatRuns() {
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "counting";
          }

          @Override
          public List<Change> propose(Generation generation, List<Transcript> transcripts) {
            return List.of();
          }
        };
    try (var cadence =
        new DreamCadence(
            DreamTriggers.off(),
            Dream.staged(clock, List.of(stage)),
            store,
            segment -> List.of(),
            clock,
            ticker)) {
      assertThat(cadence.runNow(SEGMENT).stages()).containsExactly("counting");
    }
  }

  /** #317: the epochs kept beside the proposals are evicted with them, so both stay bounded. */
  @Test
  void proposalEpochsAreBoundedLikeTheProposals() {
    try (var cadence =
        new DreamCadence(
            DreamTriggers.off(),
            DreamCadence.defaultDream(clock),
            store,
            s -> List.of(),
            clock,
            ticker)) {
      for (var i = 0; i < DreamCadence.RETAINED + 20; i++) {
        clock.advance(Duration.ofSeconds(1));
        cadence.runNow(SEGMENT);
      }
      assertThat(cadence.proposalsDropped()).as("distinct proposals were made").isPositive();
      assertThat(cadence.epochsHeld()).isLessThanOrEqualTo(DreamCadence.RETAINED);
    }
  }

  // ------------------------------------------------------------------ failure containment

  @Test
  void aFailingDreamIsCountedAndNeverReachesTheCallerOfATrigger() {
    Dream broken =
        (scope, generation, transcripts) -> {
          throw new IllegalStateException("stage 'x' refused: boom");
        };
    try (var cadence =
        new DreamCadence(
            DreamTriggers.off().withEveryTurns(1),
            broken,
            store,
            segment -> List.of(),
            clock,
            ticker)) {
      cadence.turnAppended(SESSION);
      assertThat(cadence.fired(Cause.TURNS)).isEqualTo(1);
      assertThat(cadence.runs()).isZero();
      assertThat(cadence.failures()).isEqualTo(1);
      assertThat(cadence.lastFailure()).hasValueSatisfying(f -> assertThat(f).contains("boom"));
      assertThat(cadence.lastRun()).isEmpty();
      // A manual run is the caller's own request and reports its failure to it.
      assertThatThrownBy(() -> cadence.runNow(SEGMENT)).hasMessageContaining("boom");
      assertThat(cadence.failures()).isEqualTo(2);
    }
  }

  // ------------------------------------------------------------------ settings

  @Test
  void settingsAreValidatedAndDescribed() {
    assertThatThrownBy(() -> DreamTriggers.off().withEveryTurns(-1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DreamTriggers.off().withEveryAdmissions(-1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DreamTriggers.off().withSchedule(Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DreamTriggers.parse(0, 0, false, "daily"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ISO-8601");
    assertThat(DreamTriggers.parse(0, 0, false, "")).isEqualTo(DreamTriggers.off());
    assertThat(DreamTriggers.parse(0, 0, false, "off")).isEqualTo(DreamTriggers.off());
    var all = DreamTriggers.parse(5, 50, true, "PT24H");
    assertThat(all.active())
        .containsExactly(
            "every-turns=5", "every-admissions=50", "on-session-end", "schedule=PT24H");
    assertThat(all.describe())
        .isEqualTo("every-turns=5 every-admissions=50 on-session-end schedule=PT24H");
  }

  // ------------------------------------------------------------------ test doubles

  /** A ticker that runs only when the test says so. */
  private static final class ManualTicker implements DreamCadence.Ticker {
    final List<Runnable> scheduled = new ArrayList<>();
    Duration interval;
    boolean closed;

    @Override
    public AutoCloseable every(Duration interval, Runnable tick) {
      this.interval = interval;
      scheduled.add(tick);
      return () -> closed = true;
    }

    void tick() {
      scheduled.forEach(Runnable::run);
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
