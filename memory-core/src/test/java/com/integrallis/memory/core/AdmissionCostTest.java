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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * How the cost of admitting one claim grows with the size of the segment it joins.
 *
 * <p>{@code decide()} reads the whole segment — decoding every record — to answer two questions
 * that are both key lookups: has this exact content been seen, and is there a claim on this {@code
 * (subject, predicate)}. That makes ingesting one document quadratic in its own claim count.
 *
 * <p>It went unnoticed because every other fixture holds a handful of records, and because until
 * fact extraction a document became a few chunks rather than a few hundred claims. On 2026-09-05 a
 * 298-chunk sample produced roughly twenty thousand records in one segment, and three benchmark
 * arms died: ingestion at 12.7 seconds per chunk, a search timing out at 600 seconds, a trunk
 * rebuild at 900.
 *
 * <p>This test does not assert the cost is acceptable. It measures the curve so the fix is chosen
 * against evidence, and it fails if the growth gets worse than it is today.
 */
class AdmissionCostTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private long admitClaims(int count) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(8),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var started = System.nanoTime();
      for (var i = 0; i < count; i++) {
        var metadata = new LinkedHashMap<String, String>();
        metadata.put("subject", "entity-" + (i / 3));
        metadata.put("predicate", "property-" + (i % 7));
        metadata.put("object", "value-" + i);
        var vector = new float[8];
        vector[i % 8] = 1.0f;
        store.admit(
            MemoryRecord.create(
                "c" + i, SCOPE, MemoryType.SEMANTIC, "Claim number " + i + ".", metadata, T0),
            vector,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0.plus(Duration.ofSeconds(i)));
      }
      return System.nanoTime() - started;
    }
  }

  @Test
  @Timeout(value = 300, unit = TimeUnit.SECONDS)
  void theCostOfIngestingADocumentGrowsWithItsOwnClaimCount() {
    var small = admitClaims(500);
    var large = admitClaims(1000);

    var ratio = (double) large / Math.max(small, 1);
    System.out.printf(
        "  500 claims: %.2fs   1000 claims: %.2fs   ratio %.1fx (linear would be ~2x)%n",
        small / 1e9, large / 1e9, ratio);

    // Doubling the claims should not cost more than five times the work. Quadratic growth is 4x
    // plus overhead and will sit near or above this; the bound is loose so that only a genuine
    // worsening trips it, and tight enough that a fix moving this toward 2x is visible.
    assertThat(ratio)
        .as("doubling a segment's claims multiplied ingestion cost by %.1fx", ratio)
        .isLessThan(5.0);
  }
}
