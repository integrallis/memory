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
package com.integrallis.memory.core.consolidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #282 (C14): the tier's section order switch. Arrival cuts a section every {@code sectionSize}
 * arrivals; event-time holds a window of {@code sectionSize x arcSize} sources and cuts the
 * earliest by event time; session does the same and never lets a section cross a session.
 */
class ConsolidationOrderTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant DAY1 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant DAY3 = DAY1.plus(Duration.ofDays(2));
  private static final Instant NOW = DAY3.plus(Duration.ofDays(1));

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final Summarizer JOIN = (texts, instruction) -> String.join(" | ", texts);

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void source(String id, Instant at, String session) {
    store.admit(
        MemoryRecord.create(
            id, SCOPE, MemoryType.EPISODIC, "turn " + id, Map.of("sessionId", session), at),
        EMBEDDER.embed("turn " + id),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  /** Each current section's sources, in the order the sections were written. */
  private List<List<String>> sections() {
    return store.records(SCOPE).stream()
        .filter(r -> r.typeId().equals(Consolidation.SECTION_TYPE))
        .sorted(java.util.Comparator.comparing(MemoryRecord::id))
        .map(r -> List.of(r.metadata().get(Consolidation.DERIVED_FROM_KEY).split(",")))
        .toList();
  }

  private List<List<String>> run(Consolidation.Order order, String[][] arrivals) {
    var tier = Consolidation.over(store, JOIN, EMBEDDER, SCOPE, 2, 2, "consolidation");
    tier.order(order);
    assertThat(tier.order()).isEqualTo(order);
    for (var a : arrivals) {
      source(a[0], a[1].equals("1") ? DAY1 : DAY3, a[2]);
      tier.onSourceStored(a[0], NOW);
    }
    tier.flush(NOW);
    return sections();
  }

  /** Two later-dated turns arrive before two earlier ones, interleaved. */
  private static final String[][] OUT_OF_ORDER = {
    {"a1", "3", "S3"}, {"b1", "1", "S1"}, {"a2", "3", "S3"}, {"b2", "1", "S1"}
  };

  /** Two sessions on the same day, their turns interleaved. */
  private static final String[][] INTERLEAVED = {
    {"c1", "1", "S1"}, {"d1", "1", "S2"}, {"c2", "1", "S1"}, {"d2", "1", "S2"}
  };

  @Test
  void arrivalIsTheDefaultAndCutsByArrival() {
    var tier = Consolidation.over(store, JOIN, EMBEDDER, SCOPE, 2, 2, "consolidation");
    assertThat(tier.order()).isEqualTo(Consolidation.Order.ARRIVAL);
    assertThat(run(Consolidation.Order.ARRIVAL, OUT_OF_ORDER))
        .containsExactly(List.of("a1", "b1"), List.of("a2", "b2"));
  }

  @Test
  void eventTimeCutsTheEarliestSourcesOfItsWindow() {
    assertThat(run(Consolidation.Order.EVENT_TIME, OUT_OF_ORDER))
        .containsExactly(List.of("b1", "b2"), List.of("a1", "a2"));
  }

  @Test
  void eventTimeAloneLetsASectionCrossASession() {
    assertThat(run(Consolidation.Order.EVENT_TIME, INTERLEAVED))
        .containsExactly(List.of("c1", "d1"), List.of("c2", "d2"));
  }

  @Test
  void sessionNeverLetsASectionCrossASession() {
    assertThat(run(Consolidation.Order.SESSION, INTERLEAVED))
        .containsExactly(List.of("c1", "c2"), List.of("d1", "d2"));
  }

  /** Offers the arrivals (fewer than a window) and then rebuilds the tier's pending sources. */
  private List<List<String>> rebuild(Consolidation.Order order, String[][] arrivals) {
    var tier = Consolidation.over(store, JOIN, EMBEDDER, SCOPE, 2, 2, "consolidation");
    tier.order(order);
    for (var a : arrivals) {
      source(a[0], a[1].equals("1") ? DAY1 : DAY3, a[2]);
      tier.onSourceStored(a[0], NOW);
    }
    assertThat(sections()).as("fewer than a window: nothing cut before the rebuild").isEmpty();
    tier.rebuildPending(NOW);
    return sections();
  }

  /**
   * Review of #602: the rebuild path (#488) cut the whole pending window into one section under
   * every order, so a section could hold up to {@code sectionSize x arcSize - 1} sources and cross
   * sessions. It now cuts as the order does.
   */
  @Test
  void aRebuildUnderEventTimeCutsSectionsOfTheSectionSizeInEventOrder() {
    String[][] arrivals = {{"a1", "3", "S3"}, {"b1", "1", "S1"}, {"b2", "1", "S1"}};
    assertThat(rebuild(Consolidation.Order.EVENT_TIME, arrivals))
        .containsExactly(List.of("b1", "b2"), List.of("a1"));
  }

  @Test
  void aRebuildUnderSessionNeverLetsASectionCrossASession() {
    String[][] arrivals = {{"c1", "1", "S1"}, {"d1", "1", "S2"}, {"c2", "1", "S1"}};
    assertThat(rebuild(Consolidation.Order.SESSION, arrivals))
        .containsExactly(List.of("c1", "c2"), List.of("d1"));
  }

  @Test
  void aRebuildUnderArrivalStillCondensesTheWholeTailInOneSection() {
    String[][] arrivals = {{"a1", "3", "S3"}};
    assertThat(rebuild(Consolidation.Order.ARRIVAL, arrivals)).containsExactly(List.of("a1"));
  }

  @Test
  void theOrderParsesFromItsConfigNameAndRefusesAnUnknownOne() {
    for (var order : Consolidation.Order.values()) {
      assertThat(Consolidation.Order.parse(order.configName())).isEqualTo(order);
    }
    assertThat(Consolidation.Order.parse("event-time")).isEqualTo(Consolidation.Order.EVENT_TIME);
    assertThatThrownBy(() -> Consolidation.Order.parse("chronological"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("chronological");
  }
}
