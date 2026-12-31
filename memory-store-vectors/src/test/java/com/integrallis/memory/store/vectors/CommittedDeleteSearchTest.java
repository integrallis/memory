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
import com.integrallis.memory.api.query.ScoredId;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #460: a search must not serve a record whose delete was committed before the search began. An
 * erased record's vector stayed returned by a direct search while {@code contains} already said it
 * was gone (CI run 53036299094): the engine's pass can read a generation that has not caught up
 * with a committed delete. The check below has no false positive: an id is counted only once its
 * delete and commit have both returned, and only searches that began after that are checked.
 */
class CommittedDeleteSearchTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "channel");
  private static final Instant T0 = Instant.parse("2026-12-31T00:00:00Z");
  private static final float[] SAME = {1, 0, 0};

  private static MemoryRecord record(String id) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "memory " + id, Map.of(), T0);
  }

  /**
   * The window itself, made deterministic: {@code commitCollection} has committed the collection
   * (the delete is published) and cleared the staged deletes, while the record's logged version is
   * still held. A search in that window must not serve the record from the log.
   */
  @Test
  void aSearchInTheCommitWindowDoesNotServeADeletedLoggedRecord(@TempDir Path root)
      throws Exception {
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      for (int i = 0; i < 32; i++) index.upsert(record("kept-" + i), SAME);
      index.commit();
      index.compact(); // the kept records in a generation, so the next commit only logs
      index.upsert(record("erased"), SAME);
      index.commit(); // logged, not yet folded
      index.delete(SCOPE, "erased");
      ((com.integrallis.vectors.db.VectorCollection) field(index, "collection")).commit();
      ((Set<?>) field(index, "stagedDeletes")).clear();
      assertThat(((Map<?, ?>) field(index, "logged"))).isNotEmpty();
      assertThat(index.contains(SCOPE, "erased")).isFalse();
      assertThat(index.search(SAME, 64)).extracting(ScoredId::id).doesNotContain("erased");
    }
  }

  private static Object field(Object target, String name) throws Exception {
    var field = VectorCollectionIndex.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  @Test
  @Timeout(120)
  void aSearchNeverServesARecordWhoseDeleteWasCommittedBeforeItBegan(@TempDir Path root)
      throws Exception {
    try (var index = VectorCollectionIndex.persistentIn(root, 3);
        var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 32; i++) index.upsert(record("kept-" + i), SAME);
      index.commit();
      Set<String> gone = ConcurrentHashMap.newKeySet();
      var done = new AtomicBoolean();
      var writer =
          pool.submit(
              () -> {
                for (int i = 0; i < 150; i++) {
                  var id = "erased-" + i;
                  index.upsert(record(id), SAME);
                  index.commit(); // into the write log, not yet a generation
                  index.delete(SCOPE, id);
                  // Erasure's path: compaction commits the collection with the delete still
                  // staged and the record still in the log.
                  if (i % 2 == 0) index.compact();
                  else index.commit();
                  gone.add(id);
                }
                done.set(true);
                return null;
              });
      var violations = new ArrayList<String>();
      while (!done.get()) {
        var before = Set.copyOf(gone);
        List<ScoredId> hits = index.search(SAME, 64);
        for (var hit : hits) {
          if (before.contains(hit.id())) violations.add(hit.id());
        }
      }
      writer.get(60, TimeUnit.SECONDS);
      assertThat(violations).as("ids served after their delete was committed").isEmpty();
      for (var id : gone) assertThat(index.contains(SCOPE, id)).isFalse();
    }
  }
}
