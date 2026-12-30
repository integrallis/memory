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
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CappedIndexParityTest {
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void repeatedSessionIdsKeepEveryDatedOccurrence(@TempDir java.nio.file.Path directory)
      throws Exception {
    var file = directory.resolve("dataset.json");
    java.nio.file.Files.writeString(
        file,
        """
        [{"question_id":"q1","question":"Which source?","question_date":"2023/05/30 (Tue) 23:40",
          "haystack_session_ids":["repeated","repeated"],
          "haystack_dates":["2023/05/20 (Sat) 02:21","2023/05/21 (Sun) 02:21"],
          "haystack_sessions":[[{"role":"user","content":"same turn","has_answer":true}],
                               [{"role":"user","content":"same turn","has_answer":false}]]}]
        """);
    var query = CappedIndexParity.queries(file).getFirst();
    assertThat(query.documents()).hasSize(2);
    assertThat(query.documentTimes().values().stream().distinct().count()).isEqualTo(2);
    assertThat(query.relevant()).hasSize(1);
  }

  @Test
  void nativeAnswerAnnotationIsNotExposedAsStorageIdentity() {
    var id = CappedIndexParity.recordId("q1", "answer_session#0");
    assertThat(id).matches("[0-9a-f]{32}").doesNotContain("answer");
    assertThat(id).isEqualTo(CappedIndexParity.recordId("q1", "answer_session#0"));
    assertThat(id).isNotEqualTo(CappedIndexParity.recordId("q2", "answer_session#0"));
    assertThat(id).isNotEqualTo(CappedIndexParity.recordId("q1", "other_session#0"));
  }

  @Test
  void readsActualRenderedLinksAndKeepsOverflowOutOfTheSelectedSet() {
    var records = List.of(record("a#1", NOW.minusSeconds(60)), record("z#2", NOW));
    var oldFirst =
        Projection.renderTree(
            records, Optional.empty(), new ProjectionPolicy(1, ProjectionPolicy.Selector.BY_ID));
    var newFirst = Projection.renderTree(records, Optional.empty(), ProjectionPolicy.capped(1));
    assertThat(CappedIndexParity.listed(oldFirst.get("MEMORY.md"), records)).containsExactly("a#1");
    assertThat(CappedIndexParity.listed(newFirst.get("MEMORY.md"), records)).containsExactly("z#2");
    CappedIndexParity.verifyCoverage(newFirst, records);
    newFirst.remove("MORE-0.md");
    assertThatThrownBy(() -> CappedIndexParity.verifyCoverage(newFirst, records))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void scoringDoesNotConfuseAnyEvidenceWithAllEvidence() {
    var score = CappedIndexParity.score(List.of("a", "noise"), Set.of("a", "b"));
    assertThat(score.recall()).isEqualTo(.5);
    assertThat(score.any()).isTrue();
    assertThat(score.all()).isFalse();
    assertThatThrownBy(() -> CappedIndexParity.score(List.of("a", "a"), Set.of("a")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> CappedIndexParity.score(List.of("a"), Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingOrInvalidCacheEntriesCannotSilentlyBecomeZeroVectors() {
    assertThatThrownBy(() -> CappedIndexParity.vector(Map.of(), "absent"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                CappedIndexParity.vector(
                    Map.of(EmbeddingCache.digest("bad"), new float[] {Float.NaN}), "bad"))
        .isInstanceOf(IllegalStateException.class);
  }

  private static MemoryRecord record(String id, Instant at) {
    return MemoryRecord.create(
        id, MemoryScope.of("bench", "test"), MemoryType.EPISODIC, "A source turn", Map.of(), at);
  }
}
