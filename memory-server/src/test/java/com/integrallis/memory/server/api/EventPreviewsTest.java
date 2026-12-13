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
package com.integrallis.memory.server.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.EventPreview;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EventPreviewsTest {
  private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
  private static final EventPreviews.Owner OWNER = new EventPreviews.Owner("acme", "deploy");
  private static final EventPreview PLAN =
      new EventPreview(
          new InvalidationEvent(
              "ci",
              "payments",
              "release",
              InvalidationReason.SUPERSEDED,
              NOW,
              NOW,
              WriteAuthority.HOOK,
              "r8"),
          Map.of(
              MemoryScope.of("acme", "team"),
              new EventPreview.Partition(List.of("release"), "state", 0)));

  @Test
  void onlyTheOwnerCanConsumeAPlanAndOnlyOnce() {
    var previews = new EventPreviews(Clock.fixed(NOW, ZoneOffset.UTC));
    var id = previews.retain(OWNER, null, PLAN);
    assertThatThrownBy(() -> previews.take(id, new EventPreviews.Owner("other", "deploy")))
        .isInstanceOf(EventPreviews.Unavailable.class);
    assertThatThrownBy(() -> previews.take(id, new EventPreviews.Owner("acme", "someone-else")))
        .isInstanceOf(EventPreviews.Unavailable.class);
    assertThat(previews.take(id, OWNER).plan()).isEqualTo(PLAN);
    assertThatThrownBy(() -> previews.take(id, OWNER))
        .isInstanceOf(EventPreviews.Unavailable.class);
  }

  @Test
  void perOwnerAndGlobalLimitsAreEnforcedWithoutEvictingOtherPlans() {
    var previews = new EventPreviews(Clock.fixed(NOW, ZoneOffset.UTC));
    var first = previews.retain(OWNER, null, PLAN);
    for (int i = 1; i < EventPreviews.MAX_PER_OWNER; i++) previews.retain(OWNER, null, PLAN);
    assertThatThrownBy(() -> previews.retain(OWNER, null, PLAN))
        .isInstanceOf(EventPreviews.CapacityExceeded.class);
    previews.take(first, OWNER);
    previews.retain(OWNER, null, PLAN);
    for (int i = EventPreviews.MAX_PER_OWNER; i < EventPreviews.MAX_TOTAL; i++) {
      previews.retain(new EventPreviews.Owner("acme", "other-" + i), null, PLAN);
    }
    assertThatThrownBy(
            () -> previews.retain(new EventPreviews.Owner("acme", "overflow"), null, PLAN))
        .isInstanceOf(EventPreviews.CapacityExceeded.class);
  }

  @Test
  void expiryFreesCapacityAndAnExpiredPlanCannotBeApplied() {
    var at = new AtomicReference<>(NOW);
    var clock =
        new Clock() {
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
          }

          public Instant instant() {
            return at.get();
          }
        };
    var previews = new EventPreviews(clock);
    var id = previews.retain(OWNER, null, PLAN);
    for (int i = 1; i < EventPreviews.MAX_PER_OWNER; i++) previews.retain(OWNER, null, PLAN);
    at.set(NOW.plus(EventPreviews.TTL));
    assertThatThrownBy(() -> previews.take(id, OWNER))
        .isInstanceOf(EventPreviews.Unavailable.class);
    var fresh = previews.retain(OWNER, null, PLAN);
    assertThat(previews.take(fresh, OWNER).plan()).isEqualTo(PLAN);
  }
}
