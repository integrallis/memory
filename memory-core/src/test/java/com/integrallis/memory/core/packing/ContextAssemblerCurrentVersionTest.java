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
package com.integrallis.memory.core.packing;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.text.TokenEstimator;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #520: the marks a recall sets under {@code appendCurrentVersion} are rendered beside the content,
 * and under a budget the historical record is packed first and the current one appended for it only
 * if it still fits; one that does not is listed as dropped.
 */
class ContextAssemblerCurrentVersionTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope S = MemoryScope.of("acme", "jordan");
  private static final TokenEstimator PER_CHAR = String::length;

  private static final MemoryRecord HISTORICAL =
      MemoryRecord.create(
          "h",
          S,
          MemoryType.SEMANTIC,
          "Jordan works at Acme.",
          Map.of(MemoryStore.CURRENT_VERSION_KEY, "c"),
          T0);

  private static final MemoryRecord CURRENT =
      MemoryRecord.create(
          "c",
          S,
          MemoryType.SEMANTIC,
          "Jordan works at Globex Shipping, in the logistics planning group on the third floor.",
          Map.of(MemoryStore.CURRENT_VERSION_OF_KEY, "h"),
          T0);

  private static final MemoryRecord UNMARKED =
      MemoryRecord.create("u", S, MemoryType.SEMANTIC, "Jordan works at Acme.", Map.of(), T0);

  @Test
  void bothMarksAreRenderedBesideTheContent() {
    var packed =
        ContextAssembler.builder()
            .header("Recalled:")
            .build()
            .assemble(List.of(HISTORICAL, CURRENT), "");

    assertThat(packed.text())
        .isEqualTo(
            "Recalled:\n- Jordan works at Acme. [historical; current version: c]\n- "
                + CURRENT.content()
                + " [current version of h]");
  }

  @Test
  void theIndexStrategyAnnotatesItsLinesToo() {
    var packed =
        ContextAssembler.builder()
            .header("Recalled:")
            .strategy(com.integrallis.memory.api.packing.PackingStrategy.INDEX)
            .build()
            .assemble(List.of(HISTORICAL, CURRENT), "");

    assertThat(packed.text())
        .contains("[h] (semantic) Jordan works at Acme. [historical; current version: c]")
        .contains("[current version of h]");
  }

  @Test
  void theStaleSourceCaseHasItsOwnWording() {
    var derived =
        MemoryRecord.create(
            "d",
            S,
            MemoryType.SEMANTIC,
            "Serve reports from the replica.",
            Map.of("staleSourceRetired", "s", "staleSourceCurrent", "s2"),
            T0);
    var successor =
        MemoryRecord.create(
            "s2",
            S,
            MemoryType.SEMANTIC,
            "The replica lags an hour.",
            Map.of("currentVersionOfSource", "s", "currentVersionOfSourceFor", "d"),
            T0);

    for (var strategy : com.integrallis.memory.api.packing.PackingStrategy.values()) {
      var text =
          ContextAssembler.builder()
              .header("Recalled:")
              .strategy(strategy)
              .build()
              .assemble(List.of(derived, successor), "")
              .text();
      assertThat(text)
          .as(strategy.name())
          .contains(
              "Serve reports from the replica. [derived from retired s; its current version: s2]")
          .contains("The replica lags an hour. [current version of s, a retired source of d]")
          .doesNotContain("historical");
    }
  }

  @Test
  void idsContainingEqualsRenderWholeAndPairByPosition() {
    var derived =
        MemoryRecord.create(
            "d/x=y--1",
            S,
            MemoryType.SEMANTIC,
            "A summary.",
            Map.of(
                "staleSourceRetired", "s/a=b--1,s/c=d--2",
                "staleSourceCurrent", "s/a=b--9,s/c=d--8"),
            T0);
    var successor =
        MemoryRecord.create(
            "s/a=b--9",
            S,
            MemoryType.SEMANTIC,
            "A correction.",
            Map.of("currentVersionOfSource", "s/a=b--1", "currentVersionOfSourceFor", "d/x=y--1"),
            T0);

    assertThat(ContextAssembler.currentVersionNote(derived))
        .isEqualTo(
            " [derived from retired s/a=b--1; its current version: s/a=b--9]"
                + " [derived from retired s/c=d--2; its current version: s/c=d--8]");
    assertThat(ContextAssembler.currentVersionNote(successor))
        .isEqualTo(" [current version of s/a=b--1, a retired source of d/x=y--1]");
    assertThat(ContextAssembler.appendedFor(successor)).containsExactly("d/x=y--1");
    assertThat(ContextAssembler.appendedCorrectedSource(successor)).isTrue();
  }

  @Test
  void pairedMarksThatCannotBePairedRenderNothing() {
    var unequal =
        MemoryRecord.create(
            "d",
            S,
            MemoryType.SEMANTIC,
            "A summary.",
            Map.of("staleSourceRetired", "s1,s2", "staleSourceCurrent", "c1"),
            T0);
    var alone =
        MemoryRecord.create(
            "c",
            S,
            MemoryType.SEMANTIC,
            "A correction.",
            Map.of("currentVersionOfSource", "s1"),
            T0);

    assertThat(ContextAssembler.currentVersionNote(unequal)).isEmpty();
    assertThat(ContextAssembler.currentVersionNote(alone)).isEmpty();
    assertThat(ContextAssembler.appendedFor(alone)).isEmpty();
  }

  @Test
  void anUnmarkedRecordRendersAsBefore() {
    var packed =
        ContextAssembler.builder().header("Recalled:").build().assemble(List.of(UNMARKED), "");

    assertThat(packed.text()).isEqualTo("Recalled:\n- Jordan works at Acme.");
  }

  @Test
  void underABudgetTheHistoricalRecordIsKeptAndTheCurrentOneOnlyIfItFits() {
    var alone =
        ContextAssembler.builder()
            .header("Recalled:")
            .estimator(PER_CHAR)
            .build()
            .assemble(List.of(HISTORICAL), "")
            .text()
            .length();
    // Room for the historical record, its mark and the footer, not for the current record.
    var assembler =
        ContextAssembler.builder()
            .header("Recalled:")
            .estimator(PER_CHAR)
            .budgetTokens(alone + 50)
            .build();

    var packed = assembler.assemble(List.of(HISTORICAL, CURRENT), "");

    assertThat(packed.included().stream().map(MemoryRecord::id)).containsExactly("h");
    assertThat(packed.dropped().stream().map(MemoryRecord::id)).containsExactly("c");
    assertThat(packed.text())
        .contains("[historical; current version: c]")
        .contains("[current version not included: c]");

    var roomy =
        ContextAssembler.builder()
            .header("Recalled:")
            .estimator(PER_CHAR)
            .budgetTokens(1000)
            .build()
            .assemble(List.of(HISTORICAL, CURRENT), "");
    assertThat(roomy.included().stream().map(MemoryRecord::id)).containsExactly("h", "c");
    assertThat(roomy.text()).doesNotContain("current version not included");
  }

  @Test
  void missingCorrectionsAreScopedAndRenderedInBothStrategies() {
    var elsewhere =
        MemoryRecord.create(
            "c",
            MemoryScope.of("other", "user"),
            MemoryType.SEMANTIC,
            "A different record.",
            Map.of(),
            T0);
    for (var strategy : com.integrallis.memory.api.packing.PackingStrategy.values()) {
      var packed =
          ContextAssembler.builder()
              .strategy(strategy)
              .build()
              .assemble(List.of(HISTORICAL, elsewhere), "");
      assertThat(packed.text()).contains("[current version not included: c]");
    }
  }

  @Test
  void derivedRecordsNameOnlyMissingSourceCorrections() {
    var derived =
        MemoryRecord.create(
            "d",
            S,
            MemoryType.SEMANTIC,
            "Summary.",
            Map.of(
                MemoryStore.STALE_SOURCE_RETIRED_KEY,
                "s1,s2",
                MemoryStore.STALE_SOURCE_CURRENT_KEY,
                "c,c2"),
            T0);
    var packed = ContextAssembler.builder().build().assemble(List.of(derived, CURRENT), "");
    assertThat(packed.text())
        .contains("[current version not included: c2]")
        .doesNotContain("[current version not included: c]");
  }
}
