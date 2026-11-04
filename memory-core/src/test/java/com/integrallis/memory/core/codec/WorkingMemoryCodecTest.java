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
package com.integrallis.memory.core.codec;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** A session's TTL survives the codec at the precision it was given (class 2, scale and unit). */
class WorkingMemoryCodecTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");

  private static WorkingMemory withTtl(Duration ttl) {
    return new WorkingMemory(
        SESSION, List.of(), Optional.empty(), List.of(), Map.of(), 8000, ttl, T0, T0);
  }

  @Test
  void aFractionalTtlRoundTripsExactly() {
    var ttl = Duration.ofMillis(1500);

    assertThat(WorkingMemoryCodec.decode(WorkingMemoryCodec.encode(withTtl(ttl))).ttl())
        .isEqualTo(ttl);
  }

  @Test
  void aSubSecondTtlDoesNotDecodeAsZero() {
    // PT0.5S came back as PT0S, which the document store then refuses as a non-positive TTL.
    var ttl = Duration.ofMillis(500);

    assertThat(WorkingMemoryCodec.decode(WorkingMemoryCodec.encode(withTtl(ttl))).ttl())
        .isEqualTo(ttl);
  }

  @Test
  void aSessionWrittenInWholeSecondsStillDecodes() {
    // Logs written before the fix carry the TTL as a count of seconds.
    // Built as such a log line: whatever the encoder writes for the TTL field is replaced by the
    // legacy "4:3600".
    var encoded = WorkingMemoryCodec.encode(withTtl(Duration.ofHours(1)));
    var legacy = encoded.replace(" 4:PT1H ", " 4:3600 ");
    if (legacy.equals(encoded)) {
      assertThat(encoded).contains(" 4:3600 ");
    }

    assertThat(WorkingMemoryCodec.decode(legacy).ttl()).isEqualTo(Duration.ofHours(1));
  }
}
