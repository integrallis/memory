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
package com.integrallis.memory.core.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** #135: MEMORY.md is capped, overflow pages generated, every concept stays linked. */
class ProjectionCapIT {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @Test
  void unlimitedPolicyPutsEveryRecordInMemoryIndex() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.unlimited());
    var memory = tree.get("MEMORY.md");
    assertThat(memory).contains("Alpha").contains("Beta").contains("Gamma");
    assertThat(tree).doesNotContainKey("MORE-0.md");
  }

  @Test
  void cappedPolicyLimitsMemoryIndex() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(2));
    var memory = tree.get("MEMORY.md");
    assertThat(memory).contains("Alpha").contains("Beta");
    assertThat(memory).doesNotContain("Gamma");
  }

  @Test
  void cappedPolicyGeneratesOverflowPage() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(2));
    assertThat(tree).containsKey("MORE-0.md");
    var more = tree.get("MORE-0.md");
    assertThat(more).contains("Gamma");
  }

  @Test
  void memoryIndexLinksToOverflowPage() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(2));
    var memory = tree.get("MEMORY.md");
    assertThat(memory).contains("[More memories](MORE-0.md)");
  }

  @Test
  void everyConceptFileIsStillPresent() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(1));
    assertThat(tree).containsKeys("a.md", "b.md", "c.md");
  }

  @Test
  void morePageLinksToNextWhenMultiplePages() {
    var records = List.of(r("a", "A"), r("b", "B"), r("c", "C"), r("d", "D"), r("e", "E"));
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(2));
    assertThat(tree).containsKeys("MORE-0.md", "MORE-1.md");
    assertThat(tree.get("MORE-0.md")).contains("[Next page](MORE-1.md)");
    assertThat(tree.get("MORE-1.md")).contains("[Previous page](MORE-0.md)");
  }

  @Test
  void mostRecentSelectorOrdersByValidFromDescending() {
    var r1 =
        MemoryRecord.create(
            "a", MemoryScope.of("t", "s"), MemoryType.SEMANTIC, "Old", Map.of(), T0);
    var r2 =
        MemoryRecord.create(
            "b",
            MemoryScope.of("t", "s"),
            MemoryType.SEMANTIC,
            "New",
            Map.of(),
            T0.plusSeconds(10));
    var tree = Projection.renderTree(List.of(r1, r2), Optional.empty(), ProjectionPolicy.capped(1));
    var memory = tree.get("MEMORY.md");
    // MOST_RECENT keeps the newest first, so r2 ("New") should be in MEMORY.md
    assertThat(memory).contains("New");
    assertThat(memory).doesNotContain("Old");
  }

  private static MemoryRecord r(String id, String text) {
    return MemoryRecord.create(
        id, MemoryScope.of("tenant", "user"), MemoryType.SEMANTIC, text, Map.of(), T0);
  }
}
