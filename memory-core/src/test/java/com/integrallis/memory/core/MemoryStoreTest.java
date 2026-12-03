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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MemoryStore} — the first end-to-end memory round trip: write a memory
 * with its embedding, retrieve it semantically under a filter, and record the access.
 */
class MemoryStoreTest {

  private static final int DIMENSION = 3;
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(DIMENSION));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }

  // --- write / read ---------------------------------------------------------

  @Test
  void remember_thenGet_returnsTheRecord() {
    var original = record("m1", "refunds take 30 days");
    store.remember(original, new float[] {1, 0, 0});

    assertThat(store.get(SCOPE, "m1")).contains(original);
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void get_isEmptyForAnUnknownId() {
    assertThat(store.get(SCOPE, "missing")).isEmpty();
  }

  @Test
  void remember_replacesAnExistingMemory() {
    store.remember(record("m1", "first"), new float[] {1, 0, 0});
    store.remember(record("m1", "second"), new float[] {0, 1, 0});

    assertThat(store.get(SCOPE, "m1")).map(MemoryRecord::content).contains("second");
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void thereIsNoSingleRecordHardDelete() {
    // #470 (owner decision 2026-12-02): MemoryStore#forget deleted one record outright, outside
    // the never-hard-delete rule. Removal from use is a journalled retraction or scoped forget;
    // removal of bytes is segment erasure. Nothing public takes a scope and an id and deletes.
    assertThat(java.util.Arrays.stream(MemoryStore.class.getMethods()))
        .noneMatch(
            method ->
                (method.getName().equals("forget") || method.getName().equals("delete"))
                    && java.util.Arrays.equals(
                        method.getParameterTypes(),
                        new Class<?>[] {MemoryScope.class, String.class}));
  }

  // --- recall ---------------------------------------------------------------

  @Test
  void recall_returnsSemanticallyNearestFirst() {
    store.remember(record("near", "a"), new float[] {1, 0, 0});
    store.remember(record("far", "b"), new float[] {0.6f, 0.8f, 0});

    var recalled = store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    assertThat(ids(recalled)).containsExactly("near", "far");
  }

  @Test
  void recall_appliesTheSimilarityFloorWhetherOrNotKeywordsAreAlsoSearched() {
    // The floor has to mean the same thing on every path into recall. When it applied to the
    // hybrid path alone, the same setting quietly admitted different candidates depending on
    // which overload the caller reached for, which makes measuring its effect meaningless.
    store.remember(record("aligned", "a"), new float[] {1, 0, 0});
    store.remember(record("orthogonal", "b"), new float[] {0, 0, 1});

    assertThat(ids(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)))
        .containsExactly("aligned");
    assertThat(ids(store.recall(SCOPE, "a", new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)))
        .doesNotContain("orthogonal");
  }

  @Test
  void recall_hydratesFullRecordsFromTheRecordStore() {
    store.remember(record("m1", "the full content"), new float[] {1, 0, 0});

    var recalled = store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1);

    assertThat(recalled)
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.content()).isEqualTo("the full content");
              assertThat(r.typeId()).isEqualTo("semantic");
            });
  }

  @Test
  void recall_appliesTheFilter() {
    store.remember(
        MemoryRecord.create("s", SCOPE, MemoryType.SEMANTIC, "a", Map.of(), T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("e", SCOPE, MemoryType.EPISODIC, "b", Map.of(), T0),
        new float[] {1, 0, 0});

    var recalled =
        store.recall(
            SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().withTypeIds("episodic"), T1);

    assertThat(ids(recalled)).containsExactly("e");
  }

  @Test
  void recall_honoursTheBitemporalFilter() {
    store.remember(record("m1", "lives in Denver"), new float[] {1, 0, 0});
    store.invalidate(SCOPE, "m1", T2);

    assertThat(
            ids(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1), T3)))
        .containsExactly("m1"); // was true in April
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3), T3))
        .isEmpty(); // not true now
  }

  @Test
  void recall_onAnEmptyStoreReturnsNothing() {
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)).isEmpty();
  }

  // --- access accounting ----------------------------------------------------

  @Test
  void recall_recordsTheAccessAndStrengthensTheMemory() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    var stored = store.get(SCOPE, "m1").orElseThrow();
    assertThat(stored.accessCount()).isEqualTo(1);
    assertThat(stored.lastAccessedAt()).isEqualTo(T1);
    assertThat(stored.strength()).isEqualTo(2.0);
  }

  @Test
  void recall_recordsAccessOnlyForMemoriesItActuallyReturned() {
    store.remember(record("returned", "a"), new float[] {1, 0, 0});
    store.remember(record("notReturned", "b"), new float[] {0, 0, 1});

    store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1); // k = 1

    assertThat(store.get(SCOPE, "returned").orElseThrow().accessCount()).isEqualTo(1);
    assertThat(store.get(SCOPE, "notReturned").orElseThrow().accessCount()).isZero();
  }

  @Test
  void recall_returnsTheRecordsAsTheyWereBeforeTheAccessWasRecorded() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    var recalled = store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1);

    // The caller sees the memory it asked for; the bookkeeping is a side effect.
    assertThat(recalled.getFirst().accessCount()).isZero();
    assertThat(store.get(SCOPE, "m1").orElseThrow().accessCount()).isEqualTo(1);
  }

  @Test
  void recall_accumulatesAccessesAcrossCalls() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);
    store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T2);

    var stored = store.get(SCOPE, "m1").orElseThrow();
    assertThat(stored.accessCount()).isEqualTo(2);
    assertThat(stored.lastAccessedAt()).isEqualTo(T2);
  }

  @Test
  void accessAccounting_isVisibleToTheIndexFilterToo() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});
    store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    // The index holds the refreshed record, so a filter over updated state matches.
    store.invalidate(SCOPE, "m1", T2);
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3), T3))
        .isEmpty();
  }

  // --- bi-temporal transitions ---------------------------------------------

  @Test
  void invalidate_closesValidityInBothStores() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    assertThat(store.invalidate(SCOPE, "m1", T2)).isTrue();

    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isValidAt(T3)).isFalse();
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().asOf(T3), T3))
        .isEmpty();
  }

  @Test
  void invalidate_reportsFalseForAnUnknownId() {
    assertThat(store.invalidate(SCOPE, "missing", T2)).isFalse();
  }

  @Test
  void invalidatedMemories_remainRetrievableAsOfAnEarlierInstant() {
    store.remember(record("m1", "lives in Denver"), new float[] {1, 0, 0});
    store.invalidate(SCOPE, "m1", T2);

    // The record is not deleted — history stays queryable.
    assertThat(store.get(SCOPE, "m1")).isPresent();
    assertThat(store.size()).isEqualTo(1);
  }

  // --- tenant isolation -----------------------------------------------------

  @Test
  void recall_neverReachesAnotherTenantsMemories() {
    var other = MemoryScope.of("globex", "jordan");
    store.remember(record("ours", "shared secret"), new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("theirs", other, MemoryType.SEMANTIC, "shared secret", Map.of(), T0),
        new float[] {1, 0, 0});

    assertThat(ids(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)))
        .containsExactly("ours");
    assertThat(ids(store.recall(other, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)))
        .containsExactly("theirs");
  }

  @Test
  void isolationHoldsEvenWhenTheCallerPassesAnUnscopedFilter() {
    var other = MemoryScope.of("globex", "jordan");
    store.remember(
        MemoryRecord.create("theirs", other, MemoryType.SEMANTIC, "c", Map.of(), T0),
        new float[] {1, 0, 0});

    // The engine scopes the filter itself, so a caller cannot forget to.
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)).isEmpty();
  }

  @Test
  void identifiersMayRepeatAcrossTenantsWithoutColliding() {
    var other = MemoryScope.of("globex", "jordan");
    store.remember(record("m1", "ours"), new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("m1", other, MemoryType.SEMANTIC, "theirs", Map.of(), T0),
        new float[] {0, 1, 0});

    assertThat(store.get(SCOPE, "m1")).map(MemoryRecord::content).contains("ours");
    assertThat(store.get(other, "m1")).map(MemoryRecord::content).contains("theirs");
  }

  @Test
  void agentsSharingASubjectSeeEachOthersMemories() {
    var botA = SCOPE.withAgent("bot-a");
    var botB = SCOPE.withAgent("bot-b");
    store.remember(
        MemoryRecord.create("fromA", botA, MemoryType.SEMANTIC, "learned by A", Map.of(), T0),
        new float[] {1, 0, 0});

    // Same segment, different agent: B recalls what A learned without a cross-partition read.
    assertThat(ids(store.recall(botB, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)))
        .containsExactly("fromA");
  }

  // --- erasure (compliance) vs forgetting (relevance) -----------------------

  @Test
  void erase_removesEveryMemoryInTheSegment() {
    store.remember(record("m1", "a"), new float[] {1, 0, 0});
    store.remember(record("m2", "b"), new float[] {0, 1, 0});

    var certificate = store.erase(SCOPE, "req-1", T2, "dpo@acme", true);

    assertThat(certificate.recordsErased()).isEqualTo(2);
    assertThat(store.get(SCOPE, "m1")).isEmpty();
    assertThat(store.get(SCOPE, "m2")).isEmpty();
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T3)).isEmpty();
  }

  @Test
  void erase_leavesOtherSegmentsUntouched() {
    var other = MemoryScope.of("globex", "jordan");
    store.remember(record("ours", "a"), new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("theirs", other, MemoryType.SEMANTIC, "b", Map.of(), T0),
        new float[] {1, 0, 0});

    store.erase(SCOPE, "req-1", T2, "dpo@acme", true);

    assertThat(store.get(other, "theirs")).isPresent();
  }

  @Test
  void erasedMemoriesAreGoneAtEveryPointInTime_unlikeInvalidatedOnes() {
    store.remember(record("invalidated", "a"), new float[] {1, 0, 0});
    store.remember(record("erased", "b"), new float[] {1, 0, 0});
    store.invalidate(SCOPE, "invalidated", T2);

    store.erase(
        MemoryScope.of("acme", "other-subject"), "req-0", T2, "dpo@acme", true); // no-op here
    var certificate = store.erase(SCOPE, "req-1", T2, "dpo@acme", true);

    // Invalidation preserves history; erasure does not. That is the whole distinction.
    assertThat(certificate.recordsErased()).isEqualTo(2);
    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1), T3))
        .isEmpty();
  }

  @Test
  void erase_ofAnEmptySegmentSucceedsAndReportsNothingErased() {
    var certificate = store.erase(SCOPE, "req-1", T2, "dpo@acme", true);

    assertThat(certificate.recordsErased()).isZero();
    assertThat(certificate.segment()).isEqualTo(SCOPE);
  }

  @Test
  void erase_certificateRecordsWhatWasDoneAndByWhom() {
    store.remember(record("m1", "a"), new float[] {1, 0, 0});

    var certificate = store.erase(SCOPE, "req-42", T2, "dpo@acme", true);

    assertThat(certificate.requestId()).isEqualTo("req-42");
    assertThat(certificate.erasedAt()).isEqualTo(T2);
    assertThat(certificate.issuedBy()).isEqualTo("dpo@acme");
    assertThat(certificate.method()).isEqualTo(ErasureMethod.PHYSICAL_DELETE);
  }

  @Test
  void erase_coversTheWholeSegmentRegardlessOfAgentNarrowing() {
    var botA = SCOPE.withAgent("bot-a");
    store.remember(
        MemoryRecord.create("fromA", botA, MemoryType.SEMANTIC, "a", Map.of(), T0),
        new float[] {1, 0, 0});

    // Erasure is a compliance action on a subject, never on one agent's view of them.
    var certificate = store.erase(botA, "req-1", T2, "dpo@acme", true);

    assertThat(certificate.recordsErased()).isEqualTo(1);
    assertThat(certificate.segment()).isEqualTo(SCOPE); // narrowing dropped
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void remember_rejectsAnEmbeddingOfTheWrongLength() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> store.remember(record("m1", "c"), new float[] {1, 0}));
  }

  @Test
  void recall_rejectsAQueryOfTheWrongLength() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> store.recall(SCOPE, new float[] {1, 0}, 1, MemoryFilter.any(), T1));
  }

  @Test
  void operations_rejectNulls() {
    assertThatNullPointerException().isThrownBy(() -> store.remember(null, new float[] {1, 0, 0}));
    assertThatNullPointerException().isThrownBy(() -> store.remember(record("m1", "c"), null));
    assertThatNullPointerException().isThrownBy(() -> store.get(SCOPE, null));
    assertThatNullPointerException()
        .isThrownBy(() -> store.recall(SCOPE, new float[] {1, 0, 0}, 1, null, T1));
    assertThatNullPointerException()
        .isThrownBy(() -> store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), null));
  }
}
