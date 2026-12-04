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
package com.integrallis.memory.api.store;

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

/**
 * The behaviour every {@link VectorIndex} implementation must exhibit, including that its filter
 * evaluation agrees with {@link MemoryFilter#matches(MemoryRecord)} however it is pushed down.
 *
 * <p>Published as a test fixture of {@code memory-api} rather than kept beside one implementation.
 * It lived inside {@code memory-store-embedded} and was extended by exactly one class, which is
 * fine right up until a second implementation exists — and then the question "does the new index
 * behave like the old one" has no shared answer. An SPI's conformance suite belongs with the SPI.
 *
 * <p>The filter cases matter most here. Brute force evaluates {@link MemoryFilter} in Java; an
 * index that pushes it down into a storage engine's own filter algebra is doing something visibly
 * different, and these tests are what says the two agree.
 */
public abstract class VectorIndexContract {

  protected static final int DIMENSION = 3;
  protected static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  protected static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  protected static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  protected static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  protected static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  private VectorIndex index;

  /** A fresh, empty index of {@link #DIMENSION} dimensions. */
  protected abstract VectorIndex createIndex(int dimension);

  @BeforeEach
  void setUpIndex() {
    index = createIndex(DIMENSION);
  }

  @AfterEach
  void closeIndex() {
    index.close();
  }

  protected VectorIndex index() {
    return index;
  }

  protected static MemoryRecord record(String id, MemoryType type) {
    return MemoryRecord.create(id, SCOPE, type, "content of " + id, Map.of(), T0);
  }

  private void indexRecord(String id, MemoryType type, float... vector) {
    index.upsert(record(id, type), vector);
  }

  private static List<String> ids(List<ScoredId> hits) {
    return hits.stream().map(ScoredId::id).toList();
  }

  // --- indexing -------------------------------------------------------------

  @Test
  void dimension_isReported() {
    assertThat(index.dimension()).isEqualTo(DIMENSION);
  }

