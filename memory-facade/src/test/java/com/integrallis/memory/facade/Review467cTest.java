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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Fourth adversarial pass on #467 (head 5de2fb8c). */
class Review467cTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = T0.plusSeconds(3600);
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400 * 30), ZoneOffset.UTC);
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

  /**
   * TaskScope.note(MemoryRecord) keeps the caller's metadata and its success is promoted by
   * WorkingMemorySessions.promote through the engine, which keeps a declared authority and never
   * runs SecuredMemoryStore's caller-provenance check. A task note therefore lands with authority
   * CONSOLIDATION and dreaming.patternOf: engine provenance claimed from a caller surface (E1).
   */
  @Test
  void aTaskNoteCannotClaimEngineProvenance() {
    try (var m =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(CLOCK)
            .dreamStages(List.of("pattern-notes"))
            .build()) {
      m.remember(
          SELF,
          MemoryRecord.create(
              "src", JORDAN, "semantic", X, Map.of("authority", "AGENT", "topics", "sport"), T0));
      var forged = new HashMap<String, String>();
      forged.put(WriteAuthority.KEY, "CONSOLIDATION");
      forged.put(DreamStages.PATTERN_OF_KEY, "src");
      forged.put("derivedFrom", "s1");
      try (var task = m.openTask(SELF, JORDAN, TaskOptions.defaults())) {
        task.note(
            MemoryRecord.create(
                "mine", JORDAN, "semantic", "My own words about Sundays.", forged, T0));
        task.succeed();
      } catch (RuntimeException refused) {
        return; // refused at the surface: the defect is absent
      }
      var stored =
          m.engine().records(JORDAN).stream()
              .filter(r -> r.content().equals("My own words about Sundays."))
              .toList();
      assertThat(stored)
          .as("a task note stored with engine provenance")
          .noneMatch(
              r ->
                  "CONSOLIDATION".equals(r.metadata().get(WriteAuthority.KEY))
                      || r.metadata().containsKey(DreamStages.PATTERN_OF_KEY));
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user(X, T1));
      m.append(
          SessionOwner.of(JORDAN.withSession("s2")),
          JORDAN.withSession("s2"),
          MemoryMessage.user("Again, " + X, T1));
      var p = m.dream(SELF, JORDAN);
      if (!p.changes().isEmpty()) {
        m.acceptProposal(SELF, JORDAN, p.id());
      }
      assertThat(stored)
          .allMatch(r -> m.engine().get(JORDAN, r.id()).orElseThrow().validity().isOpenValidity());
    }
  }

  /**
   * Point 4: the built-in stages with the typed decision gate on, with and without PII redaction.
   * Acceptance must take the proposal whole, use the answers asked before the lock (no under-lock
   * fallback), and a re-run must be idle.
   */
  @ParameterizedTest(name = "redact={0}")
  @ValueSource(booleans = {false, true})
  void builtInStagesAcceptWithTheGateOn(boolean redact) {
    var builder = Memory.builder().embedder(EMBEDDER).clock(CLOCK).dreamStages(DreamStages.NAMES);
    if (redact) {
      builder = builder.piiHandling(com.integrallis.memory.security.PiiHandling.REDACT);
    }
    try (var m = builder.build()) {
      m.engine()
          .typedDecisionGate(
              (c, i) ->
                  new com.integrallis.memory.api.admission.TypedDecisionGate.Result(
                      com.integrallis.memory.api.admission.TypedDecisionGate.Decision.CONTRADICTS,
                      0.95),
              0.7,
              0.8);
      var claim = Map.of("authority", "AGENT", "subject", "jordan", "predicate", "runs-on");
      m.remember(SELF, MemoryRecord.create("src", JORDAN, "semantic", X, claim, T0));
      m.remember(
          SELF,
          MemoryRecord.create(
              "d1",
              JORDAN,
              "semantic",
              "Mail bob@example.com on Fridays.",
              Map.of("authority", "AGENT", "topics", "a"),
              T0));
      m.remember(
          SELF,
          MemoryRecord.create(
              "d2",
              JORDAN,
              "semantic",
              "Mail bob@example.com on Fridays.",
              Map.of("authority", "AGENT", "topics", "b"),
              T0.plusSeconds(1)));
      m.append(
          SessionOwner.of(JORDAN.withSession("s1")),
          JORDAN.withSession("s1"),
          MemoryMessage.user(X, T1));
      m.append(
          SessionOwner.of(JORDAN.withSession("s2")),
          JORDAN.withSession("s2"),
          MemoryMessage.user("Again, " + X, T1));
      var p = m.dream(SELF, JORDAN);
      assertThat(p.changes()).isNotEmpty();
      m.acceptProposal(SELF, JORDAN, p.id());
      assertThat(m.engine().gateUnderLockFallbacks()).as("under-lock fallbacks").isZero();
      assertThat(m.engine().get(JORDAN, "src").orElseThrow().validity().isOpenValidity())
          .as("source after its note was admitted with the gate saying CONTRADICTS")
          .isTrue();
      assertThat(m.dream(SELF, JORDAN).changes()).as("re-run").isEmpty();
    }
  }
}
