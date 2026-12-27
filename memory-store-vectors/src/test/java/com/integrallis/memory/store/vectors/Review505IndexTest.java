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

import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.ACME;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.ACME_X;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.DIMENSION;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.GLOBEX;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.GLOBEX_X;
import static com.integrallis.memory.store.vectors.OriginMainCollectionFixture.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.MetadataValue;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.VectorCollection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Review of #505: the vectors index's migration, cache, membership and corruption counter. */
class Review505IndexTest {

  @TempDir Path dir;

  private void copyResource(String resource) throws IOException, URISyntaxException {
    var source =
        Path.of(
                getClass()
                    .getClassLoader()
                    .getResource(resource + "/" + OriginMainCollectionFixture.LOG)
                    .toURI())
            .getParent();
    try (var files = Files.walk(source)) {
      files.forEach(
          from -> {
            var to = dir.resolve(source.relativize(from).toString());
            try {
              if (Files.isDirectory(from)) {
                Files.createDirectories(to);
              } else {
                Files.copy(from, to);
              }
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
    }
    // Preserve the historical tenant/vector mismatch; migrate only the copied manifest format.
    assertThat(
            com.integrallis.vectors.db.storage.ManifestMigration.migrate(
                dir.resolve(OriginMainCollectionFixture.VECTORS)))
        .hasSize(2)
        .allSatisfy(
            result ->
                assertThat(result.outcome())
                    .isEqualTo(
                        com.integrallis.vectors.db.storage.ManifestMigration.Outcome.MIGRATED));
  }

  private MemoryStore openFixtureStore() {
    var store =
        new MemoryStore(
            new FileDocumentStore(dir.resolve(OriginMainCollectionFixture.LOG)),
            VectorCollectionIndex.persistentIn(
                dir.resolve(OriginMainCollectionFixture.VECTORS), DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().semanticOnly());
    store.reindex(List.of(ACME, GLOBEX), OriginMainCollectionFixture::embed);
    return store;
  }

  /**
   * B1: on origin/main Globex's {@code x} was overwritten by Acme's and then rewritten through
   * {@code upsertRecord}, leaving a bare document with Globex's metadata and Acme's vector. The
   * migration must re-embed it from Globex's record, not carry the stored vector over.
   */
  @Test
  void migrationReembedsABareDocumentWhoseVectorAnotherTenantWrote() throws Exception {
    copyResource(OriginMainCollectionFixture.REWRITTEN_RESOURCE);
    for (var pass : List.of("after the migrating reopen", "after a second reopen")) {
      try (var store = openFixtureStore()) {
        assertThat(store.vectorOf(GLOBEX, "x").orElseThrow())
            .as("globex's x %s", pass)
            .containsExactly(OriginMainCollectionFixture.embed(GLOBEX_X));
        assertThat(store.vectorOf(ACME, "x").orElseThrow())
            .as("acme's x %s", pass)
            .containsExactly(OriginMainCollectionFixture.embed(ACME_X));
      }
    }
  }

  /** F1: a delete staged before a cold-cache fill must not come back through the cache. */
  @Test
  void aStagedDeleteStaysDeletedWhenTheCacheIsFilled() {
    var root = dir.resolve("v");
    var unitX = new float[DIMENSION];
    unitX[0] = 1;
    var unitY = new float[DIMENSION];
    unitY[1] = 1;
    try (var index = VectorCollectionIndex.persistentIn(root, DIMENSION)) {
      index.upsert(MemoryRecord.create("x", ACME, MemoryType.SEMANTIC, "x", Map.of(), T0), unitX);
      index.upsert(MemoryRecord.create("y", ACME, MemoryType.SEMANTIC, "y", Map.of(), T0), unitY);
      index.commit();
    }
    try (var index = VectorCollectionIndex.persistentIn(root, DIMENSION)) {
      assertThat(index.delete(ACME, "x")).isTrue();
      assertThat(index.vectorOf(ACME, "y")).as("the cold miss that fills the cache").isPresent();
      assertThat(index.contains(ACME, "x")).as("x before the commit").isFalse();
      assertThat(index.vectorOf(ACME, "x")).as("x's vector before the commit").isEmpty();
      index.commit();
      assertThat(index.contains(ACME, "x")).as("x after the commit").isFalse();
      assertThat(index.vectorOf(ACME, "x")).as("x's vector after the commit").isEmpty();
    }
  }

  /**
   * F2: a record rewritten under another agent of the same segment is one document, so a search of
   * the segment returns it once, as the brute-force index does.
   */
  @Test
  void aRecordMovedToAnotherAgentIsReturnedOnce() {
    var segment = MemoryScope.of("t0", "s0");
    var first =
        MemoryRecord.create("r", segment.withAgent("a1"), MemoryType.SEMANTIC, "r", Map.of(), T0);
    var second =
        MemoryRecord.create("r", segment.withAgent("a2"), MemoryType.SEMANTIC, "r", Map.of(), T0);
    var other = MemoryRecord.create("q", segment, MemoryType.SEMANTIC, "q", Map.of(), T0);
    var brute = new BruteForceVectorIndex(3);
    try (var vectors = VectorCollectionIndex.inMemory(3)) {
      for (var index : List.of(vectors, brute)) {
        index.upsert(first, new float[] {1, 0, 0});
        index.upsert(second, new float[] {1, 0, 0});
        index.upsert(other, new float[] {0, 1, 0});
        index.commit();
      }
      var filter = MemoryFilter.any().inScope(segment);
      var expected = brute.search(new float[] {1, 0, 0}, 2, filter);
      assertThat(expected).extracting(ScoredId::id).containsExactly("r", "q");
      assertThat(vectors.search(new float[] {1, 0, 0}, 2, filter))
          .extracting(ScoredId::id)
          .as("vectors index, after r moved from agent a1 to a2")
          .containsExactly("r", "q");
    }
  }

  /** F3: rewriting a document whose _claims was unreadable takes it out of the count. */
  @Test
  void aRewrittenDocumentLeavesTheMalformedClaimsCount() {
    var root = dir.resolve("v");
    var base = MemoryRecord.create("x", ACME, MemoryType.SEMANTIC, "x", Map.of(), T0);
    var x =
        base.withValidity(
            base.validity()
                .invalidate(
                    InvalidationClaim.of(
                        T0.plusSeconds(10),
                        InvalidationReason.RETRACTED,
                        "w",
                        T0.plusSeconds(20))));
    var collection =
        VectorCollection.builder()
            .dimension(DIMENSION)
            .metric(SimilarityFunction.COSINE)
            .storagePath(root)
            .build();
    var metadata = new LinkedHashMap<>(MemoryFilters.metadataOf(x));
    metadata.put(MemoryFilters.CLAIMS, MetadataValue.of("2:"));
    var unit = new float[DIMENSION];
    unit[0] = 1;
    collection.upsert(
        Document.withHash(
            VectorCollectionIndex.documentId(ACME.segmentKey(), "x"),
            unit,
            x.contentHash(),
            metadata));
    collection.commit();
    collection.close();
    try (var index = VectorCollectionIndex.persistentIn(root, DIMENSION)) {
      var filter =
          MemoryFilter.any().inScope(ACME).validAt(T0.plusSeconds(30)).knownAt(T0.plusSeconds(40));
      index.search(unit, 5, filter);
      assertThat(index.diagnostics()).containsEntry("malformedClaims", "1");
      assertThat(index.upsertRecord(x)).isTrue();
      index.commit();
      index.search(unit, 5, filter);
      assertThat(index.diagnostics())
          .as("after the document was rewritten in the current encoding")
          .containsEntry("malformedClaims", "0");
    }
  }

  /**
   * Re-review of #505: every commit of the collection ends the staging window, the erasure purge's
   * included ({@code compact()} and the generation it pushes out of retention), so the set of
   * deletes since the last commit is empty after it, not kept until the next {@code commit()}.
   */
  @Test
  void compactionEndsTheStagingWindow() {
    var unit = new float[DIMENSION];
    unit[0] = 1;
    try (var index = VectorCollectionIndex.inMemory(DIMENSION)) {
      index.upsert(MemoryRecord.create("x", ACME, MemoryType.SEMANTIC, "x", Map.of(), T0), unit);
      index.commit();
      index.delete(ACME, "x");
      assertThat(index.stagedDeleteCount()).isEqualTo(1);
      index.compact();
      assertThat(index.stagedDeleteCount()).as("in memory, after compact()").isZero();
    }
    try (var index = VectorCollectionIndex.persistentIn(dir.resolve("v"), DIMENSION)) {
      index.upsert(MemoryRecord.create("x", ACME, MemoryType.SEMANTIC, "x", Map.of(), T0), unit);
      index.upsert(MemoryRecord.create("y", ACME, MemoryType.SEMANTIC, "y", Map.of(), T0), unit);
      index.commit();
      index.delete(ACME, "x");
      index.compact();
      assertThat(index.stagedDeleteCount()).as("persistent, after the purge pass").isZero();
      assertThat(index.contains(ACME, "x")).isFalse();
      assertThat(index.contains(ACME, "y")).isTrue();
    }
  }
}
