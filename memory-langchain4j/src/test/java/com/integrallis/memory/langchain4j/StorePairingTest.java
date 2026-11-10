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
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** #349: the pairing's bounds and its rule for whose question a saved turn is. */
class StorePairingTest {

  private static final MemoryScope S1 = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private final AtomicLong nanos = new AtomicLong();

  private static MemoryMessage turn(String text) {
    return MemoryMessage.user(text, T0);
  }

  /** The total bound holds across conversations; a small one is configured for the test. */
  @Test
  void theTotalBoundHoldsAcrossConversations() {
    var pairing = new StorePairing(16, 4, nanos::get);

    for (var i = 0; i < 10; i++) {
      pairing.expect(
          MemoryScope.of("acme", "jordan").withSession("s" + i), UUID.randomUUID(), "q" + i);
    }

    assertThat(pairing.outstanding()).isEqualTo(4);
    assertThat(pairing.forgotten()).isEqualTo(6);
  }

  /**
   * An invocation nothing has been heard of for a long time is forgotten before one recently
   * started or claimed, even when it is not the oldest; forgetting it is not counted as forgetting
   * a running one.
   */
  @Test
  void aStaleInvocationIsForgottenBeforeARecentOne() {
    var pairing = new StorePairing(2, 100, nanos::get);
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    pairing.expect(S1, a, "first");
    pairing.expect(S1, b, "second");

    nanos.addAndGet(Duration.ofMinutes(11).toNanos());
    pairing.claim(S1, turn("first"));
    pairing.expect(S1, UUID.randomUUID(), "third");

    assertThat(pairing.settle(b).known()).isFalse();
    assertThat(pairing.settle(a).claimed()).isTrue();
    assertThat(pairing.forgotten()).isZero();
  }

  /**
   * Two running invocations asking the identical question: the words are the same whichever owns a
   * turn, so turns go first in, first out, and neither is left unclaimed.
   */
  @Test
  void identicalQuestionsGetTheirTurnsFirstInFirstOut() {
    var pairing = new StorePairing(16, 100, nanos::get);
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    pairing.expect(S1, a, "continue");
    pairing.expect(S1, b, "continue");

    assertThat(pairing.claim(S1, turn("continue"))).isEqualTo(StorePairing.Claim.CLAIMED);
    assertThat(pairing.claim(S1, turn("continue"))).isEqualTo(StorePairing.Claim.CLAIMED);

    var settled = new ArrayList<Boolean>();
    settled.add(pairing.settle(a).claimed());
    settled.add(pairing.settle(b).claimed());
    assertThat(settled).containsExactly(true, true);
  }

  /** Two different questions that own a turn equally well: the turn is not guessed at. */
  @Test
  void aTurnTwoDifferentQuestionsCouldOwnEquallyIsGivenToNeither() {
    var pairing = new StorePairing(16, 100, nanos::get);
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    pairing.expect(S1, a, "ab");
    pairing.expect(S1, b, "cd");

    assertThat(pairing.claim(S1, turn("x ab cd"))).isEqualTo(StorePairing.Claim.AMBIGUOUS);

    var settled = new ArrayList<Boolean>();
    settled.add(pairing.settle(a).claimed());
    settled.add(pairing.settle(b).claimed());
    assertThat(settled).containsExactly(false, false);
  }

  /** The longest question the saved text begins with wins, at a line boundary. */
  @Test
  void theLongestQuestionTheTurnBeginsWithOwnsIt() {
    var pairing = new StorePairing(16, 100, nanos::get);
    var shortOne = UUID.randomUUID();
    var longOne = UUID.randomUUID();
    var mid = UUID.randomUUID();
    pairing.expect(S1, shortOne, "book");
    pairing.expect(S1, mid, "Shall we");
    pairing.expect(S1, longOne, "Shall we book it for Friday?");

    pairing.claim(
        S1,
        turn("Shall we book it for Friday?\n\nAnswer using the following information:\nFlights."));

    assertThat(pairing.settle(longOne).claimed()).isTrue();
    assertThat(pairing.settle(mid).claimed()).isFalse();
    assertThat(pairing.settle(shortOne).claimed()).isFalse();
  }
}
