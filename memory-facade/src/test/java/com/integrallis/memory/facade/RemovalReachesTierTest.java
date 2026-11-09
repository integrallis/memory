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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #267, #309: every removal of a source reaches a consolidation tier built over this facade. A
 * deleted ({@link Memory#invalidate}) or forgotten ({@link Memory#forgetApply}) memory leaves no
 * current section, arc or global carrying it once the tier has flushed, under every derived-source
 * policy; the summaries it was in are closed, not deleted. An erased segment leaves no summary of
 * any version, and the tier holds nothing of it: a summary written after the erasure names no
 * erased id.
 *
 * <p>The summariser is verbatim, so a summary's text is exactly what reached the tier.
 */
class RemovalReachesTierTest {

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

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();

  private final Consolidation tier = memory.consolidation(TIER, JORDAN, VERBATIM, 2, 2);

  @AfterEach
  void tearDown() {
    memory.close();
  }

  /** Stores one episode as the user and offers it to the tier, as the server's store route does. */
  private void store(String id, String text, int second) {
    var at = T0.plusSeconds(second);
    var decision =
        memory.remember(
            SELF,
            MemoryRecord.create(
                id,
                JORDAN,
                "episodic",
                text,
                Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                at));
    tier.onAdmission(decision, at);
  }

  /** Six episodes: three sections of two, one arc over two of them, a global, then a flush. */
  private void condenseSix() {
    store("e1", LOCKER, 1);
    store("e2", "Jordan parks on level 3.", 2);
    store("e3", "Jordan takes the 8:10 train.", 3);
    store("e4", "Jordan's desk is by the window.", 4);
    store("e5", "Jordan drinks green tea.", 5);
    store("e6", "Jordan plays chess on Fridays.", 6);
    tier.flush(T0.plusSeconds(7));
    assertThat(summaryTexts(true)).anyMatch(text -> text.contains(LOCKER));
  }

  private List<MemoryRecord> summaries() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .toList();
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<String> summaryTexts(boolean currentOnly) {
    return summaries().stream()
        .filter(record -> !currentOnly || current(record))
        .map(MemoryRecord::content)
        .toList();
  }

  /** No current section, arc or global carries the text; one of each level is still current. */
  private void assertNoCurrentSummaryCarries(String text) {
    var current = summaries().stream().filter(RemovalReachesTierTest::current).toList();
    assertThat(current)
        .extracting(MemoryRecord::typeId)
        .contains(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE);
    assertThat(current).extracting(MemoryRecord::content).noneMatch(c -> c.contains(text));
    // Closed, not deleted: the versions that carried it stay readable as they were.
    assertThat(summaryTexts(false)).anyMatch(c -> c.contains(text));
  }

  @ParameterizedTest
  @EnumSource(DerivedSourcePolicy.class)
  void aDeletedMemoryLeavesNoCurrentSummaryCarryingItUnderEveryPolicy(DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    condenseSix();

    assertThat(memory.invalidate(SELF, JORDAN, "e1", InvalidationReason.RETRACTED)).isTrue();
    tier.flush(LATER);

    assertNoCurrentSummaryCarries(LOCKER);
  }

  @ParameterizedTest
  @EnumSource(DerivedSourcePolicy.class)
  void aForgottenMemoryLeavesNoCurrentSummaryCarryingItUnderEveryPolicy(
      DerivedSourcePolicy policy) {
    memory.engine().derivedSourcePolicy(policy);
    condenseSix();

    var preview =
        memory.forgetPreview(SELF, JORDAN, ForgetSelector.recordedBetween(T0, T0.plusMillis(1500)));
    assertThat(preview.ids()).containsExactly("e1");
    var certificate =
        memory.forgetApply(SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null);
    assertThat(certificate.forgotten()).containsExactly("e1");
    tier.flush(LATER);

    assertNoCurrentSummaryCarries(LOCKER);
  }

  @Test
  void aDeletedMemoryStillPendingIsNeverCondensed() {
    store("e1", "Jordan parks on level 3.", 1);
    store("e2", "Jordan takes the 8:10 train.", 2);
    // e3 is pending in the tier when it is deleted.
    store("e3", LOCKER, 3);
    memory.invalidate(SELF, JORDAN, "e3", InvalidationReason.RETRACTED);
    store("e4", "Jordan drinks green tea.", 4);
    tier.flush(LATER);

    assertThat(summaryTexts(false)).noneMatch(text -> text.contains(LOCKER));
  }

  @Test
  void anErasedSegmentLeavesNoSummaryOfAnyVersionAndTheTierNamesNoErasedId() {
    condenseSix();
    // e7 is pending in the tier and e2's deletion closed summary versions, so the tier holds ids
    // of every kind when the erasure runs: a pending source, sections, an arc, a global.
    store("e7", "Jordan's badge number is 5521.", 8);
    memory.invalidate(SELF, JORDAN, "e2", InvalidationReason.RETRACTED);

    memory.erase(SELF, JORDAN, "DSAR-309");

    assertThat(memory.engine().records(JORDAN)).isEmpty();

    // A later store and flush. Every id a summary names now resolves to a record written after the
    // erasure: the tier kept no pending source, section, arc or global from before it.
    store("n1", "Riley joined the team.", 100);
    store("n2", "Riley sits by the door.", 101);
    store("n3", "Riley likes jazz.", 102);
    tier.flush(LATER.plusSeconds(1));
    var after = summaries();
    assertThat(after)
        .extracting(MemoryRecord::typeId)
        .contains(Consolidation.SECTION_TYPE, Consolidation.ARC_TYPE, Consolidation.GLOBAL_TYPE);
    for (var summary : after) {
      assertThat(summary.content()).doesNotContain("Jordan");
      for (var named : Derivation.sourceIdsOf(summary)) {
        assertThat(memory.engine().get(JORDAN, named))
            .as(summary.id() + " names " + named)
            .hasValueSatisfying(source -> assertThat(source.content()).doesNotContain("Jordan"));
      }
    }
  }
}
