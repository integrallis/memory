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
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnClaimExtractor;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A claim two sessions state names the other session's turn in engine-only metadata (#72 review
 * D1): a caller who may read the claim, here through a grant, is never shown that session's id or
 * incarnation.
 */
class SessionClaimDisclosureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal READER = Principal.agent("reader", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String CLAIM = "Jordan works at Initech.";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final FactExtractor FACTS =
      text ->
          text.contains("Initech")
              ? List.of(FactExtractor.Fact.single("jordan", "employer", "Initech", CLAIM))
              : List.of();

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  @AfterEach
  void close() {
    memory.close();
  }

  private void stateIn(String sessionId, String text, Instant at) {
    var session = JORDAN.withAgent("planner").withSession(sessionId);
    memory.append(PLANNER, session, MemoryMessage.user(text, at));
    memory.extract(PLANNER, session, new TurnClaimExtractor(FACTS, List.of()));
    memory.promote(PLANNER, session);
  }

  @Test
  void aGrantHolderReadingTheClaimIsNotShownTheOtherSessionsId() {
    memory
        .secured()
        .isolation(
            new IsolationPolicy(
                false, false, true, List.of(new AgentGrant("reader", "planner", 5))));
    stateIn("first-session", CLAIM, T0);
    stateIn("second-session-secret", "Again: " + CLAIM, T0.plusSeconds(5));

    var stored =
        memory.engine().records(JORDAN).stream()
            .filter(r -> r.metadata().containsKey("predicate"))
            .toList();
    assertThat(stored).hasSize(1);
    assertThat(stored.getFirst().metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS))
        .as("the engine records the second session's turn")
        .isNotBlank();

    var shown = memory.get(READER, JORDAN, stored.getFirst().id()).orElseThrow();
    assertThat(shown.metadata()).doesNotContainKey(WorkingMemorySessions.SOURCE_TURN_REFS);
    var incarnation =
        memory
            .sessions()
            .get(JORDAN.withAgent("planner").withSession("second-session-secret"), T0)
            .orElseThrow()
            .data()
            .get(WorkingMemorySessions.INCARNATION_KEY);
    var encoded =
        java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                "second-session-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(shown.metadata().values())
        .noneMatch(value -> value.contains("second-session-secret"))
        .noneMatch(value -> value.contains(encoded))
        .noneMatch(value -> value.contains(incarnation));
    assertThat(
            com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                shown.metadata().get(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY)))
        .as("derivedFrom names only the first session's turn")
        .hasSize(1);
  }
}
