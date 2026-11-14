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

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * #393 archival: forgets (invalidates) old L0 observations that have neither been accessed nor are
 * protected by higher-tier membership.
 *
 * <p>An observation is eligible for archival when:
 *
 * <ul>
 *   <li>It carries no {@code tier=L1} or {@code tier=L2} marker (raw L0 only).
 *   <li>Its access count is zero.
 *   <li>Its last access (or creation, when none) exceeds the configured age threshold.
 * </ul>
 *
 * <p>L1 summaries and L2 abstractions are <em>never</em> archived by this stage: they are protected
 * tiers that amortise the cost of keeping condensed knowledge.
 */
public final class ArchivalForgettingStage implements DreamStage {

  private final Clock clock;
  private final Duration ageThreshold;

  ArchivalForgettingStage(Clock clock, Duration ageThreshold) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.ageThreshold = Objects.requireNonNull(ageThreshold, "ageThreshold");
    if (ageThreshold.isNegative() || ageThreshold.isZero()) {
      throw new IllegalArgumentException("ageThreshold must be positive: " + ageThreshold);
    }
  }

  @Override
  public String name() {
    return "archival-forgetting";
  }

  @Override
  public List<Change> propose(Generation generation, List<Transcript> transcripts) {
    var changes = new ArrayList<Change>();
    var now = clock.instant();
    for (var record : generation.records()) {
      if (!record.validity().isCurrentRecord()) {
        continue;
      }
      if (!isL0(record)) {
        continue; // protected: summaries and abstractions are never forgotten
      }
      if (record.accessCount() > 0) {
        continue; // accessed memories survive
      }
      var age = Duration.between(record.lastAccessedAt(), now);
      if (age.compareTo(ageThreshold) >= 0) {
        var input = new Citation.RecordInput(record.id(), record.contentHash());
        changes.add(
            Change.invalidate(
                record.id(),
                Deliberation.of(
                    name(),
                    List.of(input),
                    "unaccessed L0 observation aged "
                        + age.toHours()
                        + "h >= threshold "
                        + ageThreshold.toHours()
                        + "h")));
      }
    }
    return List.copyOf(changes);
  }

  private static boolean isL0(MemoryRecord record) {
    var tier = record.metadata().get(SessionSummarizerStage.TIER_KEY);
    return tier == null
        || (!tier.equals(SessionSummarizerStage.TIER_L1)
            && !tier.equals(CrossSessionAbstractorStage.TIER_L2));
  }
}
