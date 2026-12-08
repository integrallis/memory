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
import static org.assertj.core.api.Assertions.assertThatCode;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.security.PiiHandling;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #633 item 4: before it retires anything, a trunk re-derivation asks of each replacement the
 * question its admission will ask ({@code SecuredMemoryStore.mayAdmitDerived}), not only whether
 * the evaluator grants WRITE. Under PII REJECT, a claim stored before REJECT was switched on made
 * its replacement trunk throw after the trunk citing the removed claim was already retired, so the
 * caller's DELETE failed after it had been applied, and a rebuild threw part way. Now such a
 * replacement is left out and said so, as one the caller may not write already is.
 *
 * <p>Real facade with REJECT; the earlier claim and its trunk are written on the engine directly,
 * as a store from before REJECT holds them.
 */
class TrunkRederivationAsksWhatAdmissionAsksTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(3_600);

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

  private static MemoryRecord claim(String id, String text, String predicate, String object) {
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        text,
        Map.of("authority", "HUMAN", "subject", "acme", "predicate", predicate, "object", object),
        T0);
  }

  private static void onEngine(Memory memory, MemoryRecord record) {
    memory
        .engine()
        .admit(
            record,
            EMBEDDER.embed(record.content()),
            AdmissionSettings.defaults().withoutSemanticDedup(),
            MemoryGovernor.none(),
            record.validity().recordedAt(),
            MemoryStore.CandidateAccess.system("test: a store from before PII REJECT"));
  }

  private static Memory rejecting() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .piiHandling(PiiHandling.REJECT)
        .clock(Clock.fixed(LATER, ZoneOffset.UTC))
        .build();
  }

  /** Two claims about Acme, one carrying an e-mail address, written before REJECT. */
  private static void claimsFromBeforeReject(Memory memory) {
    onEngine(memory, claim("leeds", "Acme is based in Leeds.", "based-in", "Leeds"));
    onEngine(
        memory, claim("desk", "Acme's desk is desk@acme.example.", "contact", "desk@acme.example"));
  }

  @Test
  void aDeleteWhoseReplacementTrunkPiiRejectWouldRefuseSucceedsAndLeavesNoTrunkCitingIt() {
    try (var memory = rejecting()) {
      claimsFromBeforeReject(memory);
      var trunks =
          ClaimTrunk.compact(
              memory.engine(), JORDAN, TrunkStrategy.fixed(1), 1, 50, T0, ClaimTrunk::notRemoved);
      assertThat(trunks).isNotEmpty();
      for (var trunk : trunks) {
        onEngine(memory, ClaimTrunk.toRecord(trunk, JORDAN, "trunk-" + trunk.anchor(), T0));
      }
      assertThat(currentTrunksCiting(memory, "leeds")).isNotEmpty();

      assertThatCode(
              () ->
                  assertThat(
                          memory.invalidate(
                              USER, JORDAN, "leeds", InvalidationReason.RETRACTED, null))
                      .isTrue())
          .doesNotThrowAnyException();
      assertThat(currentTrunksCiting(memory, "leeds")).isEmpty();
    }
  }

  @Test
  void aRebuildLeavesOutATrunkPiiRejectWouldRefuseInsteadOfThrowingPartWay() {
    try (var memory = rejecting()) {
      claimsFromBeforeReject(memory);

      assertThatCode(() -> memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, LATER))
          .doesNotThrowAnyException();
      assertThat(
              memory.engine().records(JORDAN).stream()
                  .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
                  .filter(record -> record.content().contains("desk@acme.example")))
          .isEmpty();
    }
  }

  private static java.util.List<MemoryRecord> currentTrunksCiting(Memory memory, String id) {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
        .filter(record -> record.validity().isOpenValidity())
        .filter(record -> record.validity().isCurrentRecord())
        .filter(
            record -> com.integrallis.memory.api.model.Derivation.sourceIdsOf(record).contains(id))
        .toList();
  }
}
