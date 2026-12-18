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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.IndexType;
import com.integrallis.vectors.db.QuantizerKind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecallIndexConfigurationTest {
  @Test
  void theExplicitHnswCollectionCommitsAndSearchesThroughTheMemoryAdapter() {
    var collection = RecallIndexConfiguration.parse("hnsw").open(3);
    try (var index = VectorCollectionIndex.over(collection, 3)) {
      var scope = MemoryScope.of("benchmark-test", "subject");
      var time = Instant.parse("2026-01-01T00:00:00Z");
      for (var i = 0; i < 8; i++) {
        var id = "record-" + i;
        var record = MemoryRecord.create(id, scope, MemoryType.SEMANTIC, id, Map.of(), time);
        index.upsert(record, new float[] {1, i, 0});
      }
      index.commit();
      assertThat(collection.config().indexType()).isEqualTo(IndexType.HNSW);
      assertThat(index.search(new float[] {1, 3, 0}, 1, MemoryFilter.any()))
          .extracting(hit -> hit.id())
          .containsExactly("record-3");
    }
  }

  @Test
  void aClaimedHnswArmBuildsHnswInsteadOfFollowingTheFlatDefault() {
    try (var collection = RecallIndexConfiguration.parse("hnsw").open(3)) {
      var actual = collection.config();
      assertThat(actual.indexType()).isEqualTo(IndexType.HNSW);
      assertThat(actual.hnswParams().m()).isEqualTo(16);
      assertThat(actual.hnswParams().efConstruction()).isEqualTo(200);
      assertThat(actual.hnswParams().threads()).isEqualTo(1);
      assertThat(actual.metric()).isEqualTo(SimilarityFunction.COSINE);
      assertThat(actual.quantizerKind()).isEqualTo(QuantizerKind.NONE);
    }
  }

  @Test
  void theDefaultRemainsAnExplicitFlatControl() {
    try (var collection = RecallIndexConfiguration.parse(null).open(3)) {
      assertThat(collection.config().indexType()).isEqualTo(IndexType.FLAT);
      assertThat(collection.config().hnswParams()).isNull();
    }
  }

  @Test
  void unknownAlgorithmsFailBeforeTheExpensiveRunStarts() {
    assertThatThrownBy(() -> RecallIndexConfiguration.parse("hsnw"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("flat or hnsw");
  }

  @Test
  void aMismatchedEffectiveConfigurationIsRefused() {
    try (var flat = RecallIndexConfiguration.parse("flat").open(3)) {
      assertThatThrownBy(() -> RecallIndexConfiguration.parse("hnsw").verify(flat.config()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("differs from requested arm");
    }
  }

  @Test
  void configurationStaysBesideItsObservationsAndCannotOverwriteAnEarlierRecord(
      @TempDir Path directory) throws Exception {
    var observations = IndexRecallGate.checkpointFile(directory, "dataset", 10, 0);
    var description = RecallIndexConfiguration.parse("hnsw").describe(3, 10);
    assertThat(description)
        .contains("indexType=HNSW", "quantizerKind=NONE", "m=16", "efConstruction=200", "threads=1")
        .contains("search.initialFetch=11", "search.initialSearchListSize=100")
        .contains("tied boundaries may widen", "no fixed efSearch override");
    var sidecar = RecallIndexConfiguration.retainConfiguration(observations, description);
    assertThat(sidecar).hasParent(directory);
    assertThat(Files.readString(sidecar)).isEqualTo(description);
    assertThatThrownBy(
            () -> RecallIndexConfiguration.retainConfiguration(observations, "replacement"))
        .isInstanceOf(java.io.UncheckedIOException.class);
    assertThat(Files.readString(sidecar)).isEqualTo(description);
  }
}
