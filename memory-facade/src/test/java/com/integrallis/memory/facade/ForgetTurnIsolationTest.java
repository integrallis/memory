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
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #512 review: forgetting a session turn never reaches a memory of another agent's, even when the
 * session id and the turn's time are the same, and never names one the caller cannot read.
 */
class ForgetTurnIsolationTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  @Test
  void anAgentsForgetNeverRetiresOrNamesAnotherAgentsPrivateFact() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var plannerSession = JORDAN.withAgent("planner").withSession("s1");
      memory.append(
          PLANNER, plannerSession, MemoryMessage.user("Planner secret: launch code 4471.", T0));
      memory.extract(PLANNER, plannerSession, new TurnExtractor());
      memory.promote(PLANNER, plannerSession);
      var fact =
          memory.engine().records(JORDAN).stream()
              .filter(r -> r.content().contains("4471"))
              .findFirst()
              .orElseThrow();
      memory.clearSession(PLANNER, plannerSession);

      var coderSession = JORDAN.withAgent("coder").withSession("s1");
      memory.append(CODER, coderSession, MemoryMessage.user("Coder: unrelated words.", T0));
      var coderTurn = memory.session(CODER, coderSession).orElseThrow().messages().get(0).turnId();

      var result = memory.forgetTurn(CODER, coderSession, coderTurn);

      assertThat(result.retired()).doesNotContain(fact.id());
      assertThat(result.flagged()).doesNotContain(fact.id());
      assertThat(result.untouched()).doesNotContain(fact.id());
      assertThat(memory.engine().get(JORDAN, fact.id()).orElseThrow().validity().isValidAt(T1))
          .isTrue();
    }
  }

  /**
   * A session no agent owns is writable by every agent of the user, but a fact the planner promoted
   * from it stays the planner's: the coder forgetting the turn neither retires nor names it.
   */
  @Test
  void aSharedSessionsForgetDoesNotReachAnotherAgentsPrivateFact() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var shared = JORDAN.withSession("s2");
      memory.append(
          Principal.user("jordan", "acme"), shared, MemoryMessage.user("Kickoff notes.", T0));
      var plannerSession = JORDAN.withAgent("planner").withSession("s2");
      memory.append(
          PLANNER, plannerSession, MemoryMessage.user("Planner secret: launch code 4471.", T1));
      memory.extract(PLANNER, plannerSession, new TurnExtractor());
      memory.promote(PLANNER, plannerSession);
      var fact =
          memory.engine().records(JORDAN).stream()
              .filter(r -> r.content().contains("4471"))
              .findFirst()
              .orElseThrow();
      var turn =
          memory
              .session(CODER, JORDAN.withAgent("coder").withSession("s2"))
              .orElseThrow()
              .messages()
              .stream()
              .filter(m -> m.content().contains("4471"))
              .findFirst()
              .orElseThrow()
              .turnId();

      var result = memory.forgetTurn(CODER, JORDAN.withAgent("coder").withSession("s2"), turn);

      assertThat(result.found()).isTrue();
      assertThat(result.retired()).doesNotContain(fact.id());
      assertThat(result.flagged()).doesNotContain(fact.id());
      assertThat(result.untouched()).doesNotContain(fact.id());
      assertThat(memory.engine().get(JORDAN, fact.id()).orElseThrow().validity().isValidAt(T1))
          .isTrue();
    }
  }

  /**
   * The answer names only what the caller may read: the usual cascade retires the planner's private
   * note derived from the forgotten fact, and the coder who asked is not told its id.
   */
  @Test
  void theAnswerNamesNothingTheCallerCannotRead() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var user = Principal.user("jordan", "acme");
      var shared = JORDAN.withSession("s3");
      memory.append(user, shared, MemoryMessage.user("The release is on Friday.", T0));
      memory.extract(user, shared, new TurnExtractor());
      memory.promote(user, shared);
      var fact =
          memory.engine().records(JORDAN).stream()
              .filter(r -> r.content().contains("Friday"))
              .findFirst()
              .orElseThrow();
      memory.remember(
          PLANNER,
          com.integrallis.memory.api.model.MemoryRecord.create(
              "planner-note",
              JORDAN.withAgent("planner"),
              "semantic",
              "Planner: ship the release Friday morning.",
              java.util.Map.of(
                  "authority",
                  "AGENT",
                  com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                  fact.id()),
              T0));
      var coderSession = JORDAN.withAgent("coder").withSession("s3");
      var turn = memory.session(CODER, coderSession).orElseThrow().messages().get(0).turnId();

      var result = memory.forgetTurn(CODER, coderSession, turn);

      assertThat(result.retired()).containsExactly(fact.id());
      assertThat(memory.engine().get(JORDAN, "planner-note").orElseThrow().validity().isValidAt(T1))
          .isFalse();
      assertThat(result.downstreamRetired()).doesNotContain("planner-note");
      assertThat(result.downstreamFlagged()).doesNotContain("planner-note");
    }
  }

  /**
   * Owner decision 2026-12-05 ("also caller's own"): in a session the user opened, an agent that
   * forgets a turn reaches the facts it promoted itself from that turn, and never another agent's.
   * The caller's agent is the principal's, whatever agent the scope names.
   */
  @Test
  void anAgentForgettingInAUserOpenedSessionReachesItsOwnFactAndNoOtherAgents() {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var shared = JORDAN.withSession("s4");
      memory.append(Principal.user("jordan", "acme"), shared, MemoryMessage.user("Kickoff.", T0));
      var coderSession = JORDAN.withAgent("coder").withSession("s4");
      var plannerSession = JORDAN.withAgent("planner").withSession("s4");
      memory.append(CODER, coderSession, MemoryMessage.user("Coder note: the build is green.", T0));
      memory.extract(CODER, coderSession, new TurnExtractor());
      memory.promote(CODER, coderSession);
      memory.append(
          PLANNER, plannerSession, MemoryMessage.user("Planner note: launch on Tuesday.", T1));
      memory.extract(PLANNER, plannerSession, new TurnExtractor());
      memory.promote(PLANNER, plannerSession);
      var coderFact = factContaining(memory, "build is green");
      var plannerFact = factContaining(memory, "launch on Tuesday");
      var turns = memory.session(PLANNER, plannerSession).orElseThrow().messages();
      var coderTurn = turnContaining(turns, "build is green");
      var plannerTurn = turnContaining(turns, "launch on Tuesday");

      var spoofed = memory.forgetTurn(PLANNER, coderSession, coderTurn);
      var own = memory.forgetTurn(PLANNER, plannerSession, plannerTurn);

      assertThat(spoofed.retired()).isEmpty();
      assertThat(spoofed.flagged()).isEmpty();
      assertThat(spoofed.untouched()).isEmpty();
      assertThat(memory.engine().get(JORDAN, coderFact).orElseThrow().validity().isValidAt(T1))
          .isTrue();
      assertThat(own.retired()).containsExactly(plannerFact);
    }
  }

  private static String factContaining(Memory memory, String text) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.content().contains(text))
        .findFirst()
        .orElseThrow()
        .id();
  }

  private static String turnContaining(List<MemoryMessage> turns, String text) {
    return turns.stream()
        .filter(m -> m.content().contains(text))
        .findFirst()
        .orElseThrow()
        .turnId();
  }
}
