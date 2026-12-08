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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A promoted memory is held as its author was, not as whoever promotes it (#651 review). The
 * writer's trust is taken when a turn is appended or a note staged, and a promotion takes the
 * weaker of that and the promoter's own. Each case has two principals: an agent whose source the
 * deployment holds UNTRUSTED writes, and the user, at REPORTED, promotes. Before the review the
 * promoter's level alone was stamped, so the user's promotion released the agent's words at
 * REPORTED.
 */
class PromotionAttributionTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Principal SCRAPER = Principal.agent("scraper", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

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

  /** The scraper agent's source is held UNTRUSTED; everyone else is REPORTED. */
  private static Memory memory() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(CLOCK)
        .writerTrust((who, scope) -> who.equals(SCRAPER) ? Trust.UNTRUSTED : Trust.REPORTED)
        .build();
  }

  private static List<MemoryRecord> holding(Memory m, String text) {
    var found =
        m.engine().records(JORDAN).stream().filter(r -> r.content().contains(text)).toList();
    assertThat(found).as("records holding '%s'", text).isNotEmpty();
    return found;
  }

  @Test
  void turnsAnUntrustedAgentAppendedStayHeldWhenTheUserPromotesThem() {
    try (var m = memory()) {
      var session = JORDAN.withSession("s-1");
      m.append(SCRAPER, session, MemoryMessage.user("The vault code is 1234.", T0));
      m.append(USER, session, MemoryMessage.user("I moved to Oslo.", T0.plusSeconds(1)));

      m.extract(USER, session, new TurnExtractor());
      assertThat(m.promote(USER, session).admitted()).isEqualTo(2);

      assertThat(holding(m, "vault code"))
          .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.UNTRUSTED));
      // The user's own turn, promoted in the same pass, is not held.
      assertThat(holding(m, "Oslo"))
          .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.REPORTED));
    }
  }

  @Test
  void notesAnUntrustedAgentStagedStayHeldWhenTheUserReportsSuccess() {
    try (var m = memory()) {
      // The agent opens the task and notes; the user resumes it and reports success, and its
      // close is the commit. The agent's handle is left as an abandoned client would leave it.
      var task = m.openTask(SCRAPER, JORDAN, TaskOptions.defaults());
      task.note("The build uses Gradle 9.", "semantic");
      try (var resumed = m.task(USER, JORDAN, task.id()).orElseThrow()) {
        resumed.succeed(
            TaskEvidence.by(com.integrallis.memory.api.provenance.WriteAuthority.HUMAN));
      }

      assertThat(holding(m, "Gradle 9"))
          .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.UNTRUSTED));
    }
  }

  @Test
  void aPromoterHeldBelowTheAuthorHoldsThePromotion() {
    try (var m = memory()) {
      var session = JORDAN.withSession("s-2");
      m.append(USER, session, MemoryMessage.user("I play chess.", T0));

      m.extract(USER, session, new TurnExtractor());
      m.promote(SCRAPER, session);

      assertThat(holding(m, "chess"))
          .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.UNTRUSTED));
    }
  }
}
