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

import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Review probe for #640: a forget whose tier re-derivation fails must not leave forgotten text
 * current.
 */
class ForgetUnderFailingTierReviewTest {
  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  @Test
  void aForgetWhoseReDerivationFailsLeavesNoCurrentSectionOverTheForgottenText() {
    var failing = new AtomicBoolean();
    Summarizer summarizer =
        (texts, instruction) -> {
          if (failing.get()) {
            throw new IllegalStateException("summarizer unavailable");
          }
          return String.join("\n", texts);
        };
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC))
            .build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
      var tier = memory.consolidation(TIER, JORDAN, summarizer, 2, 50);
      for (var r :
          List.of(
              MemoryRecord.create(
                  "diag",
                  JORDAN,
                  "episodic",
                  "Jordan was diagnosed with X.",
                  Map.of("authority", "AGENT"),
                  T0.plusSeconds(1)),
              MemoryRecord.create(
                  "bike",
                  JORDAN,
                  "episodic",
                  "Jordan bought a red bike.",
                  Map.of("authority", "AGENT"),
                  T0.plusSeconds(2)))) {
        tier.onAdmission(memory.remember(SELF, r), r.validity().recordedAt());
      }
      assertThat(sections(memory)).anyMatch(s -> s.content().contains("diagnosed"));

      failing.set(true);
      var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
      memory.forgetApply(
          SELF, JORDAN, preview.previewId(), List.of("diag"), WriteAuthority.HUMAN, "gdpr");

      assertThat(memory.tierRemovalFailures()).isPositive();
      assertThat(sections(memory))
          .as("current sections after a forget whose re-derivation failed")
          .noneMatch(s -> s.content().contains("diagnosed"));
      // The facade holds its tiers weakly: keep this one reachable until the removal reached it.
      java.lang.ref.Reference.reachabilityFence(tier);
    }
  }

  private static List<MemoryRecord> sections(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  // Further cases (#609 review): the failure one and two levels up, and a deletion.

  /** The instruction prefix the tier writes each level with. */
  private static final String SECTION = "Summarize these passages";

  private static final String ARC = "Condense these section summaries";
  private static final String GLOBAL = "Write an account of the whole story";

  /**
   * A memory and its tier. The facade holds its tiers weakly, so a test that dropped the tier would
   * see removals reach no tier once it was collected.
   */
  private record Condensed(Memory memory, Consolidation tier) implements AutoCloseable {
    @Override
    public void close() {
      memory.close();
    }
  }

  /**
   * Four episodes under a section size and an arc size of two: two sections, an arc and a global,
   * the first section carrying the diagnosis. The summariser fails, once {@code failing} is set,
   * for the level whose instruction starts with {@code failLevel}.
   */
  private static Condensed condensed(AtomicBoolean failing, String failLevel) {
    Summarizer summarizer =
        (texts, instruction) -> {
          if (failing.get() && instruction.startsWith(failLevel)) {
            throw new IllegalStateException("summarizer unavailable");
          }
          return String.join("\n", texts);
        };
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC))
            .build();
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    var tier = memory.consolidation(TIER, JORDAN, summarizer, 2, 2);
    var texts =
        List.of(
            "Jordan was diagnosed with X.",
            "Jordan bought a red bike.",
            "Jordan plays chess on Fridays.",
            "Jordan takes the 8:10 train.");
    var ids = List.of("diag", "bike", "chess", "train");
    for (var i = 0; i < ids.size(); i++) {
      var record =
          MemoryRecord.create(
              ids.get(i),
              JORDAN,
              "episodic",
              texts.get(i),
              Map.of("authority", "AGENT"),
              T0.plusSeconds(i + 1));
      tier.onAdmission(memory.remember(SELF, record), record.validity().recordedAt());
    }
    assertThat(currentSummaries(memory))
        .extracting(MemoryRecord::typeId)
        .contains(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE);
    for (var level :
        List.of(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE)) {
      assertThat(currentSummaries(memory))
          .as("a current %s carries the diagnosis before the removal", level)
          .anyMatch(s -> s.typeId().equals(level) && s.content().contains("diagnosed"));
    }
    return new Condensed(memory, tier);
  }

  private static List<MemoryRecord> currentSummaries(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(
            r ->
                r.typeId().equals(Consolidation.SECTION_TYPE)
                    || r.typeId().equals(Consolidation.ARC_TYPE)
                    || r.typeId().equals(Consolidation.GLOBAL_TYPE))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  private static void forgetDiagnosis(Memory memory) {
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    memory.forgetApply(
        SELF, JORDAN, preview.previewId(), List.of("diag"), WriteAuthority.HUMAN, "gdpr");
  }

  private static void assertNothingCurrentCarriesTheDiagnosis(Memory memory) {
    assertThat(memory.tierRemovalFailures()).isPositive();
    assertThat(currentSummaries(memory))
        .as("current sections, arcs and globals after a removal whose re-derivation failed")
        .noneMatch(s -> s.content().contains("diagnosed"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {SECTION, ARC, GLOBAL})
  void aForgetWhoseReDerivationFailsAtAnyLevelLeavesNothingCurrentOverTheForgottenText(
      String failLevel) {
    var failing = new AtomicBoolean();
    try (var condensed = condensed(failing, failLevel)) {
      var memory = condensed.memory();
      failing.set(true);
      forgetDiagnosis(memory);
      assertNothingCurrentCarriesTheDiagnosis(memory);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {SECTION, ARC, GLOBAL})
  void aDeletionWhoseReDerivationFailsAtAnyLevelLeavesNothingCurrentOverTheDeletedText(
      String failLevel) {
    var failing = new AtomicBoolean();
    try (var condensed = condensed(failing, failLevel)) {
      var memory = condensed.memory();
      failing.set(true);
      assertThat(
              memory.invalidate(
                  SELF,
                  JORDAN,
                  "diag",
                  com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
          .isTrue();
      assertNothingCurrentCarriesTheDiagnosis(memory);
    }
  }

  /** What the closed summaries held, and is still current, is condensed again once it recovers. */
  @Test
  void whatTheClosedSummariesHeldIsCondensedAgainOnceTheSummariserRecovers() {
    var failing = new AtomicBoolean();
    try (var condensed = condensed(failing, SECTION)) {
      var memory = condensed.memory();
      failing.set(true);
      forgetDiagnosis(memory);
      assertThat(memory.engine().get(JORDAN, "diag").orElseThrow().validity().isOpenValidity())
          .as("the diagnosis is forgotten")
          .isFalse();
      assertNothingCurrentCarriesTheDiagnosis(memory);
      failing.set(false);
      condensed.tier().flush(T0.plusSeconds(86_400));
      var condensedSources = new java.util.ArrayList<String>();
      for (var section : currentSummaries(memory)) {
        if (section.typeId().equals(Consolidation.SECTION_TYPE)) {
          condensedSources.addAll(
              List.of(section.metadata().getOrDefault("derivedFrom", "").split(",")));
        }
      }
      assertThat(condensedSources)
          .as("sources of %s", currentSummaries(memory))
          .doesNotContain("diag")
          .doesNotHaveDuplicates()
          .containsExactlyInAnyOrder("bike", "chess", "train");
    }
  }

  /**
   * A tier the removal must reach that the host fails to build, as memory-server's builder does
   * while a segment's tier backs off after failed builds (#633), no longer fails the removal once
   * the store-level close has run (#657): every current summary over the removed record is closed
   * without a tier, so the removed text is gone and the call answers success. The failed build is
   * counted. The summaries here were condensed by a tier the embedder has since dropped and the
   * garbage collector taken, so only the store-level close can reach them.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aRemovalWhileTheTierCannotBeBuiltSucceedsAndLeavesNothingCurrentOverTheText(boolean forget)
      throws Exception {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC))
            .tierBuilder(
                scope -> {
                  throw new IllegalStateException("tier backing off");
                })
            .build()) {
      var probe = condenseThenDrop(memory);
      for (int attempt = 0; attempt < 200 && probe.get() != null; attempt++) {
        System.gc();
        Thread.sleep(10);
      }
      assertThat(probe.get()).as("the tier was garbage-collected").isNull();
      assertThat(currentDiagnosisSummaries(memory)).isNotEmpty();

      if (forget) {
        forgetDiagnosis(memory);
      } else {
        assertThat(
                memory.invalidate(
                    SELF,
                    JORDAN,
                    "diag",
                    com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
            .isTrue();
      }

      assertThat(currentDiagnosisSummaries(memory)).isEmpty();
      assertThat(memory.tierRemovalFailures()).isEqualTo(1);
      assertThat(memory.engine().get(JORDAN, "diag").orElseThrow().validity().isOpenValidity())
          .isFalse();
    }
  }

  private static final Summarizer VERBATIM_SUMMARY =
      (texts, instruction) -> String.join("\n", texts);

  /** Condenses the diagnosis and three more episodes through a tier, then drops the tier. */
  private static java.lang.ref.WeakReference<Consolidation> condenseThenDrop(Memory memory) {
    var tier = memory.consolidation(TIER, JORDAN, VERBATIM_SUMMARY, 2, 2);
    var texts =
        List.of(
            "Jordan was diagnosed with X.",
            "Jordan parks on level 3.",
            "Jordan takes the 8:10 train.",
            "Jordan plays chess on Fridays.");
    var ids = List.of("diag", "park", "train", "chess");
    for (int i = 0; i < texts.size(); i++) {
      var at = T0.plusSeconds(i + 1L);
      tier.onAdmission(
          memory.remember(
              SELF,
              MemoryRecord.create(
                  ids.get(i), JORDAN, "episodic", texts.get(i), Map.of("authority", "AGENT"), at)),
          at);
    }
    tier.flush(T0.plusSeconds(10));
    return new java.lang.ref.WeakReference<>(tier);
  }

  private static List<MemoryRecord> currentDiagnosisSummaries(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.typeId().startsWith("summary."))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .filter(r -> r.content().contains("diagnosed"))
        .toList();
  }
}
