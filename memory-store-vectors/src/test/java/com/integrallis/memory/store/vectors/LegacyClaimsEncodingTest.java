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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.MetadataValue;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of #495: collections written before the {@code _claims} fix (#486 merged it, d18fb7b2)
 * hold each claim's recordedAt floored to the millisecond, the encoding #494 found unsafe: a claim
 * recorded later within the known-time's millisecond counts as known and closes a window {@link
 * MemoryFilter#matches} leaves open. Nothing rewrites those documents on open, so the index must
 * read the old encoding conservatively. Written here exactly as d18fb7b2 wrote it, the collection
 * reopened, and the boundary record must still be found.
 */
class LegacyClaimsEncodingTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T5 = Instant.parse("2026-03-10T00:00:00Z");
  private static final Instant KNOWN_AT = Instant.parse("2026-03-05T00:00:00.000100Z");
  private static final Instant RECORDED = Instant.parse("2026-03-05T00:00:00.000600Z");

  private static VectorCollection open(Path root) {
    return VectorCollection.builder()
        .dimension(3)
        .metric(SimilarityFunction.COSINE)
        .storagePath(root)
        .build();
  }

  @Test
  void aReopenedCollectionWithTheOldEncodingStillKeepsTheBoundaryRecord(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    var base = MemoryRecord.create("s", USER, MemoryType.SEMANTIC, "s", Map.of(), T0);
    var closedLater =
        base.withValidity(
            base.validity()
                .invalidate(
                    InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "jordan", RECORDED)));
    var filter = MemoryFilter.any().inScope(USER.segment()).validAt(T5).knownAt(KNOWN_AT);
    assertThat(filter.matches(closedLater)).isTrue();

    // d18fb7b2's encoding: <at ceiling>@<recordedAt floor>, no version marker.
    var legacy = new LinkedHashMap<>(MemoryFilters.metadataOf(closedLater));
    legacy.put(
        MemoryFilters.CLAIMS,
        MetadataValue.of(
            (long) MemoryFilters.epochMillisCeiling(T1)
                + "@"
                + (long) MemoryFilters.epochMillis(RECORDED)));
    var collection = open(root);
    collection.upsert(
        Document.withHash("s", new float[] {1, 0, 0}, closedLater.contentHash(), legacy));
    collection.commit();
    collection.close();

    try (var reopened = VectorCollectionIndex.over(open(root), 3)) {
      assertThat(reopened.search(new float[] {1, 0, 0}, 1, filter))
          .extracting(ScoredId::id)
          .containsExactly("s");
    }
  }
}
