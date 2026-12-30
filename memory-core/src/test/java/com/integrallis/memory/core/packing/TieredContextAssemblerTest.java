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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.ContextTiers;
import com.integrallis.memory.api.packing.StoredContextSummary;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TieredContextAssemblerTest {
  private static MemoryRecord record(String id, String text, Map<String, String> metadata) {
    return MemoryRecord.create(
        id, MemoryScope.of("acme", "jordan"), "semantic", text, metadata, Instant.EPOCH);
  }

  @Test
  void fullSummaryAndPointerAreIndependentObservableChoices() {
    var original = record("r", "A very long source. ".repeat(100), Map.of());
    var summary =
        new StoredContextSummary(
            "Short summary",
            StoredContextSummary.sourceHash(original.content()),
            "published/model",
            "prompt-v1");
    var record = record(original.id(), original.content(), summary.metadata());
    var summarized =
        new TieredContextAssembler(new ContextTiers(true, true, true, true), 500, String::length)
            .assemble(List.of(record), Set.of(), "");
    assertThat(summarized.entries())
        .singleElement()
        .satisfies(e -> assertThat(e.tier()).isEqualTo("summary"));
    assertThat(summarized.text()).contains("derived summary", "published/model", "prompt-v1");
    var pointed =
        new TieredContextAssembler(new ContextTiers(true, false, true, true), 500, String::length)
            .assemble(List.of(record), Set.of(), "");
    assertThat(pointed.entries())
        .singleElement()
        .satisfies(e -> assertThat(e.tier()).isEqualTo("pointer"));
    var fullOnly =
        new TieredContextAssembler(new ContextTiers(true, false, false, true), 500, String::length)
            .assemble(List.of(record), Set.of(), "");
    assertThat(fullOnly.entries()).isEmpty();
  }

  @Test
  void editedSourcesCannotServeAnOldSummaryAndRequiredRecordsNeverDegrade() {
    var original = record("r", "old ".repeat(200), Map.of());
    var metadata =
        new StoredContextSummary(
                "Old summary", StoredContextSummary.sourceHash(original.content()), "m", "p")
            .metadata();
    var changed = record("r", "changed ".repeat(200), metadata);
    var packer =
        new TieredContextAssembler(new ContextTiers(true, true, true, true), 500, String::length);
    assertThat(packer.assemble(List.of(changed), Set.of(), "").entries())
        .singleElement()
        .satisfies(e -> assertThat(e.tier()).isEqualTo("pointer"));
    assertThatThrownBy(() -> packer.assemble(List.of(changed), Set.of("r"), ""))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void exactRenderedBudgetIncludesMarkersAndRequiredEntriesComeFirst() {
    var high = record("high", "higher ranked", Map.of());
    var required = record("required", "mandatory", Map.of());
    var result =
        new TieredContextAssembler(new ContextTiers(true, true, true, true), 500, String::length)
            .assemble(List.of(high, required), Set.of("required"), "");
    assertThat(result.entries().getFirst().id()).isEqualTo("required");
    assertThat(result.tokensUsed()).isEqualTo(result.text().length()).isLessThanOrEqualTo(500);
    assertThatThrownBy(
            () ->
                new TieredContextAssembler(
                        new ContextTiers(true, true, true, true), 500, String::length)
                    .assemble(List.of(high), Set.of("unknown"), ""))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void expansionHandleIsInsideTheRenderedBudget() {
    var result =
        new TieredContextAssembler(new ContextTiers(true, false, true, true), 500, String::length)
            .assemble(
                List.of(record("r", "long ".repeat(400), Map.of())),
                Set.of(),
                "11111111-1111-4111-8111-111111111111");
    assertThat(result.text()).contains("11111111-1111-4111-8111-111111111111");
    assertThat(result.tokensUsed()).isEqualTo(result.text().length()).isLessThanOrEqualTo(500);
  }

  @Test
  void fullComputedValuesKeepTheirAttestationButDerivedSummariesDoNotClaimIt() {
    var full = record("n", "Total is 42", Map.of("attestation.computation", "sum"));
    var packer =
        new TieredContextAssembler(new ContextTiers(true, true, true, false), 500, String::length);
    assertThat(packer.assemble(List.of(full), Set.of(), "").text()).contains("[attested: sum]");
    var body = "Long computation trace ".repeat(200);
    var metadata =
        new java.util.HashMap<>(
            new StoredContextSummary(
                    "Trace summary", StoredContextSummary.sourceHash(body), "m", "p")
                .metadata());
    metadata.put("attestation.computation", "sum");
    assertThat(packer.assemble(List.of(record("n", body, metadata)), Set.of(), "").text())
        .contains("derived summary")
        .doesNotContain("[attested");
  }

  @Test
  void aPointerToTheCorrectionDoesNotMasqueradeAsDeliveringItsFullText() {
    var old =
        record(
            "old",
            "Former route",
            Map.of(com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_KEY, "current"));
    var correction = record("current", "New route details ".repeat(100), Map.of());
    var result =
        new TieredContextAssembler(new ContextTiers(true, false, true, false), 500, String::length)
            .assemble(List.of(old, correction), Set.of(), "");
    assertThat(result.text()).contains("current version not included: current", "[pointer]");
    assertThat(result.tokensUsed()).isEqualTo(result.text().length()).isLessThanOrEqualTo(500);
    var complete =
        new TieredContextAssembler(new ContextTiers(true, false, true, false), 5000, String::length)
            .assemble(List.of(old, correction), Set.of(), "");
    assertThat(complete.text()).doesNotContain("current version not included:");
  }
}
