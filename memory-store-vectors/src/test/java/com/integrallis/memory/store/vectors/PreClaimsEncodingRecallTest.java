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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.vectors.core.Document;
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
 * #501: a vectors collection written before #486 holds no {@code _claims} column, so a known-time
 * read through the index took a record closed by a claim known then for an open one. At k=1 it took
 * the only slot, hydration's exact re-check dropped it, and the unsecured semantic recall came back
 * empty where the brute-force index returned the record that held. Written here as the pre- #486
 * binding wrote it (bare ids, every reserved column but {@code _claims}), reopened, and reindexed
 * as the server does at startup.
 */
class PreClaimsEncodingRecallTest {

  private static final MemoryScope USER = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant CLOSED_AT = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant RECORDED = Instant.parse("2026-03-03T00:00:00Z");
  private static final Instant KNOWN_AT = Instant.parse("2026-03-04T00:00:00Z");
  private static final Instant VALID_AT = Instant.parse("2026-03-05T00:00:00Z");
  private static final int DIMENSION = 4;
  private static final float[] NEAR = {1, 0, 0, 0};
  private static final float[] FAR = {0.8f, 0.6f, 0, 0};

  @TempDir Path dir;

  private static float[] embed(String text) {
    return "x".equals(text) ? NEAR : FAR;
  }

  private static VectorCollection openCollection(Path root) {
    return VectorCollection.builder()
        .dimension(DIMENSION)
        .metric(SimilarityFunction.COSINE)
        .storagePath(root)
        .build();
  }

  /** x (nearest the query) closed by a claim recorded before the known-time; y holds. */
  private Path writeThePreClaimsStore() {
    var log = dir.resolve("memories.log");
    var records = new java.util.ArrayList<MemoryRecord>();
    try (var store =
        new MemoryStore(new FileDocumentStore(log), new BruteForceVectorIndex(DIMENSION))) {
      var admission = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
      for (var id : List.of("x", "y")) {
        store.admit(
            MemoryRecord.create(
                id, USER, MemoryType.SEMANTIC, id, Map.of(WriteAuthority.KEY, "HUMAN"), T0),
            embed(id),
            admission,
            d -> {},
            T0,
            MemoryStore.CandidateAccess.system("test"));
      }
      store.invalidate(
          USER, "x", InvalidationClaim.of(CLOSED_AT, InvalidationReason.RETRACTED, "w", RECORDED));
      records.add(store.get(USER, "x").orElseThrow());
      records.add(store.get(USER, "y").orElseThrow());
    }
    var collection = openCollection(dir.resolve("vectors"));
    for (var record : records) {
      var metadata = new LinkedHashMap<>(MemoryFilters.metadataOf(record));
      metadata.remove(MemoryFilters.CLAIMS);
      collection.upsert(
          Document.withHash(record.id(), embed(record.id()), record.contentHash(), metadata));
    }
    collection.commit();
    collection.close();
    return log;
  }

  private static List<String> recall(Path log, VectorIndex index) {
    try (var store =
        new MemoryStore(
            new FileDocumentStore(log), index, null, RetrievalSettings.defaults().semanticOnly())) {
      store.reindex(List.of(USER), PreClaimsEncodingRecallTest::embed);
      var filter = MemoryFilter.any().validAt(VALID_AT).knownAt(KNOWN_AT);
      return store.recall(USER, NEAR, 1, filter, VALID_AT).stream().map(MemoryRecord::id).toList();
    }
  }

  @Test
  void aReopenedPreClaimsCollectionRecallsWhatTheBruteForceIndexDoesAtKOne() {
    var log = writeThePreClaimsStore();
    var expected = recall(log, new BruteForceVectorIndex(DIMENSION));
    assertThat(expected).as("brute force").containsExactly("y");
    assertThat(
            recall(
                log, VectorCollectionIndex.over(openCollection(dir.resolve("vectors")), DIMENSION)))
        .as("vectors index over the pre-#486 collection, reopened and reindexed")
        .isEqualTo(expected);
  }
}
