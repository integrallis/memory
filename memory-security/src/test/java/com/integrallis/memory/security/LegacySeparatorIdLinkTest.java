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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #696 for records stored before an id could not hold ',': a link naming such a record is read as
 * that one id, never its pieces, so an agent that may not read a planner's private record stored as
 * {@code facts/a,b--p} is not shown its id under {@code supersededBy} or inside a {@code
 * derivedFrom} list, while the planner still is.
 */
class LegacySeparatorIdLinkTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String PRIVATE = "facts/a,b--p";

  private final InMemoryDocumentStore documents = new InMemoryDocumentStore();
  private final MemoryStore engine =
      new MemoryStore(
          documents,
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final SecuredMemoryStore store = SecuredMemoryStore.withDefaults(engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  /** Writes {@code record} as a store before #696 left it: an unstamped value under its key. */
  private void plant(MemoryRecord record) {
    documents.put(
        "memory:" + record.scope().segmentKey() + '\u001F' + record.id(),
        MemoryRecordCodec.encode(record));
  }

  @Test
  void aLinkToALegacyIdHoldingTheSeparatorIsCheckedAsOneId() {
    plant(
        MemoryRecord.create(
            PRIVATE,
            JORDAN.withAgent("planner"),
            MemoryType.SEMANTIC,
            "The planner's private plan.",
            Map.of(),
            T0));
    plant(
        MemoryRecord.create(
            "shared",
            JORDAN,
            MemoryType.SEMANTIC,
            "The shared plan.",
            Map.of(
                MemoryStore.SUPERSEDED_BY_KEY,
                PRIVATE,
                Derivation.DERIVED_FROM_KEY,
                "gone," + PRIVATE + ",also-gone"),
            T0));
    engine.reindex(List.of(JORDAN), text -> new float[] {1, 0, 0});
    store.isolation(new IsolationPolicy(false, false, true, List.of()));
    var shared = engine.get(JORDAN, "shared").orElseThrow();

    var asCoder = store.shownTo(CODER, shared);
    assertThat(asCoder.metadata()).doesNotContainKey(MemoryStore.SUPERSEDED_BY_KEY);
    assertThat(asCoder.metadata()).containsEntry(Derivation.DERIVED_FROM_KEY, "gone,also-gone");
    assertThat(asCoder.metadata().values()).noneMatch(value -> value.contains("a,b"));

    var asPlanner = store.shownTo(PLANNER, shared);
    assertThat(asPlanner.metadata())
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, PRIVATE)
        .containsEntry(Derivation.DERIVED_FROM_KEY, "gone," + PRIVATE + ",also-gone");
  }

  @Test
  void aLinkValueIsSplitIntoItsIdsWithALegacyIdKeptWhole() {
    plant(MemoryRecord.create(PRIVATE, JORDAN, MemoryType.SEMANTIC, "x", Map.of(), T0));
    assertThat(engine.linkedIds(JORDAN, "a," + PRIVATE + ", c,,b"))
        .containsExactly("a", PRIVATE, "c", "", "b");
    assertThat(engine.linkedIds(JORDAN, "facts/a,x")).containsExactly("facts/a", "x");
  }

  @Test
  void aHiddenLegacyIdCannotPermitANewSeparatorId() {
    plant(
        MemoryRecord.create(
            PRIVATE,
            JORDAN.withAgent("planner"),
            MemoryType.SEMANTIC,
            "The planner's private plan.",
            Map.of(),
            T0));
    engine.reindex(List.of(JORDAN), text -> new float[] {1, 0, 0});
    store.isolation(new IsolationPolicy(false, false, true, List.of()));
    for (var id : List.of("facts/a,new", "facts/missing,new")) {
      var candidate =
          MemoryRecord.create(
              id,
              JORDAN.withAgent("coder"),
              MemoryType.SEMANTIC,
              "A separate note " + id,
              Map.of("authority", "AGENT"),
              T0);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  store.admit(
                      CODER,
                      candidate,
                      text -> new float[] {0, 1, 0},
                      com.integrallis.memory.api.admission.AdmissionSettings.defaults()
                          .withoutSemanticDedup(),
                      com.integrallis.memory.api.admission.MemoryGovernor.none(),
                      T0))
          .as("a hidden legacy id and a missing one must give the same refusal: %s", id)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("may not contain ','");
      assertThat(engine.get(JORDAN, id)).isEmpty();
    }
  }
}
