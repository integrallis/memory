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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Working memory: the session-scoped area where a conversation lives before anything is promoted.
 *
 * <p>It holds the message transcript, a rolling summary slot, arbitrary session data, and a staging
 * area of candidate long-term memories. It is bound to a session by construction — working memory
 * without a session identifier has nothing to be working on.
 */
class WorkingMemoryTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @Test
  void requiresASession() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> WorkingMemory.create(MemoryScope.of("acme", "jordan"), T0));
  }

  @Test
  void startsEmptyWithStatedDefaults() {
    var memory = WorkingMemory.create(SESSION, T0);

    assertThat(memory.messages()).isEmpty();
    assertThat(memory.staged()).isEmpty();
    assertThat(memory.summary()).isEmpty();
    assertThat(memory.data()).isEmpty();
    assertThat(memory.maxTokens()).isEqualTo(8000);
    assertThat(memory.ttl()).isEqualTo(Duration.ofHours(1));
  }

  @Test
  void messagesAppendInOrderAndAreUnpersistedUntilMarked() {
    var memory =
        WorkingMemory.create(SESSION, T0)
            .append(MemoryMessage.user("What is our refund policy?", T0))
            .append(MemoryMessage.assistant("Thirty days from purchase.", T0.plusSeconds(1)));

    assertThat(memory.messages()).hasSize(2);
    assertThat(memory.messages().getFirst().role()).isEqualTo(MemoryMessage.Role.USER);
    assertThat(memory.unpersistedMessages()).hasSize(2);
  }

  @Test
  void stagingRefusesARecordFromAnotherSegment() {
    var foreign =
        MemoryRecord.create(
            "m1", MemoryScope.of("globex", "kim"), MemoryType.SEMANTIC, "x", Map.of(), T0);

    assertThatIllegalArgumentException()
        .isThrownBy(() -> WorkingMemory.create(SESSION, T0).stage(foreign));
  }

  @Test
  void expiryIsMeasuredFromLastActivityNotCreation() {
    var memory = WorkingMemory.create(SESSION, T0);

    assertThat(memory.isExpiredAt(T0.plus(Duration.ofMinutes(59)))).isFalse();
    assertThat(memory.isExpiredAt(T0.plus(Duration.ofMinutes(61)))).isTrue();

    var touched = memory.touched(T0.plus(Duration.ofMinutes(59)));
    assertThat(touched.isExpiredAt(T0.plus(Duration.ofMinutes(61)))).isFalse();
  }

  @Test
  void summarizationIsSignalledWhenTheTranscriptOutgrowsItsBudget() {
    var small = WorkingMemory.create(SESSION, T0);
    assertThat(small.needsSummarization()).isFalse();

    var big = small;
    for (var i = 0; i < 400; i++) {
      big = big.append(MemoryMessage.user("a fairly long message ".repeat(5) + i, T0));
    }
    // The estimate is a heuristic; the test asserts the signal, not the arithmetic.
    assertThat(big.tokenEstimate()).isGreaterThan(big.maxTokens());
    assertThat(big.needsSummarization()).isTrue();
  }
}
