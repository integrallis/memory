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
  @Test
  void issueIsBoundToTheCallerAndCurrentWindowAndExpires() {
    var windows = new ContextWindows(2, Duration.ofSeconds(30));
    var who = Principal.user("u", "t");
    var scope = MemoryScope.of("t", "u");
    var now = Instant.EPOCH;
    var first = windows.issue(who, scope, "first", Map.of("r", "hash"), now);
    assertThat(windows.expectedHash(who, scope, first.id(), "r", now)).contains("hash");
    assertThat(windows.expectedHash(Principal.agent("a", "t", "u"), scope, first.id(), "r", now))
        .isEmpty();
    assertThat(windows.expectedHash(who, scope, first.id(), "unissued", now)).isEmpty();
    var second = windows.issue(who, scope, "second", Map.of("s", "new"), now.plusSeconds(1));
    assertThat(windows.expectedHash(who, scope, first.id(), "r", now.plusSeconds(1))).isEmpty();
    assertThat(windows.expectedHash(who, scope, second.id(), "s", now.plusSeconds(31))).isEmpty();
  }

  @Test
  void totalWindowCountIsBoundedAndEvictionCannotAuthorizeAnOldToken() {
    var windows = new ContextWindows(1, Duration.ofSeconds(30));
    var now = Instant.EPOCH;
    var first = Principal.user("first", "t");
    var s1 = MemoryScope.of("t", "first");
    var token = windows.issue(first, s1, "first", Map.of("r", "h"), now);
    windows.issue(
        Principal.user("second", "t"),
        MemoryScope.of("t", "second"),
        "second",
        Map.of("r", "h"),
        now);
    assertThat(windows.expectedHash(first, s1, token.id(), "r", now)).isEmpty();
  }
}