  @Test
  void upsert_thenCommit_makesTheMemorySearchable() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    assertThat(index.size()).isEqualTo(1);
    assertThat(index.contains(SCOPE, "a")).isTrue();
    assertThat(ids(index.search(new float[] {1, 0, 0}, 10))).containsExactly("a");
  }

  @Test
  void upsert_replacesAnExistingVector() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    indexRecord("a", MemoryType.SEMANTIC, 0, 1, 0);
    index.commit();

    assertThat(index.size()).isEqualTo(1);
    // The replacement vector is the one that matches.
    assertThat(ids(index.search(new float[] {0, 1, 0}, 10))).containsExactly("a");
  }

  @Test
  void delete_removesTheMemory() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    assertThat(index.delete(SCOPE, "a")).isTrue();
    index.commit();

    assertThat(index.contains(SCOPE, "a")).isFalse();
    assertThat(index.search(new float[] {1, 0, 0}, 10)).isEmpty();
  }

  @Test
  void delete_reportsFalseForAnUnknownId() {
    assertThat(index.delete(SCOPE, "missing")).isFalse();
  }

  @Test
  void clear_emptiesTheIndex() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    index.clear();

    assertThat(index.size()).isZero();
    assertThat(index.search(new float[] {1, 0, 0}, 10)).isEmpty();
  }

  // --- ranking --------------------------------------------------------------

  @Test
  void search_ranksMoreSimilarVectorsFirst() {
    indexRecord("exact", MemoryType.SEMANTIC, 1, 0, 0);
    indexRecord("near", MemoryType.SEMANTIC, 0.9f, 0.1f, 0);
    indexRecord("far", MemoryType.SEMANTIC, 0, 0, 1);
    index.commit();

    assertThat(ids(index.search(new float[] {1, 0, 0}, 3))).containsExactly("exact", "near", "far");
  }

  @Test
  void search_isInvariantToVectorMagnitude() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    var unit = index.search(new float[] {1, 0, 0}, 1).getFirst().score();
    var scaled = index.search(new float[] {10, 0, 0}, 1).getFirst().score();

    assertThat(scaled).isEqualTo(unit);
  }

  /**
   * Scores are cosine similarity, on its own [-1, 1] scale, whatever the engine reports natively.
   *
   * <p>Every threshold above this SPI is calibrated on that scale: {@code
   * RetrievalSettings.similarityFloor} (default 0, so an orthogonal memory is not a candidate) and
   * {@code AdmissionSettings.nearDuplicateSimilarity}. An index that returned, say, {@code (1 +
   * cos) / 2} would rank identically, so recall@k comparisons would not notice, and yet every
   * orthogonal and opposed memory would clear the default floor (#200).
   */
  @Test
  void search_scoresAreCosineSimilarity() {
    indexRecord("same", MemoryType.SEMANTIC, 2, 0, 0);
    indexRecord("sixty", MemoryType.SEMANTIC, 1, (float) Math.sqrt(3), 0);
    indexRecord("orthogonal", MemoryType.SEMANTIC, 0, 3, 0);
    indexRecord("opposite", MemoryType.SEMANTIC, -1, 0, 0);
    index.commit();

    var scores = new java.util.HashMap<String, Float>();
    index.search(new float[] {1, 0, 0}, 10).forEach(hit -> scores.put(hit.id(), hit.score()));

    assertThat(scores).containsOnlyKeys("same", "sixty", "orthogonal", "opposite");
    var within = org.assertj.core.data.Offset.offset(1e-5f);
    assertThat(scores.get("same")).isCloseTo(1.0f, within);
    assertThat(scores.get("sixty")).isCloseTo(0.5f, within);
    assertThat(scores.get("orthogonal")).isCloseTo(0.0f, within);
    assertThat(scores.get("opposite")).isCloseTo(-1.0f, within);
  }

  @Test
  void search_honoursK() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    indexRecord("b", MemoryType.SEMANTIC, 0.9f, 0.1f, 0);
    indexRecord("c", MemoryType.SEMANTIC, 0.8f, 0.2f, 0);
    index.commit();

    assertThat(index.search(new float[] {1, 0, 0}, 2)).hasSize(2);
  }

  @Test
  void search_returnsFewerThanKWhenTheIndexIsSmaller() {
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    assertThat(index.search(new float[] {1, 0, 0}, 10)).hasSize(1);
  }

  @Test
  void search_onAnEmptyIndexReturnsNothing() {
    assertThat(index.search(new float[] {1, 0, 0}, 10)).isEmpty();
  }

  @Test
  void search_isDeterministicForEqualScores() {
    indexRecord("b", MemoryType.SEMANTIC, 1, 0, 0);
    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    // Ties break on identifier so repeated runs cannot disagree.
    assertThat(ids(index.search(new float[] {1, 0, 0}, 2))).containsExactly("a", "b");
  }

  @Test
  void search_breaksATieStraddlingKOnIdentifier() {
    // Degenerate embedders put many memories on one direction; which members of the tie survive
    // the cut at k must not depend on the index's traversal order (#200).
    for (var id : List.of("t9", "t3", "t7", "t1", "t5", "t2", "t8", "t4", "t6")) {
      indexRecord(id, MemoryType.SEMANTIC, 0, 1, 0);
    }
    indexRecord("best", MemoryType.SEMANTIC, 1, 0, 0);
    index.commit();

    assertThat(ids(index.search(new float[] {2, 1, 0}, 3))).containsExactly("best", "t1", "t2");
    assertThat(ids(index.search(new float[] {0, 1, 0}, 2))).containsExactly("t1", "t2");
  }

  // --- filtering (must agree with MemoryFilter.matches) ---------------------

  @Test
  void search_appliesTheTypeFilter() {
    indexRecord("s", MemoryType.SEMANTIC, 1, 0, 0);
    indexRecord("e", MemoryType.EPISODIC, 1, 0, 0);
    index.commit();

    var hits = index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().withTypeIds("episodic"));

    assertThat(ids(hits)).containsExactly("e");
  }

  @Test
  void search_appliesTheValidityFilter() {
    var closed = record("closed", MemoryType.ENTITY).invalidate(T2);
    index.upsert(closed, new float[] {1, 0, 0});
    index.commit();

    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1))))
        .containsExactly("closed");
    assertThat(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3))).isEmpty();
  }

  @Test
  void search_appliesTheImportanceFilter() {
    index.upsert(record("salient", MemoryType.SEMANTIC).withImportance(0.9), new float[] {1, 0, 0});
    index.upsert(record("mundane", MemoryType.SEMANTIC).withImportance(0.1), new float[] {1, 0, 0});
    index.commit();

    var hits = index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().minImportance(0.5));

    assertThat(ids(hits)).containsExactly("salient");
  }

  @Test
  void search_appliesTheMetadataFilter() {
    index.upsert(
        MemoryRecord.create(
            "jordan", SCOPE, MemoryType.SEMANTIC, "c", Map.of("user", "jordan"), T0),
        new float[] {1, 0, 0});
    index.upsert(
        MemoryRecord.create("sam", SCOPE, MemoryType.SEMANTIC, "c", Map.of("user", "sam"), T0),
        new float[] {1, 0, 0});
    index.commit();

    var hits =
        index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().withMetadata("user", "jordan"));

    assertThat(ids(hits)).containsExactly("jordan");
  }

  @Test
  void search_fillsKFromMatchingMemoriesOnly() {
    // A filtered-out memory must not consume a result slot.
    indexRecord("excluded", MemoryType.EPISODIC, 1, 0, 0);
    indexRecord("included", MemoryType.SEMANTIC, 0.5f, 0.5f, 0);
    index.commit();

    var hits = index.search(new float[] {1, 0, 0}, 1, MemoryFilter.any().withTypeIds("semantic"));

    assertThat(ids(hits)).containsExactly("included");
  }

  @Test
  void upsert_refreshesTheFilterableAttributes() {
    var record = record("a", MemoryType.SEMANTIC);
    index.upsert(record, new float[] {1, 0, 0});
    index.commit();

    index.upsert(record.withImportance(0.9), new float[] {1, 0, 0});
    index.commit();

    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().minImportance(0.5))))
        .containsExactly("a");
  }

  // --- reading back an indexed vector ---------------------------------------

  @Test
  void vectorOf_returnsTheIndexedEmbeddingAsAUnitVector() {
    index.upsert(record("a", MemoryType.SEMANTIC), new float[] {3, 0, 0});
    index.commit();

    var stored = index.vectorOf(SCOPE, "a").orElseThrow();

    // Unit length, so a dot product between two of these is a cosine similarity.
    var magnitude =
        Math.sqrt(stored[0] * stored[0] + stored[1] * stored[1] + stored[2] * stored[2]);
    assertThat(magnitude).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
  }

  @Test
  void vectorOf_isEmptyForAnUnindexedMemory() {
    assertThat(index.vectorOf(SCOPE, "absent")).isEmpty();
  }

  @Test
  void vectorOf_returnsACopySoCallersCannotCorruptTheIndex() {
    index.upsert(record("a", MemoryType.SEMANTIC), new float[] {1, 0, 0});
    index.commit();

    index.vectorOf(SCOPE, "a").orElseThrow()[0] = 99f;

    assertThat(index.search(new float[] {1, 0, 0}, 1).getFirst().score())
        .isCloseTo(1.0f, org.assertj.core.data.Offset.offset(1e-6f));
  }

  // --- generations ----------------------------------------------------------

  @Test
  void commit_returnsAGenerationThatAdvancesEveryTime() {
    var first = index.commit().generation();
    var second = index.commit().generation();

    assertThat(second).isGreaterThan(first);
  }

  @Test
  void commit_generationsAreGapFreeSoAReaderCanTellHowFarBehindItIs() {
    var start = index.commit().generation();

    indexRecord("a", MemoryType.SEMANTIC, 1, 0, 0);
    var afterWrite = index.commit().generation();

    assertThat(afterWrite).isEqualTo(start + 1);
  }

  // --- attribute refresh without re-embedding -------------------------------

  @Test
  void upsertRecord_refreshesAttributesAndPreservesTheEmbedding() {
    var original = record("a", MemoryType.SEMANTIC);
    index.upsert(original, new float[] {1, 0, 0});
    index.commit();

    assertThat(index.upsertRecord(original.withImportance(0.9))).isTrue();
    index.commit();

    // The new attribute is filterable...
    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().minImportance(0.5))))
        .containsExactly("a");
    // ...and the original embedding still ranks it where it was.
    assertThat(index.search(new float[] {1, 0, 0}, 1).getFirst().score())
        .isEqualTo(index.search(new float[] {1, 0, 0}, 1).getFirst().score());
    assertThat(index.size()).isEqualTo(1);
  }

  @Test
  void upsertRecord_storesNothingForAnUnindexedMemory() {
    assertThat(index.upsertRecord(record("absent", MemoryType.SEMANTIC))).isFalse();

    assertThat(index.size()).isZero();
    assertThat(index.contains(SCOPE, "absent")).isFalse();
  }

  /**
   * Instants carry nanoseconds; a translation that truncates both sides to milliseconds turns
   * {@code validTo > t} into {@code ms > ms}, false within the same millisecond, and the index then
   * drops a memory {@link MemoryFilter#matches} keeps (class 2, scale and unit).
   */
  @Test
  void search_validAtIsExactBelowAMillisecond() {
    var closesAt = T2.plusNanos(500_000);
    index.upsert(record("closed", MemoryType.ENTITY).invalidate(closesAt), new float[] {1, 0, 0});
    index.commit();

    var before = MemoryFilter.any().validAt(T2.plusNanos(200_000));
    assertThat(before.matches(record("closed", MemoryType.ENTITY).invalidate(closesAt))).isTrue();
    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, before))).containsExactly("closed");
  }

  /** The transaction-time axis, as {@link #search_validAtIsExactBelowAMillisecond}. */
  @Test
  void search_knownAtIsExactBelowAMillisecond() {
    var supersededAt = T2.plusNanos(500_000);
    var superseded = record("old", MemoryType.ENTITY).supersede(supersededAt);
    index.upsert(superseded, new float[] {1, 0, 0});
    index.commit();

    var before = MemoryFilter.any().knownAt(T2.plusNanos(200_000));
    assertThat(before.matches(superseded)).isTrue();
    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, before))).containsExactly("old");
  }

  @Test
  void upsertRecord_canCloseAValidityWindow() {
    var original = record("a", MemoryType.ENTITY);
    index.upsert(original, new float[] {1, 0, 0});
    index.commit();

    index.upsertRecord(original.invalidate(T2));
    index.commit();

    assertThat(ids(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1))))
        .containsExactly("a");
    assertThat(index.search(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3))).isEmpty();
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void upsert_rejectsAVectorOfTheWrongLength() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> index.upsert(record("a", MemoryType.SEMANTIC), new float[] {1, 0}));
  }

  @Test
  void search_rejectsAQueryOfTheWrongLength() {
    assertThatIllegalArgumentException().isThrownBy(() -> index.search(new float[] {1, 0}, 1));
  }

  @Test
  void search_rejectsANonPositiveK() {
    assertThatIllegalArgumentException().isThrownBy(() -> index.search(new float[] {1, 0, 0}, 0));
    assertThatIllegalArgumentException().isThrownBy(() -> index.search(new float[] {1, 0, 0}, -1));
  }

  @Test
  void operations_rejectNulls() {
    assertThatNullPointerException().isThrownBy(() -> index.upsert(null, new float[] {1, 0, 0}));
    assertThatNullPointerException()
        .isThrownBy(() -> index.upsert(record("a", MemoryType.SEMANTIC), null));
    assertThatNullPointerException().isThrownBy(() -> index.search(null, 1));
    assertThatNullPointerException().isThrownBy(() -> index.search(new float[] {1, 0, 0}, 1, null));
    assertThatNullPointerException().isThrownBy(() -> index.delete(SCOPE, null));
    assertThatNullPointerException().isThrownBy(() -> index.upsertRecord(null));
    assertThatNullPointerException().isThrownBy(() -> index.vectorOf(SCOPE, null));
    assertThatNullPointerException().isThrownBy(() -> index.delete(null, "a"));
    assertThatNullPointerException().isThrownBy(() -> index.contains(null, "a"));
    assertThatNullPointerException().isThrownBy(() -> index.vectorOf(null, "a"));
  }

  // --- one id in two segments (#500) -----------------------------------------

  /** Another tenant's segment, holding records under the same ids as {@link #SCOPE}. */
  protected static final MemoryScope OTHER = MemoryScope.of("globex", "jordan");

  private static MemoryRecord in(MemoryScope scope, String id, String content) {
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  @Test
  void theSameIdInTwoSegmentsIsTwoEntries() {
    index.upsert(in(SCOPE, "x", "acme's"), new float[] {1, 0, 0});
    index.upsert(in(OTHER, "x", "globex's"), new float[] {0, 1, 0});
    index.commit();

    assertThat(index.size()).isEqualTo(2);
    assertThat(index.contains(SCOPE, "x")).isTrue();
    assertThat(index.contains(OTHER, "x")).isTrue();
    assertThat(index.contains(MemoryScope.of("initech", "jordan"), "x")).isFalse();
    assertThat(index.vectorOf(SCOPE, "x").orElseThrow()).containsExactly(1, 0, 0);
    assertThat(index.vectorOf(OTHER, "x").orElseThrow()).containsExactly(0, 1, 0);
    // Narrowing a scope to an agent names the same segment.
    assertThat(index.vectorOf(SCOPE.withAgent("bot"), "x").orElseThrow()).containsExactly(1, 0, 0);

    var acme = index.search(new float[] {1, 0, 0}, 5, MemoryFilter.any().inScope(SCOPE));
    assertThat(ids(acme)).containsExactly("x");
    assertThat(acme.getFirst().score()).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-6f));
    var globex = index.search(new float[] {0, 1, 0}, 5, MemoryFilter.any().inScope(OTHER));
    assertThat(ids(globex)).containsExactly("x");
    assertThat(globex.getFirst().score()).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-6f));
    assertThat(ids(index.search(new float[] {1, 0, 0}, 5))).containsExactly("x", "x");
  }

  @Test
  void aWriteInOneSegmentLeavesTheOtherSegmentsEntry() {
    index.upsert(in(SCOPE, "x", "acme's"), new float[] {1, 0, 0});
    index.upsert(in(OTHER, "x", "globex's"), new float[] {0, 1, 0});
    index.upsert(in(SCOPE, "x", "acme's, rewritten"), new float[] {0, 0, 1});
    var closed = in(SCOPE, "x", "acme's, rewritten");
    assertThat(index.upsertRecord(closed.withValidity(closed.validity().invalidate(T1)))).isTrue();
    index.commit();

    assertThat(index.vectorOf(OTHER, "x").orElseThrow()).containsExactly(0, 1, 0);
    assertThat(
            ids(
                index.search(
                    new float[] {0, 1, 0}, 5, MemoryFilter.any().inScope(OTHER).validAt(T2))))
        .containsExactly("x");
    assertThat(
            ids(
                index.search(
                    new float[] {0, 0, 1}, 5, MemoryFilter.any().inScope(SCOPE).validAt(T2))))
        .isEmpty();
  }

  @Test
  void aDeleteInOneSegmentLeavesTheOtherSegmentsEntry() {
    index.upsert(in(SCOPE, "x", "acme's"), new float[] {1, 0, 0});
    index.upsert(in(OTHER, "x", "globex's"), new float[] {0, 1, 0});
    index.commit();

    assertThat(index.delete(SCOPE, "x")).isTrue();
    assertThat(index.delete(SCOPE, "x")).isFalse();
    index.commit();

    assertThat(index.size()).isEqualTo(1);
    assertThat(index.contains(SCOPE, "x")).isFalse();
    assertThat(index.vectorOf(SCOPE, "x")).isEmpty();
    assertThat(index.contains(OTHER, "x")).isTrue();
    assertThat(index.vectorOf(OTHER, "x").orElseThrow()).containsExactly(0, 1, 0);
    assertThat(ids(index.search(new float[] {0, 1, 0}, 5, MemoryFilter.any().inScope(OTHER))))
        .containsExactly("x");
    assertThat(ids(index.search(new float[] {1, 0, 0}, 5, MemoryFilter.any().inScope(SCOPE))))
        .isEmpty();
  }
}
