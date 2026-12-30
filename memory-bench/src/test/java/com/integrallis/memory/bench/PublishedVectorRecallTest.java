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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PublishedVectorRecallTest {
  @TempDir Path root;

  private Path matrix(String name, int rows) throws Exception {
    var random = new Random(186);
    var bytes = ByteBuffer.allocate(16 + rows * 4 * 4).order(ByteOrder.LITTLE_ENDIAN);
    bytes.putInt(0x4D564543).putInt(1).putInt(rows).putInt(4);
    for (int i = 0; i < rows * 4; i++)
      bytes.putFloat(i >= (rows - 1) * 4 ? 0 : random.nextFloat() * 2 - 1);
    return Files.write(root.resolve(name), bytes.array());
  }

  @Test
  void allNativeQueriesAndBothCutoffsAreObservedAgainstTheActualIndex() throws Exception {
    var train = matrix("train", 64);
    var queries = matrix("queries", 3);
    for (String arm : new String[] {"brute", "hnsw"}) {
      PublishedVectorRecall.run(
          arm, train, queries, root.resolve(arm), 64, 3, 4, 1, "0".repeat(40));
      var mapper = new ObjectMapper();
      var result = mapper.readTree(root.resolve(arm).resolve("result.json").toFile());
      assertThat(result.get("status").asText()).isEqualTo("complete");
      assertThat(result.get("kind").asText()).isEqualTo("synthetic-control");
      assertThat(result.get("indexed").asInt()).isEqualTo(64);
      assertThat(result.get("zeroTrainRows").toString()).isEqualTo("[63]");
      assertThat(result.get("zeroQueryRows").toString()).isEqualTo("[2]");
      var rows = Files.readAllLines(root.resolve(arm).resolve("queries.jsonl"));
      assertThat(rows).hasSize(6);
      for (int i = 0; i < rows.size(); i++) {
        var row = mapper.readTree(rows.get(i));
        assertThat(row.get("query").asInt()).isEqualTo(i / 2);
        assertThat(row.get("k").asInt()).isEqualTo(i % 2 == 0 ? 10 : 40);
        assertThat(row.get("hits").size()).isEqualTo(row.get("k").asInt());
        assertThat(row.get("searchNanos").asLong()).isPositive();
      }
    }
    var exact = Files.readAllLines(root.resolve("brute/queries.jsonl"));
    var approximate = Files.readAllLines(root.resolve("hnsw/queries.jsonl"));
    var mapper = new ObjectMapper();
    for (int i = 0; i < exact.size(); i++) {
      var expected = mapper.readTree(exact.get(i)).get("hits");
      var actual = mapper.readTree(approximate.get(i)).get("hits");
      for (int j = 0; j < expected.size(); j++) {
        assertThat(actual.get(j).get("id").asText()).isEqualTo(expected.get(j).get("id").asText());
        assertThat(actual.get(j).get("score").asDouble())
            .isCloseTo(
                expected.get(j).get("score").asDouble(), org.assertj.core.data.Offset.offset(1e-6));
      }
    }
    assertThat(Files.readString(root.resolve("hnsw/configuration.txt")))
        .contains("indexType=HNSW", "adapter-managed defaults");
  }

  @Test
  void refusesOldOutputAndAnUnqualifiedAlgorithm() throws Exception {
    var train = matrix("train", 64);
    var queries = matrix("queries", 3);
    var existing = Files.createDirectory(root.resolve("existing"));
    assertThatThrownBy(
            () ->
                PublishedVectorRecall.run(
                    "brute", train, queries, existing, 64, 3, 4, 1, "0".repeat(40)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                PublishedVectorRecall.run(
                    "flat", train, queries, root.resolve("flat"), 64, 3, 4, 1, "0".repeat(40)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
