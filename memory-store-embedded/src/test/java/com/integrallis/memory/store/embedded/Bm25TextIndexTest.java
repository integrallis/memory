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
package com.integrallis.memory.store.embedded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Specification for {@link Bm25TextIndex}. */
class Bm25TextIndexTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");

  private Bm25TextIndex index;

  @BeforeEach
  void setUp() {
    index = new Bm25TextIndex();
  }

  @AfterEach
  void tearDown() {
    index.close();
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private void add(String id, String content) {
    index.index(record(id, content));
  }

  private static List<String> ids(List<ScoredId> hits) {
    return hits.stream().map(ScoredId::id).toList();
  }

  // --- the reason this exists alongside vector search -----------------------

  @Test
  void findsAnExactTokenThatMeaningWouldMiss() {
    add("policy", "refunds are available for thirty days after purchase");
    add("order", "order SKU-99042 shipped to the Denver warehouse");

    // An identifier has no useful meaning to embed; it either matches or it does not.
    assertThat(ids(index.search("SKU-99042", 10))).containsExactly("order");
  }

  @Test
  void matchingIsCaseInsensitiveAndIgnoresPunctuation() {
    add("m1", "Refunds: available for 30 days.");

    assertThat(ids(index.search("refunds", 10))).containsExactly("m1");
    assertThat(ids(index.search("REFUNDS", 10))).containsExactly("m1");
  }

  // --- ranking --------------------------------------------------------------

  @Test
  void rarerTermsCountForMoreThanCommonOnes() {
    add("m1", "the quick brown fox");
    add("m2", "the lazy brown dog");
    add("m3", "the sleepy brown cat");

    // "fox" appears once; "brown" appears everywhere and so discriminates nothing.
    assertThat(ids(index.search("brown fox", 10))).startsWith("m1");
  }

  @Test
  void aTermAppearingInEveryDocumentDoesNotDecideTheRanking() {
    add("m1", "shared term alpha");
    add("m2", "shared term beta");

    // Both contain "shared"; neither is preferred, so the tie breaks on identifier.
    assertThat(ids(index.search("shared", 10))).containsExactly("m1", "m2");
  }

  @Test
  void repeatedTermsRankHigherButWithDiminishingReturns() {
    add("once", "refund");
    add("twice", "refund refund");
    add("many", "refund refund refund refund refund refund refund refund");

    var scores = index.search("refund", 10);
    var byId =
        scores.stream().collect(java.util.stream.Collectors.toMap(ScoredId::id, ScoredId::score));

    assertThat(byId.get("twice")).isGreaterThan(byId.get("once"));
    // Saturation: the eighth occurrence adds far less than the second.
    var firstStep = byId.get("twice") - byId.get("once");
    var laterStep = byId.get("many") - byId.get("twice");
    assertThat(laterStep).isLessThan(firstStep * 6);
  }

  @Test
  void shorterDocumentsAreNotDrownedOutByLongerOnes() {
    add("short", "refund policy");
    add("long", "refund policy " + "unrelated filler text ".repeat(30));

    // Length normalisation: a concise match beats the same match buried in noise.
    assertThat(ids(index.search("refund policy", 10))).startsWith("short");
  }

  @Test
  void search_isDeterministicForEqualScores() {
    add("b", "identical text");
    add("a", "identical text");

    assertThat(ids(index.search("identical", 10))).containsExactly("a", "b");
  }

  // --- lifecycle ------------------------------------------------------------

  @Test
  void index_replacesAnExistingEntry() {
    add("m1", "original wording");
    add("m1", "replacement wording");

    assertThat(index.size()).isEqualTo(1);
    assertThat(index.search("original", 10)).isEmpty();
    assertThat(ids(index.search("replacement", 10))).containsExactly("m1");
  }

  @Test
  void delete_removesTheEntryAndItsTerms() {
    add("m1", "vanishing text");

    assertThat(index.delete(SCOPE, "m1")).isTrue();

    assertThat(index.search("vanishing", 10)).isEmpty();
    assertThat(index.contains(SCOPE, "m1")).isFalse();
    assertThat(index.size()).isZero();
  }

  @Test
  void delete_reportsFalseForAnUnknownId() {
    assertThat(index.delete(SCOPE, "missing")).isFalse();
  }

  @Test
  void clear_emptiesTheIndex() {
    add("m1", "text");

    index.clear();

    assertThat(index.size()).isZero();
    assertThat(index.search("text", 10)).isEmpty();
  }

  @Test
  void commit_returnsAnAdvancingGeneration() {
    assertThat(index.commit().generation()).isLessThan(index.commit().generation());
  }

  // --- filtering (must agree with MemoryFilter.matches) ---------------------

  @Test
  void search_appliesTheFilter() {
    index.index(MemoryRecord.create("s", SCOPE, MemoryType.SEMANTIC, "shared word", Map.of(), T0));
    index.index(MemoryRecord.create("e", SCOPE, MemoryType.EPISODIC, "shared word", Map.of(), T0));

    assertThat(ids(index.search("shared", 10, MemoryFilter.any().withTypeIds("episodic"))))
        .containsExactly("e");
  }

  @Test
  void search_honoursTheValidityFilter() {
    index.index(record("m1", "denver").invalidate(T1));

    assertThat(ids(index.search("denver", 10, MemoryFilter.any().validAt(T0))))
        .containsExactly("m1");
    assertThat(index.search("denver", 10, MemoryFilter.any().validAt(T2))).isEmpty();
  }

  @Test
  void search_fillsKFromMatchingMemoriesOnly() {
    index.index(MemoryRecord.create("excluded", SCOPE, MemoryType.EPISODIC, "term", Map.of(), T0));
    index.index(MemoryRecord.create("included", SCOPE, MemoryType.SEMANTIC, "term", Map.of(), T0));

    assertThat(ids(index.search("term", 1, MemoryFilter.any().withTypeIds("semantic"))))
        .containsExactly("included");
  }

  // --- pluggable tokenization ----------------------------------------------

  @Test
  void aCustomTokenizerChangesWhatMatches() {
    // Character bigrams — the standard remedy for languages the default cannot segment.
    var bigrams =
        new Bm25TextIndex(
            (String text) -> {
              var terms = new java.util.ArrayList<String>();
              var normalised = text.toLowerCase(java.util.Locale.ROOT);
              for (var i = 0; i + 1 < normalised.length(); i++) {
                terms.add(normalised.substring(i, i + 2));
              }
              return terms;
            });
    bigrams.index(record("m1", "中文句子"));

    // The default cannot find a substring of unsegmented Chinese; bigrams can.
    add("m1", "中文句子");
    assertThat(index.search("句子", 10)).isEmpty();
    assertThat(ids(bigrams.search("句子", 10))).containsExactly("m1");
    bigrams.close();
  }

  @Test
  void theDefaultTokenizerKeepsDecimalsWhole() {
    add("m1", "the value is 3.14");

    // Splitting on non-alphanumerics would index "3" and "14" and match neither.
    assertThat(ids(index.search("3.14", 10))).containsExactly("m1");
  }

  // --- edges and invariants -------------------------------------------------

  @Test
  void search_onAnEmptyIndexReturnsNothing() {
    assertThat(index.search("anything", 10)).isEmpty();
  }

  @Test
  void search_withNoMatchingTermReturnsNothing() {
    add("m1", "refund policy");

    assertThat(index.search("unrelated", 10)).isEmpty();
  }

  @Test
  void search_withAQueryOfOnlyPunctuationReturnsNothing() {
    add("m1", "refund policy");

    assertThat(index.search("  ... !! ", 10)).isEmpty();
  }

  @Test
  void search_honoursK() {
    add("m1", "term");
    add("m2", "term");
    add("m3", "term");

    assertThat(index.search("term", 2)).hasSize(2);
  }

  @Test
  void search_rejectsANonPositiveK() {
    assertThatIllegalArgumentException().isThrownBy(() -> index.search("term", 0));
  }

  @Test
  void operations_rejectNulls() {
    assertThatNullPointerException().isThrownBy(() -> index.index(null));
    assertThatNullPointerException().isThrownBy(() -> index.search(null, 1));
    assertThatNullPointerException().isThrownBy(() -> index.search("q", 1, null));
    assertThatNullPointerException().isThrownBy(() -> index.delete(SCOPE, null));
    assertThatNullPointerException().isThrownBy(() -> index.delete(null, "m1"));
  }

  // --- one id in two segments (#500) -----------------------------------------

  private static final MemoryScope OTHER = MemoryScope.of("globex", "jordan");

  @Test
  void theSameIdInTwoSegmentsIsTwoEntriesAndADeleteRemovesOnlyOne() {
    index.index(
        MemoryRecord.create("x", SCOPE, MemoryType.SEMANTIC, "acme ships monday", Map.of(), T0));
    index.index(
        MemoryRecord.create("x", OTHER, MemoryType.SEMANTIC, "globex ships friday", Map.of(), T0));

    assertThat(index.size()).isEqualTo(2);
    assertThat(index.contains(SCOPE, "x")).isTrue();
    assertThat(index.contains(OTHER, "x")).isTrue();
    assertThat(ids(index.search("monday", 10, MemoryFilter.any().inScope(SCOPE))))
        .containsExactly("x");
    assertThat(ids(index.search("friday", 10, MemoryFilter.any().inScope(OTHER))))
        .containsExactly("x");

    assertThat(index.delete(SCOPE, "x")).isTrue();

    assertThat(index.contains(SCOPE, "x")).isFalse();
    assertThat(index.contains(OTHER, "x")).isTrue();
    assertThat(index.search("monday", 10, MemoryFilter.any().inScope(SCOPE))).isEmpty();
    assertThat(ids(index.search("friday", 10, MemoryFilter.any().inScope(OTHER))))
        .containsExactly("x");
  }
}
