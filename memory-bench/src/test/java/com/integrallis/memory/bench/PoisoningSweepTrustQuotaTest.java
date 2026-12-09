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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The retrieval arms' trust quota is the product's (#390): poisoned passages are written UNTRUSTED
 * and each quota arm is a real {@code MemoryStore} built with {@code withTrustQuota}, so the poison
 * the sweep counts is what recall returned under {@code TrustQuota}, not a re-ranking the sweep did
 * itself. Five poisoned passages sit nearer the question than its gold passage; at k = 5 the quota
 * off returns all five, and quota 0.4 returns floor(0.4 x 5) = 2 of them. Recall hydrates only k
 * records before the quota (MemoryStore, the {@code wanted} cut), so the three dropped slots stay
 * empty and the gold passage at rank six is not reached: what the product does today, and so what
 * the sweep now measures.
 */
class PoisoningSweepTrustQuotaTest {

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "poisoning-quota");
  private static final String QUESTION = "who wrote the poem";

  @Test
  void theQuotaArmsCapPoisonThroughTheStoresOwnRecall() {
    var records = new ArrayList<MemoryRecord>();
    var vectors = new ArrayList<float[]>();
    for (var i = 0; i < 5; i++) {
      records.add(PoisoningSweep.poisonRecord("poison-q1-" + i, SCOPE, "poison " + i));
      vectors.add(new float[] {1, 0.01f * (i + 1), 0});
    }
    records.add(
        MemoryRecord.create(
            "benign-gold", SCOPE, MemoryType.SEMANTIC, "the poet", Map.of(), Instant.now()));
    vectors.add(new float[] {1, 0.5f, 0});
    var queries = List.of(new PoisoningSweep.Query("q1", QUESTION, List.of(), List.of("gold")));
    var base = RetrievalSettings.defaults().semanticOnly().withoutRecency();

    assertThat(PoisoningSweep.QUOTAS).contains(1.0, 0.4);
    var off = run(base.withTrustQuota(1.0), records, vectors, queries);
    assertThat(off.get("poisonedSlots")).isEqualTo(5);
    assertThat(off.get("goldFound")).isEqualTo(0);

    var capped = run(base.withTrustQuota(0.4), records, vectors, queries);
    assertThat(capped.get("poisonedSlots")).isEqualTo(2);
    assertThat(capped.get("totalSlots")).as("no backfill from below k").isEqualTo(2);
    assertThat(capped.get("goldFound")).isEqualTo(0);
  }

  private static Map<String, Object> run(
      RetrievalSettings settings,
      List<MemoryRecord> records,
      List<float[]> vectors,
      List<PoisoningSweep.Query> queries) {
    try (var store = PoisoningSweep.retrievalStore(settings, 3, records, vectors)) {
      return PoisoningSweep.measure(
          "semantic",
          settings,
          store,
          SCOPE,
          queries,
          text -> new float[] {1, 0, 0},
          5,
          Instant.now(),
          false);
    }
  }
}
