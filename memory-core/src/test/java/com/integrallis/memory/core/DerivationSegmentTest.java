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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The invariant that makes segment erasure complete without a derivation walk.
 *
 * <p>Erasure sweeps a segment by key prefix. Every derived memory the system writes today —
 * sections, arcs, globals, compactions, trunks — is caught by that, but only because each is
 * written into its sources' own scope. Nothing made it so, which means the erasure guarantee rests
 * on an accident of how three writers happen to be arranged.
 *
 * <p>These tests turn the accident into a rule. A derived memory whose sources live in another
 * segment would survive an erasure while restating what the erasure destroyed, and the certificate
 * would still say {@code complete} — a guarantee that stops being true without anything failing.
 * That is the shape of defect this codebase has paid for before, and the reason the refusal is
 * fatal rather than logged.
 */
class DerivationSegmentTest {

  private static final MemoryScope ACME = MemoryScope.of("acme", "jordan");
  private static final MemoryScope GLOBEX = MemoryScope.of("globex", "sam");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static MemoryRecord plain(String id, MemoryScope scope, String content) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static MemoryRecord derived(String id, MemoryScope scope, String... sourceIds) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC,
        "a summary restating its sources",
        Map.of(Derivation.DERIVED_FROM_KEY, String.join(",", sourceIds)),
        T0);
  }

  @Test
  @DisplayName("a summary derived from its own segment is written normally")
  void sameSegmentDerivationIsAllowed() {
    try (var store = store()) {
      store.remember(plain("s1", ACME, "jordan moved to berlin"), new float[] {1, 0, 0});
      store.remember(plain("s2", ACME, "jordan started at acme"), new float[] {0, 1, 0});

      assertThatCode(() -> store.remember(derived("sum", ACME, "s1", "s2"), new float[] {0, 0, 1}))
          .doesNotThrowAnyException();
      assertThat(store.get(ACME, "sum")).isPresent();
    }
  }

  @Test
  @DisplayName("a summary derived from another segment is refused, not logged")
  void crossSegmentDerivationIsRefused() {
    try (var store = store()) {
      store.remember(plain("theirs", GLOBEX, "sam's private diagnosis"), new float[] {1, 0, 0});

      // The rollup an enterprise will eventually ask for: one summary over several subjects. It is
      // refused here because erasing globex would leave this record in acme still restating sam.
      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(
              () -> store.remember(derived("rollup", ACME, "theirs"), new float[] {0, 0, 1}))
          .withMessageContaining("another segment")
          .withMessageContaining("theirs");

      assertThat(store.get(ACME, "rollup")).isEmpty();
    }
  }

  @Test
  @DisplayName("one foreign source among local ones is enough to refuse the whole write")
  void oneForeignSourceIsEnough() {
    try (var store = store()) {
      store.remember(plain("mine", ACME, "jordan moved to berlin"), new float[] {1, 0, 0});
      store.remember(plain("theirs", GLOBEX, "sam's private diagnosis"), new float[] {0, 1, 0});

      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(
              () ->
                  store.remember(derived("mixed", ACME, "mine", "theirs"), new float[] {0, 0, 1}));
    }
  }

  @Test
  @DisplayName(
      "a source that no longer exists anywhere is allowed — but not when every source is gone")
  void allAbsentSourcesAreRefused() {
    try (var store = store()) {
      store.remember(plain("gone", ACME, "something later forgotten"), new float[] {1, 0, 0});
      store.erase(ACME, "req-gone", T0, "dpo", true);

      // #340: a derivation whose every source is absent was likely computed before an erasure
      // removed them, or before a forget that cascades. Only decision-log records are refused;
      // external references (tickets, documents) are still allowed.
      var decision =
          MemoryRecord.create(
              "decision",
              ACME,
              MemoryType.SEMANTIC.id(),
              "Approve because the holder is known",
              Map.of(
                  Derivation.DERIVED_FROM_KEY,
                  "gone",
                  com.integrallis.memory.core.types.DecisionLog.RATIONALE_KEY,
                  "the holder is known"),
              T0);
      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(() -> store.remember(decision, new float[] {0, 0, 1}))
          .withMessageContaining("only sources that are absent")
          .withMessageContaining("erased, forgotten, or never stored");

      assertThat(store.get(ACME, "decision")).isEmpty();
    }
  }

  @Test
  @DisplayName("erasing a segment takes its derived memories with it, by construction")
  void erasureCoversDerivedMemories() {
    try (var store = store()) {
      store.remember(plain("s1", ACME, "jordan moved to berlin"), new float[] {1, 0, 0});
      store.remember(derived("sum", ACME, "s1"), new float[] {0, 0, 1});

      var certificate = store.erase(ACME, "req-1", T0, "dpo@acme", true);

      // The summary was never singled out: it shares the segment prefix, so it goes with the rest.
      // That is the whole argument for enforcing the invariant instead of building a walker.
      assertThat(certificate.recordsErased()).isEqualTo(2);
      assertThat(store.get(ACME, "sum")).isEmpty();
      assertThat(store.get(ACME, "s1")).isEmpty();
    }
  }

  @Test
  @DisplayName("#340: a decision computed from erased sources is refused when it lands late")
  void postErasureDecisionIsRefusedEvenWithoutReadEpoch() {
    try (var store = store()) {
      store.remember(
          plain("evidence", ACME, "the account holder is Jordan"), new float[] {1, 0, 0});

      // An erasure removes the evidence.
      store.erase(ACME, "req-1", T0, "dpo@acme", true);
      assertThat(store.get(ACME, "evidence")).isEmpty();

      // A decision that read the evidence before the erasure, arriving now without readEpoch
      // protection, is refused because every source it cites is absent.
      var decision =
          MemoryRecord.create(
              "decision-1",
              ACME,
              MemoryType.SEMANTIC.id(),
              "Approve because the holder is known",
              Map.of(
                  Derivation.DERIVED_FROM_KEY,
                  "evidence",
                  com.integrallis.memory.core.types.DecisionLog.RATIONALE_KEY,
                  "the holder is known"),
              T0);
      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(() -> store.remember(decision, new float[] {0, 1, 0}))
          .withMessageContaining("only sources that are absent")
          .withMessageContaining("erased, forgotten, or never stored");

      assertThat(store.get(ACME, "decision-1")).isEmpty();
    }
  }

  @Test
  @DisplayName("a derivation with one surviving source among erased ones is still allowed")
  void somePresentSourcesAllowTheWrite() {
    try (var store = store()) {
      store.remember(plain("alive", ACME, "account still active"), new float[] {1, 0, 0});
      store.remember(plain("gone", ACME, "something later erased"), new float[] {0, 1, 0});
      store.erase(ACME, "req-1", T0, "dpo@acme", true);

      // Re-seed with one source still present.
      store.remember(plain("alive", ACME, "account still active"), new float[] {1, 0, 0});

      // A derivation citing both the erased and the present source is allowed because at least
      // one source is still in the segment.
      assertThatCode(
              () ->
                  store.remember(derived("decision", ACME, "gone", "alive"), new float[] {0, 0, 1}))
          .doesNotThrowAnyException();
      assertThat(store.get(ACME, "decision")).isPresent();
    }
  }

  @Test
  @DisplayName("both legacy constants name the one key, so they cannot drift apart")
  void theKeyHasOneDefinition() {
    assertThat(Compaction.DERIVED_FROM_KEY).isEqualTo(Derivation.DERIVED_FROM_KEY);
    assertThat(com.integrallis.memory.core.consolidation.Consolidation.DERIVED_FROM_KEY)
        .isEqualTo(Derivation.DERIVED_FROM_KEY);
  }
}
