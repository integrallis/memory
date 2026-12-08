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

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #554 item 3: a task wrote the survivor of a duplicate merge, and a summary was derived from the
 * copy merged into it. Reverting the task retires the survivor and reinstates the copy (#535), so
 * the summary's content is believed again: the stand-in (#532) must not retire or flag it. When the
 * reinstated copy is retired in turn, the summary is reached.
 */
class RevertReinstatedStandInTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");
  private static final Instant T3 = Instant.parse("2026-03-01T00:03:00Z");
  private static final Instant T4 = Instant.parse("2026-03-01T00:04:00Z");
  private static final Instant T5 = Instant.parse("2026-03-01T00:05:00Z");
  private static final String TEXT = "Jordan's badge number is 4417.";
  private static final MemoryStore.CandidateAccess SYSTEM =
      MemoryStore.CandidateAccess.system("test: writes the engine directly");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord get(String id) {
    return store.get(SCOPE, id).orElseThrow();
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** Answers the id of the reinstated copy. */
  private String mergedThenReverted(DerivedSourcePolicy policy) {
    store.derivedSourcePolicy(policy);
    store.remember(
        MemoryRecord.create(
            "early",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            TEXT,
            Map.of(Trust.TRUST_KEY, "REPORTED"),
            T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create(
            "summary",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            "Jordan's badge (summary).",
            Map.of(Derivation.DERIVED_FROM_KEY, "early"),
            T0),
        new float[] {0, 1, 0});
    // The task's write: the same text, more trusted, so the merge keeps it.
    store.remember(
        MemoryRecord.create(
            "late",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            TEXT,
            Map.of(Trust.TRUST_KEY, "AUTHORITATIVE"),
            T2),
        new float[] {1, 0, 0});
    var claim =
        InvalidationClaim.causedBy(
                T3, InvalidationReason.SUPERSEDED, get("late").contentHash(), "dreamer", T3)
            .withProvenance("proposal-1");
    assertThat(store.retireInFavourOf(SCOPE, "early", "late", claim)).isTrue();
    var plan = store.planTaskRevert(SCOPE, T1, null, SYSTEM);
    assertThat(plan.retire()).containsExactly("late");
    assertThat(plan.reinstate()).hasSize(1);
    var outcome =
        store.applyTaskRevert(
            SCOPE,
            T1,
            null,
            plan.fingerprint(),
            "jordan",
            WriteAuthority.HUMAN,
            com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
            T4,
            SYSTEM);
    var restored = outcome.reinstated().getFirst().restoredId();
    assertThat(isCurrent(get(restored))).isTrue();
    return restored;
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aRevertThatReinstatesTheMergedCopyLeavesItsSummaryBelieved(DerivedSourcePolicy policy) {
    mergedThenReverted(policy);

    var summary = get("summary");
    assertThat(isCurrent(summary)).as("the summary's source is believed again").isTrue();
    assertThat(summary.metadata()).doesNotContainKey(Derivation.STALE_SOURCE_KEY);
  }

  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void retiringTheReinstatedCopyReachesTheSummary(DerivedSourcePolicy policy) {
    var restored = mergedThenReverted(policy);
    assertThat(store.derivedAffectedBy(SCOPE, List.of(restored))).contains("summary");

    store.invalidate(
        SCOPE, restored, InvalidationClaim.of(T5, InvalidationReason.RETRACTED, "jordan", T5));

    var summary = get("summary");
    if (policy == DerivedSourcePolicy.RETIRE_EXCLUSIVE) {
      assertThat(isCurrent(summary)).isFalse();
    } else {
      assertThat(summary.metadata()).containsKey(Derivation.STALE_SOURCE_KEY);
    }
  }
}
