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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.DecisionLog;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #614 item 3: a decision whose only evidence is hidden from its reader reaches that reader with
 * the hidden id left out (#493), and the log must not then tell the reader the decision "cites no
 * evidence", which is false. The problem it reports reads the same whether the decision cites
 * nothing or cites only what the reader may not read, so it tells nothing about hidden records
 * either (#469 review).
 */
class HiddenEvidenceDecisionProblemTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

  @Test
  void hiddenEvidenceIsNotReportedAsNoEvidence() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var dana = Principal.user("dana", "acme");
      memory.remember(
          dana,
          MemoryRecord.create(
              "pager",
              SCOPE,
              "semantic",
              "Page the on-call at 415-555-0192.",
              Map.of("authority", "HUMAN"),
              T0));
      memory.remember(
          dana,
          MemoryRecord.create(
              "decide",
              SCOPE,
              AgentTypes.DECISION,
              "Escalate outages by phone.",
              Map.of(
                  "authority",
                  "HUMAN",
                  Derivation.DERIVED_FROM_KEY,
                  "pager",
                  DecisionLog.RATIONALE_KEY,
                  "the pager is the fastest route"),
              T0));
      memory.remember(
          dana,
          MemoryRecord.create(
              "tabs",
              SCOPE,
              AgentTypes.DECISION,
              "Use tabs.",
              Map.of("authority", "HUMAN", DecisionLog.RATIONALE_KEY, "house style"),
              T0));

      // A service at the default clearance acting for dana may not read the pager record.
      var service = Principal.service("svc", "acme", "dana");
      assertThat(memory.get(service, SCOPE, "pager")).isEmpty();
      var log = memory.decisionLog(service, SCOPE, T0.plusSeconds(1));
      assertThat(log.decision("decide")).isPresent();

      var hidden = reasonFor(log, "decide");
      var none = reasonFor(log, "tabs");
      // Not the flat "cites no evidence (derivedFrom is empty)" it said before: the decision does
      // cite evidence, and the reader is told only that none of it is readable to it.
      assertThat(hidden)
          .doesNotContain("cites no evidence (")
          .contains("cites no evidence its reader may read");
      // The same words for both, apart from the decision's key: nothing to tell them apart by.
      assertThat(hidden.replace("decide", "KEY")).isEqualTo(none.replace("tabs", "KEY"));
    }
  }

  private static String reasonFor(DecisionLog log, String recordId) {
    return log.problems().stream()
        .filter(p -> p.recordId().equals(recordId))
        .map(AgentTypes.Problem::reason)
        .findFirst()
        .orElseThrow();
  }
}
