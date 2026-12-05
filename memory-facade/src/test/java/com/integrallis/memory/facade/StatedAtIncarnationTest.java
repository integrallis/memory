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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.core.dreaming.Change;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #527: dreaming dates a promoted fact at its source turn ({@code DreamStages.statedAt}), matched
 * by session id and turn id. A session id used again is a new incarnation whose turns can carry the
 * ids an earlier incarnation's turns had; the fact must be dated only at a turn of its own
 * incarnation ({@code wm.sourceSession}), never at a later incarnation's turn with the same id.
 */
class StatedAtIncarnationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope S1 = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);
  private static final String X = "Jordan runs on Sundays.";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  @Test
  void aFactIsNotDatedAtALaterIncarnationsTurnWithTheSameId() {
    try (var m =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(CLOCK)
            .dreamStages(List.of("stale-invalidation"))
            .build()) {
      // Incarnation A: the fact is said at T0+100s and promoted (recorded a day later).
      var saidAt = T0.plusSeconds(100);
      m.append(SELF, S1, MemoryMessage.user("I run every Sunday morning.", saidAt));
      m.extract(SELF, S1, (messages, now) -> List.of(ExtractedMemory.semantic(X)));
      m.promote(SELF, S1);
      var fact =
          m.engine().records(JORDAN).stream()
              .filter(r -> r.content().equals(X))
              .findFirst()
              .orElseThrow();
      var turn = fact.metadata().get(WorkingMemorySessions.SOURCE_TURNS);
      assertThat(turn).isEqualTo(saidAt.toString());
      assertThat(fact.metadata()).containsKey(WorkingMemorySessions.SOURCE_SESSION);

      // Incarnation B of the same session id: a turn at T0 under the same id, then, at T0+50s,
      // before the fact was ever said, a turn retracting its text.
      m.clearSession(SELF, S1);
      m.append(SELF, S1, MemoryMessage.user("Hello.", T0).withId(turn));
      m.append(SELF, S1, MemoryMessage.user("No, " + X, T0.plusSeconds(50)));

      var proposal = m.dream(SELF, JORDAN);

      assertThat(proposal.changes())
          .as(
              "the fact said at %s is dated at incarnation B's turn %s (at %s), and a retraction"
                  + " made before it was said reaches it",
              saidAt, turn, T0)
          .noneMatch(c -> c.operation() == Change.Operation.INVALIDATE);
    }
  }
}
