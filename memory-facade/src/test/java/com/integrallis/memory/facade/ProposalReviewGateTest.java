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

import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.security.PiiHandling;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;

/**
 * Accepting a dreaming proposal with the typed decision gate on (#456, #475 review F1, F2): every
 * record the proposal writes is classified before the write lock, on the record admission will
 * store (here redacted by the PII policy), and a SUPERSEDE is never classified against the version
 * it closes. Each answer is the one the admission uses: nothing falls back to the rule.
 */
class ProposalReviewGateTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static MemoryRecord claim(
      String id, String predicate, String text, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(extra);
    metadata.put(WriteAuthority.KEY, "AGENT");
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", predicate);
    return MemoryRecord.create(id, JORDAN, "semantic", text, metadata, T0);
  }

  private static Deliberation because(Generation g, String id) {
    return Deliberation.of(
        "gate-fixture",
        List.of(new Citation.RecordInput(id, g.record(id).orElseThrow().contentHash())),
        "fixture");
  }

  @Test
  void acceptingAProposalUsesTheAnswersAskedBeforeTheLock() {
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "gate-fixture";
          }

          @Override
          public List<Change> propose(Generation g, List<Transcript> transcripts) {
            return List.of(
                Change.add(
                    claim("n1", "lead", "Bob (bob@example.com) leads project alpha.", Map.of()),
                    because(g, "d1")),
                Change.supersede(
                    "t1",
                    claim("r1", "owner", "Erin owns project alpha.", Map.of()),
                    because(g, "t1")));
          }
        };
    var clock = Clock.fixed(T1, ZoneOffset.UTC);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .piiHandling(PiiHandling.REDACT)
            .dream(Dream.staged(clock, List.of(stage)))
            .build()) {
      memory.remember(SELF, claim("d1", "lead", "Dana leads project alpha.", Map.of()));
      memory.remember(
          SELF,
          claim(
              "t1",
              "owner",
              "Alice owns project alpha.",
              Map.of(Trust.TRUST_KEY, "AUTHORITATIVE")));
      memory.remember(
          SELF,
          claim("o1", "owner", "Carol owns project alpha.", Map.of(Trust.TRUST_KEY, "UNTRUSTED")));
      var asked = new ConcurrentLinkedQueue<String>();
      memory
          .engine()
          .typedDecisionGate(
              (c, i) -> {
                asked.add(i.id());
                return new TypedDecisionGate.Result(TypedDecisionGate.Decision.CONTRADICTS, 0.95);
              },
              0.7,
              0.8);
      var proposal = memory.dream(SELF, JORDAN);

      memory.acceptProposal(SELF, JORDAN, proposal.id());

      var engine = memory.engine();
      assertThat(asked).as("never asked about the version a change closes").doesNotContain("t1");
      assertThat(engine.gateUnderLockFallbacks()).isZero();
      assertThat(engine.gateStaleFallbacks()).isZero();
      assertThat(engine.gateAnswersUsed()).isEqualTo(2);
      // The ADD was stored redacted, and that redacted record is what the gate was asked about.
      assertThat(engine.get(JORDAN, "n1").orElseThrow().content())
          .doesNotContain("bob@example.com");
    }
  }
}
