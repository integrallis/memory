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

import com.integrallis.memory.api.packing.TieredContext;
import java.util.List;
import org.junit.jupiter.api.Test;

class TieredContextCoverageTest {
  @Test
  void everyArmTraversesTheFacadeAndRealExpansionCatalog() throws Exception {
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    String text = "Heading\n" + "source ".repeat(2000);
    var record =
        java.util.Map.of(
            "id",
            "long",
            "text",
            text,
            "at",
            "2026-01-01T00:00:00Z",
            "summary",
            "brief source",
            "sourceHash",
            TieredContextCoverage.hash(text),
            "model",
            "fixture",
            "prompt",
            "v1");
    var unit = json.valueToTree(java.util.Map.of("records", List.of(record)));
    var scope = com.integrallis.memory.api.model.MemoryScope.of("tier-bench", "fixture");
    var who = com.integrallis.memory.api.security.Principal.user("fixture", "tier-bench");
    var clock =
        java.time.Clock.fixed(
            java.time.Instant.parse("2026-01-01T00:00:00Z"), java.time.ZoneOffset.UTC);
    var arms = TieredContextCoverage.arms(unit, scope, clock);
    try {
      var ranked =
          arms.getFirst()
              .memory()
              .recall(
                  who,
                  scope,
                  "source",
                  100,
                  com.integrallis.memory.api.query.MemoryFilter.any(),
                  false);
      assertThat(ranked).hasSize(1);
      for (var arm : arms) {
        var observed = TieredContextCoverage.observation(arm, scope, who, ranked, String::length);
        var result = json.valueToTree(observed);
        boolean derivative = !arm.name().startsWith("full");
        assertThat(result.path("entries").size()).isEqualTo(derivative ? 1 : 0);
        if (derivative)
          assertThat(result.path("entries").get(0).path("tier").asText()).isEqualTo("summary");
        boolean expanded = derivative && arm.name().endsWith("+expand");
        assertThat(result.path("expansions").size()).isEqualTo(expanded ? 1 : 0);
        if (expanded) {
          assertThat(result.path("expansions").get(0).path("sourceHash").asText())
              .isEqualTo(TieredContextCoverage.hash(text));
          assertThat(result.path("expansionTokens").asInt()).isGreaterThan(arm.budget());
        }
      }
    } finally {
      arms.forEach(TieredContextCoverage.Arm::close);
    }
  }

  @Test
  void expansionPolicyUsesPresentedOrderAndNeverGoldOrFullRecords() {
    var context =
        new TieredContext(
            "",
            512,
            0,
            List.of(
                new TieredContext.Entry("full", "full", false),
                new TieredContext.Entry("one", "pointer", false),
                new TieredContext.Entry("two", "summary", false),
                new TieredContext.Entry("three", "pointer", false),
                new TieredContext.Entry("four", "summary", false)),
            List.of());
    assertThat(TieredContextCoverage.expansionIds(context, true))
        .containsExactly("one", "two", "three");
    assertThat(TieredContextCoverage.expansionIds(context, false)).isEmpty();
  }

  @Test
  void digestUsesAllSha256Bytes() {
    assertThat(TieredContextCoverage.hash("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }
}
