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

import com.integrallis.memory.bench.CompactionInertSweep.Arm;
import com.integrallis.memory.bench.CompactionInertSweep.Turn;
import com.integrallis.memory.core.Compaction;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The #268 (b) inert check, on a real store and the real compaction pass with hand-made vectors:
 * with one authority and one trust the gated pass retires exactly what the ungated reference
 * retires, and each control (a pin, a higher trust, a refusing write policy) makes the two differ,
 * so a zero difference is observable rather than a comparison that cannot see one.
 */
class CompactionInertSweepTest {

  private static final Instant T = Instant.parse("2023-05-20T02:21:00Z");
  private static final int DIMENSION = 12;

  /**
   * Twelve turns of one session, one-hot vectors: turn 10 restates turn 1 and turn 11 restates turn
   * 2, both an hour later. Ungated, dedup retires 10 and 11 in favour of 1 and 2, and consolidation
   * folds the ten that are left. The controls touch indices 0 and 10.
   */
  private static List<Turn> session() {
    var turns = new ArrayList<Turn>();
    for (var i = 0; i < 12; i++) {
      var hot = i == 10 ? 1 : i == 11 ? 2 : i;
      var vector = new float[DIMENSION];
      vector[hot] = 1f;
      turns.add(
          new Turn(
              "s1#" + i, "user: turn " + i, i >= 10 ? T.plus(Duration.ofHours(1)) : T, vector));
    }
    return turns;
  }

  private static CompactionInertSweep.Outcome run(String arm) {
    return CompactionInertSweep.runQuestion(
        CompactionInertSweep.arms(arm).getFirst(), "q1", session(), DIMENSION);
  }

