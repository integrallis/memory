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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.DreamCadence;
import com.integrallis.memory.core.dreaming.DreamCadence.Cause;
import com.integrallis.memory.core.dreaming.DreamTriggers;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #230: dreaming's schedule and its every-N counters across a restart of a persisted memory. Each
 * test uses a movable clock and a ticker it drives itself, so a restart is a close and a reopen on
 * the same directory with time moved between them.
 */
class MemoryDreamingRestartTest {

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

  @TempDir Path dir;

  private Memory open(DreamTriggers triggers, List<Runnable> ticks) {
    DreamCadence.Ticker manual =
        (interval, tick) -> {
          ticks.add(tick);
          return () -> {};
        };
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .persistentIn(dir)
            .dreaming(triggers)
            .dreamTicker(manual)
            .build();
    memory.reindexAll();
    return memory;
  }

  private static MemoryRecord note(String id) {
    return MemoryRecord.create(
        id, JORDAN, "semantic", "Note number " + id + ".", Map.of("authority", "AGENT"), T0);
  }

  @Test
  void aScheduleWhosePeriodSpansARestartStillFires() {
    var triggers = DreamTriggers.off().withSchedule(Duration.ofHours(1));
    try (var memory = open(triggers, new ArrayList<>())) {
      memory.remember(SELF, note("a"));
      clock.advance(Duration.ofMinutes(50));
    }

    var ticks = new ArrayList<Runnable>();
    try (var memory = open(triggers, ticks)) {
      clock.advance(Duration.ofMinutes(20));
      ticks.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE))
          .as("an hour has passed since the schedule started, across the restart")
          .isEqualTo(1);
    }
  }

  @Test
  void aScheduleThatFiredBeforeARestartIsNotDueAgainUntilItsNextPeriod() {
    var triggers = DreamTriggers.off().withSchedule(Duration.ofHours(1));
    var ticks = new ArrayList<Runnable>();
    try (var memory = open(triggers, ticks)) {
      memory.remember(SELF, note("a"));
      clock.advance(Duration.ofMinutes(61));
      ticks.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isEqualTo(1);
    }

    var again = new ArrayList<Runnable>();
    try (var memory = open(triggers, again)) {
      assertThat(memory.dreaming().nextDue()).contains(T0.plus(Duration.ofHours(2)));
      clock.advance(Duration.ofMinutes(50));
      again.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isZero();
      clock.advance(Duration.ofMinutes(10));
      again.getFirst().run();
      assertThat(memory.dreaming().fired(Cause.SCHEDULE)).isEqualTo(1);
    }
  }

  @Test
  void aNextDueKeptByALongerPeriodIsBroughtForwardToTheCurrentOne() {
    try (var memory =
        open(DreamTriggers.off().withSchedule(Duration.ofHours(24)), new ArrayList<>())) {
      assertThat(memory.dreaming().nextDue()).contains(T0.plus(Duration.ofHours(24)));
    }
    try (var memory =
        open(DreamTriggers.off().withSchedule(Duration.ofHours(1)), new ArrayList<>())) {
      assertThat(memory.dreaming().nextDue()).contains(T0.plus(Duration.ofHours(1)));
    }
  }

  /**
   * The every-N counters count per process (owner decision on #230): a restart starts each count
   * again, which delays the next run by at most N-1 events. {@code docs/dreaming.md} says so, and
   * {@code /config} labels the counters as since start.
   */
  @Test
  void everyMAdmissionsCountsPerProcessSoARestartStartsTheCountAgain() {
    var triggers = DreamTriggers.off().withEveryAdmissions(3);
    try (var memory = open(triggers, new ArrayList<>())) {
      memory.remember(SELF, note("a"));
      memory.remember(SELF, note("b"));
    }

    try (var memory = open(triggers, new ArrayList<>())) {
      memory.remember(SELF, note("c"));
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS))
          .as("the first admission after the restart is the first this process counts")
          .isZero();
      memory.remember(SELF, note("d"));
      memory.remember(SELF, note("e"));
      assertThat(memory.dreaming().fired(Cause.ADMISSIONS))
          .as("the third admission this process counted")
          .isEqualTo(1);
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
