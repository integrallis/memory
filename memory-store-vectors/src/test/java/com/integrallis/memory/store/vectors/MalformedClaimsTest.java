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
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.MetadataValue;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #502: a {@code _claims} value that is the bare version marker, or that holds a segment that does
 * not parse, made every known-time search over its document throw {@code NumberFormatException}. No
 * writer produces one, but one corrupt document would have failed every such search of its segment.
 * Read as holding no claims instead, the document is over-included (the conservative direction,
 * which hydration's exact check on the record removes), and the index counts it.
 */
class MalformedClaimsTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant CLOSED_AT = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant RECORDED = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant KNOWN_AT = Instant.parse("2026-03-04T00:00:00Z");
  private static final Instant VALID_AT = Instant.parse("2026-03-05T00:00:00Z");

  private static MemoryRecord closed(String id) {
    var base = MemoryRecord.create(id, USER, MemoryType.SEMANTIC, id, Map.of(), T0);
    return base.withValidity(
        base.validity()
            .invalidate(
                InvalidationClaim.of(CLOSED_AT, InvalidationReason.RETRACTED, "w", RECORDED)));
  }

  private static VectorCollection open(Path root) {
    return VectorCollection.builder()
        .dimension(3)
        .metric(SimilarityFunction.COSINE)
        .storagePath(root)
        .build();
  }

  @Test
  void aBareOrMalformedClaimsValueIsReadAsNoClaimsAndCounted(@TempDir Path dir) {
    // x and y were closed by a claim known at KNOWN_AT; z holds.
    var x = closed("x");
    var y = closed("y");
    var z = MemoryRecord.create("z", USER, MemoryType.SEMANTIC, "z", Map.of(), T0);
    var vectors =
        Map.of(
            "x",
            new float[] {1, 0, 0},
            "y",
            new float[] {0.9f, 0.1f, 0},
            "z",
            new float[] {0, 1, 0});
    var corrupt = Map.of("x", "2:", "y", "2:" + "not-a-claim;@");
    var root = dir.resolve("vectors");
    var collection = open(root);
    for (var record : List.of(x, y, z)) {
      var metadata = new LinkedHashMap<>(MemoryFilters.metadataOf(record));
      if (corrupt.containsKey(record.id())) {
        metadata.put(MemoryFilters.CLAIMS, MetadataValue.of(corrupt.get(record.id())));
      }
      collection.upsert(
          Document.withHash(
              USER.segmentKey() + "\u001F" + record.id(),
              vectors.get(record.id()),
              record.contentHash(),
              metadata));
    }
    collection.commit();
    collection.close();

    var filter = MemoryFilter.any().inScope(USER).validAt(VALID_AT).knownAt(KNOWN_AT);
    var reference = new BruteForceVectorIndex(3);
    for (var record : List.of(x, y, z)) {
      reference.upsert(record, vectors.get(record.id()));
    }
    var expected = reference.search(new float[] {1, 0, 0}, 3, filter);
    assertThat(expected).extracting(ScoredId::id).containsExactly("z");

    try (var index = VectorCollectionIndex.over(open(root), 3)) {
      var hits = index.search(new float[] {1, 0, 0}, 3, filter);
      var byId = Map.of("x", x, "y", y, "z", z);
      // Hydration: the exact check on each record the index returned.
      assertThat(hits.stream().map(ScoredId::id).filter(id -> filter.matches(byId.get(id))))
          .as("hydrated known-time search over documents with corrupt _claims")
          .containsExactly("z");
      assertThat(hits).extracting(ScoredId::id).as("over-included, not dropped").contains("x", "y");
      assertThat(index.diagnostics()).containsEntry("malformedClaims", "2");
    }
  }
}
