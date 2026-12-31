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
package com.integrallis.memory.bench.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HotpotQA and 2WikiMultihopQA key documents by article title, and titles carry commas ("Paris,
 * Texas"), which a record id may not since #696. The loader maps each title to a record id that is
 * comma-free, reversible and collision-free, and labels gold with the same mapping, so a relevant
 * title is matched exactly.
 */
class SupportingFactsRecordIdTest {

  private static final String RECORD =
      """
      [{"_id": "q1", "question": "Which Paris?", \
      "context": [["Paris, Texas", ["A city in Lamar County."]], \
      ["Paris%2C Texas", ["A title that already looks encoded."]], \
      ["Paris", ["The capital of France."]]], \
      "supporting_facts": [["Paris, Texas", 0], ["Paris%2C Texas", 0]]}]
      """;

  @Test
  void titlesWithCommasLoadAsCommaFreeIdsAndGoldMatchesExactly(@TempDir Path dir) throws Exception {
    var file = dir.resolve("hotpot.json");
    Files.writeString(file, RECORD);

    var query = SupportingFactsEvalSet.load("hotpotqa", "test", file, 10).queries().get(0);

    assertThat(query.documents().keySet()).allMatch(id -> id.indexOf(',') < 0);
    assertThat(query.documents()).hasSize(3);
    assertThat(query.relevant())
        .containsExactly(
            SupportingFactsEvalSet.recordId("Paris, Texas"),
            SupportingFactsEvalSet.recordId("Paris%2C Texas"));
    // The text the store and the embedder see still names the title as published.
    assertThat(query.documents().get(SupportingFactsEvalSet.recordId("Paris, Texas")))
        .startsWith("Paris, Texas.");
    // Decoding gives back each title.
    assertThat(query.documents().keySet().stream().map(SupportingFactsEvalSet::title))
        .containsExactly("Paris, Texas", "Paris%2C Texas", "Paris");
  }

  @Test
  void theMappingIsReversibleAndCollisionFree() {
    var titles =
        List.of("", ",", "%", "%2C", "%25", ",,", "%2C,", "a,b", "a%2Cb", "a%252Cb", "Paris");
    var ids = new HashSet<String>();
    for (var title : titles) {
      var id = SupportingFactsEvalSet.recordId(title);
      assertThat(id).doesNotContain(",");
      assertThat(SupportingFactsEvalSet.title(id)).isEqualTo(title);
      assertThat(ids.add(id)).as("collision on %s", title).isTrue();
    }
    assertThat(SupportingFactsEvalSet.recordId("Paris")).isEqualTo("Paris");
  }

  @Test
  void aMappedIdIsStoredAndRecalledByTheRealStore(@TempDir Path dir) throws Exception {
    var file = dir.resolve("hotpot.json");
    Files.writeString(file, RECORD);
    var query = SupportingFactsEvalSet.load("hotpotqa", "test", file, 10).queries().get(0);
    var scope = MemoryScope.of("bench", "eval");
    try (var store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(2))) {
      var i = 0;
      for (var entry : query.documents().entrySet()) {
        store.remember(
            MemoryRecord.create(
                entry.getKey(),
                scope,
                MemoryType.SEMANTIC,
                entry.getValue(),
                Map.of(),
                EvalSet.TIMELESS.minusSeconds(86400)),
            new float[] {1, i++});
      }
      var returned =
          store
              .recall(scope, "Paris", new float[] {1, 0}, 3, MemoryFilter.any(), Instant.now())
              .stream()
              .map(MemoryRecord::id)
              .toList();
      assertThat(Set.copyOf(returned)).isEqualTo(query.documents().keySet());
    }
  }

  @Test
  void aQueryRefusesADocumentIdTheStoreWouldRefuse() {
    assertThatThrownBy(() -> new EvalSet.Query("q", "text", Map.of("a,b", "body"), Set.of("a,b")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("a,b");
  }
}
