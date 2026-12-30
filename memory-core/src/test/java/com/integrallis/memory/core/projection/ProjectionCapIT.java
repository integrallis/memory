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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

  /**
   * Fewer entries than the cap can still be too many bytes: 190 entries of about 180 bytes each are
   * past 25,000, so MEMORY.md overflows within the byte ceiling though the cap is 200 (review of
   * #695).
   */
  @Test
  void theByteCeilingBindsBelowTheEntryCap() {
    var records = new java.util.ArrayList<MemoryRecord>();
    for (var i = 0; i < 190; i++) {
      records.add(r(String.format("n%03d", i), String.format("Note %03d: %s", i, "x".repeat(140))));
    }
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(200));
    var memory = tree.get("MEMORY.md");
    assertThat(memory.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(ProjectionPolicy.INDEX_MAX_BYTES);
    assertThat(memory).contains("[More memories](MORE-0.md)");
  }

  /**
   * Short entries hit the line ceiling first: 300 one-word entries fit 25,000 bytes easily, so the
   * 200 lines are what holds MEMORY.md back, and the overflow line says how many it left out.
   */
  @ParameterizedTest
  @ValueSource(ints = {300, Integer.MAX_VALUE})
  void theLineCeilingBindsAndTheOverflowLineCountsWhatIsLeftOut(int cap) {
    var records = new java.util.ArrayList<MemoryRecord>();
    for (var i = 0; i < 300; i++) {
      records.add(r(String.format("n%03d", i), "x"));
    }
    var tree = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(cap));
    var memory = tree.get("MEMORY.md");
    assertThat(memory.chars().filter(c -> c == '\n').count())
        .isEqualTo(ProjectionPolicy.INDEX_MAX_LINES);
    var listed = memory.lines().filter(line -> line.startsWith("- [n")).count();
    assertThat(memory).contains("— " + (300 - listed) + " more not listed here");
    var paged =
        tree.entrySet().stream()
            .filter(e -> e.getKey().startsWith("MORE-"))
            .mapToLong(e -> e.getValue().lines().filter(line -> line.startsWith("- [n")).count())
            .sum();
    assertThat(listed + paged).isEqualTo(300);
  }

  /**
   * A record named like an overflow page, in any case, gets a hashed file name (review of #695).
   */
  @Test
  void aRecordNamedLikeAnOverflowPageGetsAHashedFileName() {
    assertThat(Projection.fileStem("more-0")).startsWith("m-");
    assertThat(Projection.fileStem("more-12")).startsWith("m-");
    assertThat(Projection.fileStem("more")).isEqualTo("more");
    assertThat(Projection.fileStem("more-notes")).isEqualTo("more-notes");
  }

  @Test
  void exactBudgetIncludesNavigationAndRetainsEveryOverflowRecord() {
    var records = new java.util.ArrayList<MemoryRecord>();
    for (int i = 0; i < 50; i++) records.add(r("n" + i, "旅行🌵 " + "long text ".repeat(20)));
    // Functional counter: UTF-8 bytes, not a claim about a real model's tokenization.
    var budget =
        new ProjectionPolicy.TokenBudget(
            1000,
            "fixture:utf8",
            text -> text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
    var policy =
        new ProjectionPolicy(50, ProjectionPolicy.Selector.MOST_RECENT, Optional.of(budget));
    var tree = Projection.renderTree(records, Optional.empty(), policy);
    assertThat(tree.get("MEMORY.md").getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(1000);
    assertThat(tree.get("MEMORY.md")).contains("[More memories](MORE-0.md)");
    var listings =
        tree.entrySet().stream()
            .filter(e -> e.getKey().equals("MEMORY.md") || e.getKey().startsWith("MORE-"))
            .flatMap(e -> e.getValue().lines())
            .filter(line -> line.startsWith("- [n"))
            .toList();
    assertThat(listings).hasSize(50).doesNotHaveDuplicates();
    for (var record : records) assertThat(tree).containsKey(record.id() + ".md");
  }

  @Test
  void tokenOnlyBudgetPagesWithoutAnEntryCap() {
    var records =
        java.util.stream.IntStream.range(0, 450).mapToObj(i -> r("n" + i, "Entry " + i)).toList();
    var policy =
        new ProjectionPolicy(
            0,
            ProjectionPolicy.Selector.BY_ID,
            Optional.of(new ProjectionPolicy.TokenBudget(600, "fixture:chars", String::length)));
    var tree = Projection.renderTree(records, Optional.empty(), policy);
    assertThat(tree.get("MEMORY.md").length()).isLessThanOrEqualTo(600);
    assertThat(tree).containsKeys("MORE-0.md", "MORE-1.md", "MORE-2.md", "n449.md");
  }

  @Test
  void tooSmallBudgetAndNegativeCounterRefuseEvenAnEmptyIndex() {
    for (var counter :
        java.util.List.<java.util.function.ToIntFunction<String>>of(
            String::length, ignored -> -1)) {
      var policy =
          new ProjectionPolicy(
              1,
              ProjectionPolicy.Selector.BY_ID,
              Optional.of(new ProjectionPolicy.TokenBudget(1, "fixture:invalid", counter)));
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> Projection.renderTree(List.of(), Optional.empty(), policy))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void prefixSearchDoesNotAssumeTokenCountsAreMonotonic() {
    var records = List.of(r("a", "Alpha"), r("b", "Beta"), r("c", "Gamma"));
    var counter =
        (java.util.function.ToIntFunction<String>)
            text -> text.contains("Gamma") ? 500 : text.contains("Beta") ? 100 : 300;
    var policy =
        new ProjectionPolicy(
            3,
            ProjectionPolicy.Selector.BY_ID,
            Optional.of(new ProjectionPolicy.TokenBudget(200, "fixture:nonmonotonic", counter)));
    var tree = Projection.renderTree(records, Optional.empty(), policy);
    assertThat(tree.get("MEMORY.md")).contains("Alpha", "Beta").doesNotContain("Gamma");
    assertThat(tree.get("MORE-0.md")).contains("Gamma");
  }

  @Test
  void failedCountingDoesNotModifyAnExistingProjection(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    var records = List.of(r("a", "Alpha"));
    Projection.render(
        dir,
        java.util.Set.of(),
        records,
        Optional.empty(),
        Optional.empty(),
        ProjectionPolicy.unlimited(),
        null);
    var before = java.nio.file.Files.readString(dir.resolve("MEMORY.md"));
    var policy =
        new ProjectionPolicy(
            1,
            ProjectionPolicy.Selector.BY_ID,
            Optional.of(
                new ProjectionPolicy.TokenBudget(
                    100,
                    "fixture:failing",
                    text -> {
                      throw new IllegalStateException("tokenizer unavailable");
                    })));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                Projection.render(
                    dir,
                    java.util.Set.of(),
                    List.of(r("b", "Beta")),
                    Optional.empty(),
                    Optional.empty(),
                    policy,
                    null))
        .hasMessage("tokenizer unavailable");
    assertThat(java.nio.file.Files.readString(dir.resolve("MEMORY.md"))).isEqualTo(before);
    assertThat(java.nio.file.Files.exists(dir.resolve("a.md"))).isTrue();
    assertThat(java.nio.file.Files.exists(dir.resolve("b.md"))).isFalse();
  }

  private static MemoryRecord r(String id, String text) {
    return MemoryRecord.create(
        id, MemoryScope.of("tenant", "user"), MemoryType.SEMANTIC, text, Map.of(), T0);
  }
}
