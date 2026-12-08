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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.lang.ref.WeakReference;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #657: the facade holds the tiers it builds weakly, so a library embedder that drops its own
 * reference lets the garbage collector take the tier. A removal after that finds no tier to tell.
 * Under the default derived-source policy ({@code off}) the store's cascade does nothing either, so
 * before the fix the sections, arc and global that condensed the removed record stayed current over
 * its text and no failure was counted. A removal now closes, over the store, every current summary
 * that restates what it removed when no live tier covers it.
 *
 * <p>The summariser is verbatim, so a summary's text is exactly what reached the tier.
 */
class CollectedTierRemovalTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal TIER = Principal.agent("consolidation", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  private static final String LOCKER = "Jordan's locker code is 4471.";

  // Default derived-source policy: off.
  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  /**
   * Builds a tier, condenses six episodes into three sections, an arc and a global, and returns
   * only a weak reference to the tier: nothing else holds it once this returns.
   */
  private WeakReference<Consolidation> condenseSixAndDropTheTier() {
    var tier = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);
    var texts =
        List.of(
            LOCKER,
            "Jordan parks on level 3.",
            "Jordan takes the 8:10 train.",
            "Jordan's desk is by the window.",
            "Jordan drinks green tea.",
            "Jordan plays chess on Fridays.");
    for (int i = 0; i < texts.size(); i++) {
      var at = T0.plusSeconds(i + 1L);
      var decision =
          memory.remember(
              SELF,
              MemoryRecord.create(
                  "e" + (i + 1),
                  JORDAN,
                  "episodic",
                  texts.get(i),
                  Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                  at));
      tier.onAdmission(decision, at);
    }
    tier.flush(T0.plusSeconds(7));
    return new WeakReference<>(tier);
  }

  /** Collects until the tier is gone; bounded, and fails the test if it never is. */
  private static void collect(WeakReference<Consolidation> probe) throws InterruptedException {
    for (int attempt = 0; attempt < 200 && probe.get() != null; attempt++) {
      System.gc();
      Thread.sleep(10);
    }
    assertThat(probe.get()).as("the tier was garbage-collected").isNull();
  }

  private List<MemoryRecord> summaries() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .toList();
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private void assertSomeCurrentSummaryCarries(String text) {
    assertThat(summaries())
        .filteredOn(CollectedTierRemovalTest::current)
        .extracting(MemoryRecord::content)
        .anyMatch(c -> c.contains(text));
  }

  /** No current section, arc or global carries the text; the closed versions stay readable. */
  private void assertNoCurrentSummaryCarries(String text) {
    assertThat(summaries())
        .filteredOn(CollectedTierRemovalTest::current)
        .extracting(MemoryRecord::content)
        .noneMatch(c -> c.contains(text));
    assertThat(summaries()).extracting(MemoryRecord::content).anyMatch(c -> c.contains(text));
    // Summaries that never held it are left alone.
    assertThat(summaries())
        .filteredOn(CollectedTierRemovalTest::current)
        .extracting(MemoryRecord::typeId)
        .contains(Consolidation.SECTION_TYPE);
  }

  @Test
  void aForgetAfterTheTierWasCollectedLeavesNoCurrentSummaryCarryingTheText() throws Exception {
    var probe = condenseSixAndDropTheTier();
    assertSomeCurrentSummaryCarries(LOCKER);
    collect(probe);

    var preview =
        memory.forgetPreview(SELF, JORDAN, ForgetSelector.recordedBetween(T0, T0.plusMillis(1500)));
    assertThat(preview.ids()).containsExactly("e1");
    var certificate =
        memory.forgetApply(SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null);
    assertThat(certificate.forgotten()).containsExactly("e1");

    assertNoCurrentSummaryCarries(LOCKER);
    assertThat(memory.tierRemovalFailures()).isZero();
  }

  @Test
  void aDeletionAfterTheTierWasCollectedLeavesNoCurrentSummaryCarryingTheText() throws Exception {
    var probe = condenseSixAndDropTheTier();
    collect(probe);

    assertThat(memory.invalidate(SELF, JORDAN, "e1", InvalidationReason.RETRACTED)).isTrue();

    assertNoCurrentSummaryCarries(LOCKER);
  }
}
