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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The store {@code ReopenOriginMainCollectionTest} reopens (#500): a document log and a persistent
 * vectors collection written by origin/main at 5059f3ff, the last commit that keyed the collection
 * by bare record id. Committed under {@code src/test/resources/origin-main-5059f3ff/}.
 *
 * <p>Globex writes {@code x} and {@code y}, then Acme writes its own {@code x}. On that encoding
 * Acme's {@code x} replaced Globex's document, so the collection holds Acme's {@code x} and
 * Globex's {@code y}, while the log holds all three records.
 *
 * <p>The second fixture, {@link #REWRITTEN_RESOURCE}, is written the same way by {@link
 * #writeRewritten}, with {@code MEMORY_WRITE_ORIGIN_MAIN_REWRITTEN_FIXTURE=<dir>}.
 *
 * <p>Regenerate only from a checkout of 5059f3ff (a later build writes the new encoding, which is
 * not what the fixture is for): {@code MEMORY_WRITE_ORIGIN_MAIN_FIXTURE=<dir> ./gradlew
 * :memory-store-vectors:test --tests '*OriginMainCollectionFixture' --rerun}.
 */
class OriginMainCollectionFixture {

  static final MemoryScope ACME = MemoryScope.of("acme", "jordan");
  static final MemoryScope GLOBEX = MemoryScope.of("globex", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final int DIMENSION = 8;
  static final String ACME_X = "Acme ships the release on Monday.";
  static final String GLOBEX_X = "Globex ships the release on Friday.";
  static final String GLOBEX_Y = "Globex hosts the retro on Thursday.";

  /** The resource directory the fixture is committed under. */
  static final String RESOURCE = "origin-main-5059f3ff";

  static final String LOG = "memories.log";
  static final String VECTORS = "vectors";

  /** Each fixture text on its own axis: what the fixture was embedded with, and reindexed with. */
  static float[] embed(String text) {
    var v = new float[DIMENSION];
    v[
            switch (text) {
              case ACME_X -> 0;
              case GLOBEX_X -> 1;
              case GLOBEX_Y -> 2;
              default -> 3 + Math.floorMod(text.hashCode(), DIMENSION - 3);
            }] =
        1;
    return v;
  }

  static void write(Path dir) {
    try {
      Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    try (var store =
        new MemoryStore(
            new FileDocumentStore(dir.resolve(LOG)),
            VectorCollectionIndex.persistentIn(dir.resolve(VECTORS), DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var admission = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
      admit(store, admission, "x", GLOBEX, GLOBEX_X);
      admit(store, admission, "y", GLOBEX, GLOBEX_Y);
      admit(store, admission, "x", ACME, ACME_X);
    }
  }

  private static void admit(
      MemoryStore store, AdmissionSettings admission, String id, MemoryScope scope, String text) {
    store.admit(
        MemoryRecord.create(
            id, scope, MemoryType.SEMANTIC, text, Map.of(WriteAuthority.KEY, "HUMAN"), T0),
        embed(text),
        admission,
        d -> {},
        T0,
        MemoryStore.CandidateAccess.system("fixture"));
  }

  /**
   * The resource directory of the second fixture (review of #505): Globex writes {@code x}, Acme
   * writes its own {@code x} (replacing Globex's document), then Globex's {@code x} is invalidated.
   * On origin/main the invalidation went through {@code upsertRecord}, which kept the document's
   * vector, Acme's, and wrote Globex's metadata over it: a bare document claiming Globex's record
   * with Acme's embedding.
   */
  static final String REWRITTEN_RESOURCE = "origin-main-5059f3ff-rewritten";

  static void writeRewritten(Path dir) {
    try {
      Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    try (var store =
        new MemoryStore(
            new FileDocumentStore(dir.resolve(LOG)),
            VectorCollectionIndex.persistentIn(dir.resolve(VECTORS), DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var admission = AdmissionSettings.defaults().withoutSemanticDedup().withoutExactDedup();
      admit(store, admission, "x", GLOBEX, GLOBEX_X);
      admit(store, admission, "x", ACME, ACME_X);
      store.invalidate(GLOBEX, "x", T0.plusSeconds(10));
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(
      named = "MEMORY_WRITE_ORIGIN_MAIN_REWRITTEN_FIXTURE",
      matches = ".+")
  void writeTheRewrittenFixture() {
    writeRewritten(Path.of(System.getenv("MEMORY_WRITE_ORIGIN_MAIN_REWRITTEN_FIXTURE")));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "MEMORY_WRITE_ORIGIN_MAIN_FIXTURE", matches = ".+")
  void writeTheFixture() {
    write(Path.of(System.getenv("MEMORY_WRITE_ORIGIN_MAIN_FIXTURE")));
  }
}
