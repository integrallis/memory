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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: an erasure purge never certifies {@code PURGED} over a persisted vector collection a
 * command left unopened, since that collection still holds whatever text it held.
 */
class UnopenedVectorIndexTest {

  @Test
  void compactRefusesWhenThePersistedCollectionWasLeftUnopened(@TempDir Path dir) {
    var root = dir.resolve("vectors");
    try (var index = VectorCollectionIndex.persistentIn(root, 3)) {
      index.upsert(
          MemoryRecord.create(
              "m1",
              MemoryScope.of("acme", "jordan"),
              MemoryType.SEMANTIC,
              "Quillfeather7Z9",
              Map.of(),
              Instant.parse("2026-03-01T00:00:00Z")),
          new float[] {1, 0, 0});
      index.commit();
    }

    var unopened = new UnopenedVectorIndex(OptionalInt.of(3), Optional.of(root));

    assertThatIllegalStateException().isThrownBy(unopened::compact).withMessageContaining("#317");
  }

  @Test
  void compactIsANoOpWhenThereIsNoCollection(@TempDir Path dir) {
    var unopened =
        new UnopenedVectorIndex(OptionalInt.empty(), Optional.of(dir.resolve("vectors")));

    assertThatCode(unopened::compact).doesNotThrowAnyException();
    assertThatCode(new UnopenedVectorIndex(OptionalInt.empty())::compact)
        .doesNotThrowAnyException();
  }
}
