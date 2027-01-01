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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The switch and the count of secret redaction on write (#463): {@code
 * Memory.builder().secretRedaction(false)} stores text as written; on, the default, the secured
 * store counts each secret replaced in text actually written, once, so a framework sending the same
 * window again does not count its old turns twice.
 */
class SecretRedactionSwitchTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String KEY = SecretRedactionFacadeTest.AWS_KEY;

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static void remember(Memory memory, String id, String text) {
    memory.remember(
        SELF, MemoryRecord.create(id, JORDAN, "semantic", text, Map.of("authority", "HUMAN"), T0));
  }

  @Test
  void onByDefaultAndEachSecretWrittenIsCountedOnce() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      assertThat(memory.secured().secretRedaction()).isTrue();
      remember(memory, "m1", "keys " + KEY + " and " + SecretRedactionFacadeTest.GITHUB_TOKEN);
      assertThat(memory.secured().secretsRedacted()).isEqualTo(2);

      remember(memory, "m2", "Jordan prefers email.");
      assertThat(memory.secured().secretsRedacted()).isEqualTo(2);
    }
  }

  @Test
  void aTurnSentAgainInTheNextWindowIsMatchedNotCountedTwice() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var session = JORDAN.withSession("s-1");
      var now = Instant.now();
      var first = MemoryMessage.user("my key is " + KEY, now);
      memory
          .sessions()
          .replaceMessages(
              session,
              List.of(first),
              now,
              turns -> {},
              com.integrallis.memory.api.provenance.Trust.REPORTED,
              m -> java.util.Map.of());
      memory
          .sessions()
          .replaceMessages(
              session,
              List.of(first, MemoryMessage.assistant("noted", now.plusMillis(1))),
              now,
              turns -> {},
              com.integrallis.memory.api.provenance.Trust.REPORTED,
              m -> java.util.Map.of());

      assertThat(memory.session(SELF, session).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("my key is [REDACTED:aws-key]", "noted");
      assertThat(memory.secured().secretsRedacted()).isEqualTo(1);
    }
  }

  @Test
  void aTurnNamedByItsUnredactedWordsStillFindsItsStoredCopy() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var session = JORDAN.withSession("s-1");
      var turn = MemoryMessage.user("my key is " + KEY, T0);
      memory.append(SessionOwner.of(session), session, turn);

      assertThat(memory.sessions().markTurnFailed(session, turn, T0)).isTrue();
      assertThat(memory.secured().secretsRedacted()).isEqualTo(1);
    }
  }

  @Test
  void switchedOffTextIsStoredAsWrittenAndNothingIsCounted() {
    try (var memory = Memory.builder().embedder(EMBEDDER).secretRedaction(false).build()) {
      assertThat(memory.secured().secretRedaction()).isFalse();
      remember(memory, "m1", "key " + KEY);
      var session = JORDAN.withSession("s-1");
      memory.append(SessionOwner.of(session), session, MemoryMessage.user("key " + KEY, T0));

      assertThat(memory.get(SELF, JORDAN, "m1").orElseThrow().content()).isEqualTo("key " + KEY);
      assertThat(memory.session(SELF, session).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("key " + KEY);
      assertThat(memory.secured().secretsRedacted()).isZero();
    }
  }
}
