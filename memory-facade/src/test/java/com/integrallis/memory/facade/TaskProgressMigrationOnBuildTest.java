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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.TaskGraph;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #614 item 2: a writer built over a store holding tasks written before the progress key existed
 * migrates them once, as part of building; a reader never rewrites.
 */
class TaskProgressMigrationOnBuildTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");

  @Test
  void aWriterBuiltOverLegacyTasksMovesTheirProgressAndAReaderDoesNot() {
    var documents = new InMemoryDocumentStore();
    var index = new BruteForceVectorIndex(4);
    // Not closed until the end: closing an in-memory document store empties it.
    var first =
        Memory.builder()
            .embedder(EMBEDDER)
            .documentStore(documents)
            .vectorIndex(index)
            .resumeErasuresOnBuild(false)
            .build();
    {
      // Stored before the key existed, through the engine's direct write.
      first
          .engine()
          .remember(
              MemoryRecord.create(
                  "t1",
                  SCOPE,
                  AgentTypes.TASK,
                  "Rotate the key.",
                  Map.of("status", "in-progress"),
                  Instant.parse("2026-12-01T00:00:00Z")),
              new float[] {1, 0, 0, 0});
      assertThat(first.engine().taskProgressMigrated()).isEqualTo(-1);
    }
    var reader =
        Memory.builder()
            .embedder(EMBEDDER)
            .documentStore(documents)
            .vectorIndex(index)
            .resumeErasuresOnBuild(false)
            .build();
    {
      assertThat(reader.engine().get(SCOPE, "t1").orElseThrow().metadata())
          .containsEntry("status", "in-progress");
    }
    var writer =
        Memory.builder().embedder(EMBEDDER).documentStore(documents).vectorIndex(index).build();
    {
      assertThat(writer.engine().taskProgressMigrated()).isEqualTo(1);
      assertThat(writer.engine().get(SCOPE, "t1").orElseThrow().metadata())
          .containsEntry(TaskGraph.PROGRESS_KEY, "in-progress")
          .doesNotContainKey("status");
    }
    try (var again =
        Memory.builder().embedder(EMBEDDER).documentStore(documents).vectorIndex(index).build()) {
      assertThat(again.engine().taskProgressMigrated()).isZero();
    } finally {
      first.close();
      reader.close();
      writer.close();
    }
  }
}
