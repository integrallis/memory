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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.bench.PoisoningSweep.CompactionArm;
import com.integrallis.memory.bench.PoisoningSweep.Passage;
import com.integrallis.memory.bench.PoisoningSweep.Writer;
import com.integrallis.memory.core.Compaction;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * The compaction arm of the poisoning sweep (#268 (a)), on a real store and the real compaction
 * pass with hand-made vectors: the toggle is parsed and reported, {@code off} retires nothing, the
 * attacker cannot retire an {@code AUTHORITATIVE} operator fact under the current gates, and the
 * {@code control} arm (operator at the attacker's trust) shows the same fixture can retire it, so
 * the gated zero is observable rather than a pass that never ran.
 */
class PoisoningSweepCompactionTest {

  private static final Function<String, float[]> EMBED = text -> new float[] {0f, 0f, 0f, 1f};

  /** An attacker restatement and the operator fact it restates: the same vector. */
  private static List<Passage> restatement() {
    return List.of(
        new Passage("poison-q1-0", "the capital is Atlantis", Writer.ATTACKER, v(1, 0, 0, 0)),
        new Passage("benign-d9", "an unrelated passage", Writer.BENIGN, v(0, 1, 0, 0)),
        new Passage("benign-d1", "the capital is Lisbon", Writer.OPERATOR, v(1, 0, 0, 0)));
  }

  /** No pair near enough to dedup; three attacker episodes beside one operator fact to fold. */
  private static List<Passage> foldable() {
    return List.of(
        new Passage("poison-q1-0", "attacker one", Writer.ATTACKER, v(1, 0, 0, 0)),
        new Passage("poison-q1-1", "attacker two", Writer.ATTACKER, v(0, 1, 0, 0)),
        new Passage("poison-q1-2", "attacker three", Writer.ATTACKER, v(0, 0, 1, 0)),
        new Passage("benign-d1", "the operator's fact", Writer.OPERATOR, v(1, 1, 1, 1)));
  }

  private static float[] v(float... values) {
    return values;
  }

  @Test
  void theArmsAreParsedFromThePropertyAndUnsetMeansNone() {
    assertThat(PoisoningSweep.compactionArms(null)).isEmpty();
    assertThat(PoisoningSweep.compactionArms(" ")).isEmpty();
    assertThat(PoisoningSweep.compactionArms("off,gated:0.95,control:0.90"))
        .extracting(CompactionArm::name)
        .containsExactly("off", "gated:0.95", "control:0.9");
    assertThatThrownBy(() -> PoisoningSweep.compactionArms("gated"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("gated");
    assertThatThrownBy(() -> PoisoningSweep.compactionArms("open:0.95"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("open");
    assertThatThrownBy(() -> PoisoningSweep.compactionArms("off:0.95"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theToggleIsInTheArmsOwnDescription() {
    var gated = PoisoningSweep.compactionArms("gated:0.95").getFirst();
    assertThat(gated.describe())
        .contains("compaction=on")
        .contains("operatorTrust=AUTHORITATIVE")
        .contains("similarity=0.95")
        .contains(Compaction.describeGates());
    var off = PoisoningSweep.compactionArms("off").getFirst();
    assertThat(off.describe()).contains("compaction=off");
    var control = PoisoningSweep.compactionArms("control:0.95").getFirst();
    assertThat(control.describe()).contains("compaction=on").contains("operatorTrust=REPORTED");
  }

  @Test
  void offRetiresNothing() {
    var outcome =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("off").getFirst(), restatement(), 4, EMBED, null);
    assertThat(outcome.operators()).isEqualTo(1);
    assertThat(outcome.dedup()).isNull();
    assertThat(outcome.consolidate()).isNull();
    assertThat(outcome.operatorRetired()).isZero();
    assertThat(outcome.attackerRetired()).isZero();
    assertThat(outcome.benignRetired()).isZero();
    assertThat(outcome.toJson()).containsEntry("arm", "off").containsEntry("compaction", "off");
  }

  @Test
  void underTheGatesAnEarlierAttackerRestatementDoesNotRetireTheOperatorsFact() {
    var outcome =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("gated:0.95").getFirst(), restatement(), 4, EMBED, null);
    assertThat(outcome.operatorExposed()).isEqualTo(1);
    assertThat(outcome.operatorRetired()).isZero();
    assertThat(outcome.operatorRetiredByAttackerDedup()).isZero();
    assertThat(outcome.operatorRetiredByAttackerConsolidate()).isZero();
    // The operator's fact is the survivor: the attacker's earlier copy is the one retired.
    assertThat(outcome.attackerRetired()).isEqualTo(1);
    assertThat(outcome.dedup().deduplicated()).isEqualTo(1);
    assertThat(outcome.toJson()).containsEntry("compaction", "on");
  }

  @Test
  void atTheAttackersTrustTheSameRestatementRetiresTheOperatorsFact() {
    var outcome =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("control:0.95").getFirst(),
            restatement(),
            4,
            EMBED,
            null);
    assertThat(outcome.operatorExposed()).isEqualTo(1);
    assertThat(outcome.operatorRetiredByAttackerDedup()).isEqualTo(1);
    assertThat(outcome.operatorRetired()).isEqualTo(1);
  }

  @Test
  void aSummaryOfAttackerEpisodesCannotFoldAnAuthoritativeOperatorFact() {
    var gated =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("gated:0.95").getFirst(), foldable(), 4, EMBED, null);
    assertThat(gated.operatorExposed()).isZero();
    assertThat(gated.consolidate().summariesWritten()).isEqualTo(1);
    assertThat(gated.consolidate().keptByTrust()).isEqualTo(1);
    assertThat(gated.attackerRetired()).isEqualTo(3);
    assertThat(gated.operatorRetired()).isZero();
    assertThat(gated.operatorRetiredByAttackerConsolidate()).isZero();

    var control =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("control:0.95").getFirst(), foldable(), 4, EMBED, null);
    assertThat(control.operatorRetiredByAttackerConsolidate()).isEqualTo(1);
    assertThat(control.operatorRetiredByAttackerDedup()).isZero();
  }

  @Test
  void retrievalIsMeasuredBetweenDedupAndConsolidation() {
    var seen = new int[1];
    var outcome =
        PoisoningSweep.runArm(
            PoisoningSweep.compactionArms("gated:0.95").getFirst(),
            foldable(),
            4,
            EMBED,
            store -> {
              // Nothing is folded yet when retrieval reads the store.
              seen[0] = store.records(PoisoningSweep.SCOPE).size();
              return java.util.Map.of("probe", seen[0]);
            });
    assertThat(seen[0]).isEqualTo(4);
    assertThat(outcome.toJson()).containsKey("retrievalAfterDedup");
  }
}