  @Test
  void theArmsAreParsedAndAnUnknownOneIsRefused() {
    assertThat(CompactionInertSweep.arms("uniform:0.95,pinned:0.90,mixed:0.9,refused:0.90"))
        .extracting(Arm::name)
        .containsExactly("uniform:0.95", "pinned:0.9", "mixed:0.9", "refused:0.9");
    assertThatThrownBy(() -> CompactionInertSweep.arms("uniform"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("uniform");
    assertThatThrownBy(() -> CompactionInertSweep.arms("open:0.95"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("open");
    assertThatThrownBy(() -> CompactionInertSweep.arms("uniform:1.5"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> CompactionInertSweep.arms(" "))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void eachArmPrintsItsWholeConfigurationIncludingTheGates() {
    var pinned = CompactionInertSweep.arms("pinned:0.9").getFirst().describe();
    assertThat(pinned)
        .contains("arm=pinned:0.9")
        .contains("authority=IMPORT")
        .contains("trust=REPORTED")
        .contains("pinnedEvery=10")
        .contains("minimumToFold=3")
        .contains("gates=" + Compaction.describeGates());
    assertThat(CompactionInertSweep.arms("refused:0.9").getFirst().describe())
        .contains("policy=may-admit:ALL may-supersede:HUMAN,AGENT");
    assertThat(CompactionInertSweep.arms("mixed:0.9").getFirst().describe())
        .contains("authoritativeEvery=10");
  }

  @Test
  void oneAuthorityAndOneTrustRetireExactlyWhatTheUngatedPassRetires() {
    var outcome = run("uniform:0.95");

    assertThat(outcome.records()).isEqualTo(12);
    assertThat(outcome.referenceDedup()).isEqualTo(2);
    assertThat(outcome.gatedDedup()).isEqualTo(2);
    assertThat(outcome.referenceFolded()).isEqualTo(10);
    assertThat(outcome.gatedFolded()).isEqualTo(10);
    assertThat(outcome.dedupOnlyReference()).isZero();
    assertThat(outcome.dedupOnlyGated()).isZero();
    assertThat(outcome.survivorMismatch()).isZero();
    assertThat(outcome.foldedOnlyReference()).isZero();
    assertThat(outcome.foldedOnlyGated()).isZero();
    assertThat(outcome.differs()).isFalse();
    assertThat(outcome.dedup().keptPinned() + outcome.dedup().keptByTrust()).isZero();
    assertThat(outcome.consolidate().keptPinned() + outcome.consolidate().keptByTrust()).isZero();
    assertThat(outcome.dedup().refusedByPolicy()).isFalse();
    assertThat(outcome.consolidate().refusedByPolicy()).isFalse();
    assertThat(outcome.consolidate().summariesWritten()).isEqualTo(1);
  }

  @Test
  void aPinMakesBothOperationsDifferFromTheReference() {
    var outcome = run("pinned:0.9");

    // Turn 10 is pinned and a restatement: the reference retires it, the gate keeps it.
    assertThat(outcome.pinnedInReferenceDedup()).isEqualTo(1);
    assertThat(outcome.dedupOnlyReference()).isEqualTo(1);
    assertThat(outcome.dedup().keptPinned()).isEqualTo(1);
    // Turn 0 is pinned: the reference folds it, the gate keeps it (and turn 10, still current).
    assertThat(outcome.foldedOnlyReference()).isEqualTo(1);
    assertThat(outcome.consolidate().keptPinned()).isEqualTo(2);
    assertThat(outcome.differs()).isTrue();
  }

  @Test
  void aHigherTrustMakesConsolidationDifferAndLeavesDedupAlone() {
    var outcome = run("mixed:0.9");

    // Trust elects the survivor: turn 10 now retires turn 1, in both passes alike.
    assertThat(outcome.referenceDedup()).isEqualTo(2);
    assertThat(outcome.dedupOnlyReference() + outcome.dedupOnlyGated()).isZero();
    assertThat(outcome.survivorMismatch()).isZero();
    // Turns 0 and 10 are above the summary's ceiling: folded by the reference, kept by the gate.
    assertThat(outcome.foldedOnlyReference()).isEqualTo(2);
    assertThat(outcome.consolidate().keptByTrust()).isEqualTo(2);
    assertThat(outcome.differs()).isTrue();
  }

  @Test
  void aRefusingWritePolicyRetiresNothingWhereTheReferenceRetires() {
    var outcome = run("refused:0.9");

    assertThat(outcome.gatedDedup()).isZero();
    assertThat(outcome.gatedFolded()).isZero();
    assertThat(outcome.dedup().refusedByPolicy()).isTrue();
    assertThat(outcome.consolidate().refusedByPolicy()).isTrue();
    assertThat(outcome.referenceDedup()).isEqualTo(2);
    assertThat(outcome.referenceFolded()).isEqualTo(10);
    assertThat(outcome.dedupOnlyReference()).isEqualTo(2);
    assertThat(outcome.differs()).isTrue();
  }

  @Test
  void aTextWithNoCachedVectorStopsTheRunNamingHowManyAreMissing(@TempDir Path dir)
      throws IOException {
    var cache = dir.resolve("cache.vec");
    try (var out = new DataOutputStream(Files.newOutputStream(cache))) {
      out.writeUTF(EmbeddingCache.digest("user: held"));
      out.writeInt(2);
      out.writeFloat(1f);
      out.writeFloat(0f);
      out.writeUTF(EmbeddingCache.digest("user: not asked for"));
      out.writeInt(2);
      out.writeFloat(0f);
      out.writeFloat(1f);
    }

    var held = CompactionInertSweep.readVectors(cache, Set.of("user: held"));
    assertThat(held).containsOnlyKeys(EmbeddingCache.digest("user: held"));
    assertThat(held.get(EmbeddingCache.digest("user: held"))).containsExactly(1f, 0f);

    assertThatThrownBy(
            () -> CompactionInertSweep.readVectors(cache, Set.of("user: held", "user: missing")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("1 of 2");
  }

  @Test
  void aQuestionBecomesTurnsInLoadOrderWithTheirSessionDates() {
    var query =
        new com.integrallis.memory.bench.dataset.EvalSet.Query(
            "q1",
            "what?",
            new java.util.LinkedHashMap<>(Map.of("s1#0", "user: a")),
            Set.of("s1#0"),
            Map.of("s1#0", T),
            T.plus(Duration.ofDays(3)));
    var vectors = Map.of(EmbeddingCache.digest("user: a"), new float[] {1f, 0f});

    var turns = CompactionInertSweep.turnsOf(query, vectors);

    assertThat(turns).extracting(Turn::id).containsExactly("s1#0");
    assertThat(turns.getFirst().recordedAt()).isEqualTo(T);
    assertThat(turns.getFirst().vector()).containsExactly(1f, 0f);
    var undated =
        new com.integrallis.memory.bench.dataset.EvalSet.Query(
            "q2", "what?", Map.of("s1#0", "user: a"), Set.of("s1#0"));
    assertThatThrownBy(() -> CompactionInertSweep.turnsOf(undated, vectors))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("s1#0");
  }
}
