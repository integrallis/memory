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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Recall orders by relevance and recency together. Of two equally relevant memories the fresher one
 * is usually wanted; a stale memory should not outrank a live one on a tie.
 */
class RecencyRerankTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant NOW = Instant.parse("2026-09-01T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    // Recency is off by default since #842; this class tests the stage, so it switches it on.
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().withRecency(0.8));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  /** A memory created {@code age} before now, with an identical embedding to every other. */
  private void rememberAged(String id, Duration age) {
    store.remember(
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC, "same content", Map.of(), NOW.minus(age)),
        new float[] {1, 0, 0});
  }

  private List<String> recall(int k) {
    return store.recall(SCOPE, new float[] {1, 0, 0}, k, MemoryFilter.any(), NOW).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void amongEquallyRelevantMemoriesTheFresherOneRanksFirst() {
    rememberAged("stale", Duration.ofDays(365));
    rememberAged("fresh", Duration.ofDays(1));

    assertThat(recall(2)).containsExactly("fresh", "stale");
  }

  @Test
  void aRecentlyUsedMemoryOutranksAnEquallyOldButUntouchedOne() {
    rememberAged("untouched", Duration.ofDays(120));

    // Same age, but read yesterday — being used is evidence a memory is still live.
    var used =
        MemoryRecord.create(
                "used",
                SCOPE,
                MemoryType.SEMANTIC,
                "same content",
                Map.of(),
                NOW.minus(Duration.ofDays(120)))
            .withAccess(NOW.minus(Duration.ofDays(1)));
    store.remember(used, new float[] {1, 0, 0});

    assertThat(store.get(SCOPE, "used").orElseThrow().lastAccessedAt())
        .isEqualTo(NOW.minus(Duration.ofDays(1)));
    assertThat(recall(2)).startsWith("used");
  }

  @Test
  void relevanceStillDominatesRecency() {
    // A far more relevant but older memory must not be demoted below a fresh irrelevant one.
    store.remember(
        MemoryRecord.create(
            "relevantOld",
            SCOPE,
            MemoryType.SEMANTIC,
            "c",
            Map.of(),
            NOW.minus(Duration.ofDays(400))),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create(
            "weakNew", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), NOW.minus(Duration.ofHours(1))),
        new float[] {0.2f, 0.98f, 0});

    assertThat(recall(2)).startsWith("relevantOld");
  }

  @Test
  void orderingIsDeterministicForIdenticalRelevanceAndAge() {
    rememberAged("b", Duration.ofDays(10));
    rememberAged("a", Duration.ofDays(10));

    assertThat(recall(2)).containsExactly("a", "b");
    assertThat(recall(2)).containsExactly("a", "b");
  }
}
