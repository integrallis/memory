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

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * When a dreaming job runs without being asked (#30): every N conversation turns, every M admitted
 * memories, when a session ends, and on a fixed period. Each one is a setting and every one is off
 * by default.
 *
 * <p><b>Why there is no default cadence.</b> The cadences other systems ship are concrete (every
 * few turns, every few dozen memories, daily). They were read in those systems' code and papers,
 * not measured here. Picking one would make it the number every later result silently depended on.
 * The cadence sweep is #31; until it measures one, the triggers are settings a benchmark sweeps and
 * a deployment chooses.
 *
 * @param everyTurns run after every this many turns appended to a segment's sessions; 0 is off
 * @param everyAdmissions run after every this many memories admitted to a segment; 0 is off
 * @param onSessionEnd run when a live session is ended, before it is discarded
 * @param schedule run every segment once per this period; empty is off
 */
public record DreamTriggers(
    int everyTurns, int everyAdmissions, boolean onSessionEnd, Optional<Duration> schedule) {

  public DreamTriggers {
    if (everyTurns < 0) {
      throw new IllegalArgumentException("every-turns must be 0 (off) or positive: " + everyTurns);
    }
    if (everyAdmissions < 0) {
      throw new IllegalArgumentException(
          "every-admissions must be 0 (off) or positive: " + everyAdmissions);
    }
    Objects.requireNonNull(schedule, "schedule");
    schedule.ifPresent(
        period -> {
          if (period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("schedule must be a positive period: " + period);
          }
        });
  }

  /** Every trigger off: the default, and the configuration every measurement so far ran under. */
  public static DreamTriggers off() {
    return new DreamTriggers(0, 0, false, Optional.empty());
  }

  /**
   * The triggers as the server's properties spell them.
   *
   * @param schedule an ISO-8601 duration such as {@code PT24H}; blank or {@code off} is off
   * @throws IllegalArgumentException when a value is out of range or the schedule is not a duration
   */
  public static DreamTriggers parse(
      int everyTurns, int everyAdmissions, boolean onSessionEnd, String schedule) {
    Optional<Duration> period = Optional.empty();
    if (schedule != null && !schedule.isBlank() && !"off".equalsIgnoreCase(schedule.strip())) {
      try {
        period = Optional.of(Duration.parse(schedule.strip()));
      } catch (DateTimeParseException e) {
        throw new IllegalArgumentException(
            "dreaming schedule must be an ISO-8601 duration such as PT24H, or off: " + schedule, e);
      }
    }
    return new DreamTriggers(everyTurns, everyAdmissions, onSessionEnd, period);
  }

  /** These triggers with every-N-turns set; 0 turns it off. */
  public DreamTriggers withEveryTurns(int turns) {
    return new DreamTriggers(turns, everyAdmissions, onSessionEnd, schedule);
  }

  /** These triggers with every-M-admissions set; 0 turns it off. */
  public DreamTriggers withEveryAdmissions(int admissions) {
    return new DreamTriggers(everyTurns, admissions, onSessionEnd, schedule);
  }

  /** These triggers with the session-end trigger on or off. */
  public DreamTriggers withOnSessionEnd(boolean enabled) {
    return new DreamTriggers(everyTurns, everyAdmissions, enabled, schedule);
  }

  /** These triggers with a schedule of one run per segment per {@code period}. */
  public DreamTriggers withSchedule(Duration period) {
    return new DreamTriggers(
        everyTurns,
        everyAdmissions,
        onSessionEnd,
        Optional.of(Objects.requireNonNull(period, "period")));
  }

  /** Whether any trigger is on. */
  public boolean anyActive() {
    return !active().isEmpty();
  }

  /** The triggers that are on, each as {@code name} or {@code name=value}, in a fixed order. */
  public List<String> active() {
    var on = new ArrayList<String>();
    if (everyTurns > 0) {
      on.add("every-turns=" + everyTurns);
    }
    if (everyAdmissions > 0) {
      on.add("every-admissions=" + everyAdmissions);
    }
    if (onSessionEnd) {
      on.add("on-session-end");
    }
    schedule.ifPresent(period -> on.add("schedule=" + period));
    return List.copyOf(on);
  }

  /** The active triggers on one line, or {@code none}. */
  public String describe() {
    var on = active();
    return on.isEmpty() ? "none" : String.join(" ", on);
  }
}
