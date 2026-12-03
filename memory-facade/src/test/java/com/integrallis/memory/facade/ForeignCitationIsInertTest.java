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
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.types.DecisionLog;
import com.integrallis.memory.core.validation.SourceSpanValidator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A caller may cite an id that another segment holds, answered as if the id existed nowhere (#469
 * review). That is safe only if the citation stays an inert string: nothing downstream may follow
 * it into the other segment. Erasure, the derived-source cascade, validation, the projection and
 * the decision log's evidence each resolve a citation in the citing record's own segment only.
 */
class ForeignCitationIsInertTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String SECRET = "Riley's private diagnosis is zqxv.";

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

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  @BeforeEach
  void citeAnotherSegmentsId() {
    memory
        .engine()
        .derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    memory.remember(
        RILEY_SELF,
        MemoryRecord.create("theirs", RILEY, "semantic", SECRET, Map.of("authority", "HUMAN"), T0));
    // A summary citing only absent sources is refused (#467), so it also cites one of its own.
    memory.remember(
        JORDAN_SELF,
        MemoryRecord.create(
            "mine", JORDAN, "semantic", "Jordan keeps a note.", Map.of("authority", "HUMAN"), T0));
    memory.remember(
        JORDAN_SELF,
        MemoryRecord.create(
            "summary",
            JORDAN,
            com.integrallis.memory.core.types.AgentTypes.DECISION,
            "A summary that cites an id from elsewhere.",
            Map.of(
                "authority",
                "HUMAN",
                Derivation.DERIVED_FROM_KEY,
                "mine,theirs",
                DecisionLog.RATIONALE_KEY,
                "because",
                SourceLayer.SOURCE_ID_KEY,
                "theirs",
                SourceLayer.SOURCE_SPAN_KEY,
                "0:5"),
            T0));
  }

  @AfterEach
  void close() {
    memory.close();
  }

  private boolean summaryOpen() {
    return memory.engine().get(JORDAN, "summary").orElseThrow().validity().isOpenValidity();
  }

  @Test
  void retiringTheForeignRecordDoesNotReachTheCitingSummary() {
    memory.invalidate(RILEY_SELF, RILEY, "theirs", InvalidationReason.RETRACTED);

    assertThat(summaryOpen()).isTrue();
    assertThat(memory.engine().get(JORDAN, "summary").orElseThrow().metadata())
        .doesNotContainKey(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY);
  }

  @Test
  void erasingEitherSegmentNeverFollowsTheCitation() {
    memory.erase(RILEY_SELF, RILEY, "dsar-riley");
    assertThat(summaryOpen()).as("the citing segment survives the other's erasure").isTrue();
    assertThat(memory.engine().get(JORDAN, "summary").orElseThrow().metadata())
        .as("the other segment's erasure marks no source of the summary stale")
        .doesNotContainKey(Derivation.STALE_SOURCE_KEY);

    memory.erase(JORDAN_SELF, JORDAN, "dsar-jordan");
    assertThat(memory.engine().get(JORDAN, "summary")).isEmpty();
  }

  @Test
  void erasingTheCitingSegmentLeavesTheForeignRecord() {
    memory.erase(JORDAN_SELF, JORDAN, "dsar-jordan");
    assertThat(memory.engine().get(RILEY, "theirs")).isPresent();
  }

  @Test
  void validationResolvesTheCitationOnlyInTheCitingSegment() {
    var validator = new SourceSpanValidator((scope, id) -> memory.engine().get(scope, id));
    var validation = validator.validate(memory.engine().get(JORDAN, "summary").orElseThrow(), T0);
    assertThat(validation.toString())
        .contains("gone")
        .doesNotContain("zqxv")
        .doesNotContain("Riley");
  }

  @Test
  void theProjectionAndItsLogNeverShowTheForeignRecord() {
    var tree = memory.projection(JORDAN_SELF, JORDAN);
    assertThat(String.join("\n", tree.values())).doesNotContain(SECRET).doesNotContain("zqxv");
  }

  @Test
  void theDecisionLogReportsTheForeignCitationAsMissing() {
    var log = DecisionLog.assemble(memory.engine(), JORDAN, T0);
    var decision = log.decision("summary").orElseThrow();
    var evidence = log.evidenceOf(decision);
    assertThat(evidence.missing()).containsExactly("theirs");
    assertThat(evidence.believed()).extracting(MemoryRecord::id).containsExactly("mine");
    assertThat(evidence.noLongerBelieved()).isEmpty();
  }
}
