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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** LoCoMo as raw turns, read from the C3/C5 haystack file's shape (#723). */
class TurnHaystackEvalSetTest {

  private static final String CONVERSATION_A =
      """
      {"dataset": "locomo", "id": "conv-a", "derivatives": {"observation": [], "summary": []}, \
      "turns": [\
      {"id": "D1:1", "text": "Ann said, \\"Hi\\"", "time": "2023-05-08T13:56:00Z"}, \
      {"id": "D1:2", "text": "Bo said, \\"I moved to Oslo\\"", "time": "2023-05-08T13:56:01Z"}, \
      {"id": "D2:1", "text": "Bo said, \\"I moved to Rome\\"", "time": "2023-07-01T09:00:00Z"}], \
      "queries": [\
      {"id": "conv-a/qa0", "text": "Where does Bo live?", "category": "1", "gold": ["D2:1"], \
      "answers": ["Rome"], "askedAt": "2023-07-02T09:00:00Z"}, \
      {"id": "conv-a/qa1", "text": "Where did Bo move first?", "category": "2", \
      "gold": ["D1:2", "D2:1"], "answers": ["Oslo"], "askedAt": "2023-07-02T09:00:00Z"}]}
      """
          .strip();

  private static final String CONVERSATION_B =
      """
      {"dataset": "locomo", "id": "conv-b", "derivatives": {}, \
      "turns": [{"id": "D1:1", "text": "Cy said, \\"Hello\\"", "time": "2023-01-01T00:00:00Z"}], \
      "queries": [{"id": "conv-b/qa0", "text": "Who greeted?", "category": "1", "gold": ["D1:1"], \
      "answers": ["Cy"], "askedAt": "2023-01-02T00:00:00Z"}]}
      """
          .strip();

  @Test
  void eachQuestionSearchesItsOwnConversationsDatedTurns(@TempDir Path dir) throws Exception {
    var file = dir.resolve("locomo.jsonl");
    Files.write(file, List.of(CONVERSATION_A, CONVERSATION_B));

    var set = TurnHaystackEvalSet.locomo(file, 100);

    assertThat(set.name()).isEqualTo("locomo-turns[3]");
    var queries = set.queries();
    assertThat(queries)
        .extracting(EvalSet.Query::id)
        .containsExactly("conv-a/qa0", "conv-a/qa1", "conv-b/qa0");
    var first = queries.get(0);
    assertThat(first.text()).isEqualTo("Where does Bo live?");
    assertThat(first.documents()).containsOnlyKeys("D1:1", "D1:2", "D2:1");
    assertThat(first.documents().get("D1:2")).isEqualTo("Bo said, \"I moved to Oslo\"");
    assertThat(first.relevant()).containsExactly("D2:1");
    assertThat(first.isTimed()).isTrue();
    assertThat(first.timeOf("D2:1")).isEqualTo(Instant.parse("2023-07-01T09:00:00Z"));
    assertThat(first.askedAt()).isEqualTo(Instant.parse("2023-07-02T09:00:00Z"));
    assertThat(queries.get(1).relevant()).containsExactly("D1:2", "D2:1");
    assertThat(queries.get(2).documents()).containsOnlyKeys("D1:1");
  }

  @Test
  void theLimitCountsQuestionsInFileOrder(@TempDir Path dir) throws Exception {
    var file = dir.resolve("locomo.jsonl");
    Files.write(file, List.of(CONVERSATION_A, CONVERSATION_B));

    assertThat(TurnHaystackEvalSet.locomo(file, 1).queries())
        .extracting(EvalSet.Query::id)
        .containsExactly("conv-a/qa0");
  }

  @Test
  void beamHaystacksLoadUnderTheirOwnName(@TempDir Path dir) throws Exception {
    var file = dir.resolve("beam.jsonl");
    Files.writeString(file, CONVERSATION_B.replace("\"locomo\"", "\"beam\""));

    var set = TurnHaystackEvalSet.beam(file, 10);

    assertThat(set.name()).isEqualTo("beam-turns[1]");
    assertThat(set.provenance()).contains("BEAM");
    assertThat(set.queries().get(0).isTimed()).isTrue();
    assertThatThrownBy(() -> TurnHaystackEvalSet.locomo(file, 10))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("expected locomo haystacks");
  }

  @Test
  void anotherDatasetsHaystackIsRefused(@TempDir Path dir) throws Exception {
    var file = dir.resolve("other.jsonl");
    Files.writeString(file, CONVERSATION_B.replace("\"locomo\"", "\"longmemeval-s\""));

    assertThatThrownBy(() -> TurnHaystackEvalSet.locomo(file, 10))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("expected locomo haystacks");
  }
}
