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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextWindowsTest {
  private static ContextWindows.Version version(String hash) {
    return new ContextWindows.Version(
        hash,
        com.integrallis.memory.api.temporal.TemporalValidity.startingAt(
            Instant.EPOCH, Instant.EPOCH),
        true);
  }

  @Test
  void versionChangesWithLifecycleButNotTouchBookkeeping() {
    var now = Instant.EPOCH;
    var source =
        com.integrallis.memory.api.model.MemoryRecord.create(
            "r", MemoryScope.of("t", "u"), "semantic", "source", Map.of(), now);
    var issued = ContextWindows.Version.of(source, now);
    assertThat(ContextWindows.Version.of(source.withAccess(now.plusSeconds(1)), now.plusSeconds(1)))
        .isEqualTo(issued);
    var retired = source.invalidate(now.plusSeconds(10));
    assertThat(ContextWindows.Version.of(retired, now)).isNotEqualTo(issued);
    var scheduled = ContextWindows.Version.of(retired, now);
    assertThat(ContextWindows.Version.of(retired, now.plusSeconds(10))).isNotEqualTo(scheduled);
    assertThat(ContextWindows.Version.of(source.supersede(now.plusSeconds(10)), now))
        .isNotEqualTo(issued);
  }

  @Test
  void issueIsBoundToTheCallerAndCurrentWindowAndExpires() {
    var windows = new ContextWindows(2, Duration.ofSeconds(30));
    var who = Principal.user("u", "t");
    var scope = MemoryScope.of("t", "u");
    var now = Instant.EPOCH;
    var first = windows.issue(who, scope, "first", Map.of("r", version("hash")), now);
    assertThat(windows.expectedVersion(who, scope, first.id(), "r", now)).contains(version("hash"));
    assertThat(windows.expectedVersion(Principal.agent("a", "t", "u"), scope, first.id(), "r", now))
        .isEmpty();
    assertThat(windows.expectedVersion(who, scope, first.id(), "unissued", now)).isEmpty();
    var second =
        windows.issue(who, scope, "second", Map.of("s", version("new")), now.plusSeconds(1));
    assertThat(windows.expectedVersion(who, scope, first.id(), "r", now.plusSeconds(1))).isEmpty();
    assertThat(windows.expectedVersion(who, scope, second.id(), "s", now.plusSeconds(31)))
        .isEmpty();
  }

  @Test
  void totalWindowCountIsBoundedAndEvictionCannotAuthorizeAnOldToken() {
    var windows = new ContextWindows(1, Duration.ofSeconds(30));
    var now = Instant.EPOCH;
    var first = Principal.user("first", "t");
    var s1 = MemoryScope.of("t", "first");
    var token = windows.issue(first, s1, "first", Map.of("r", version("h")), now);
    windows.issue(
        Principal.user("second", "t"),
        MemoryScope.of("t", "second"),
        "second",
        Map.of("r", version("h")),
        now);
    assertThat(windows.expectedVersion(first, s1, token.id(), "r", now)).isEmpty();
  }
}
