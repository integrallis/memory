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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.model.MemoryRecord;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Invented functional fixtures only; published-data measurements are run separately. */
class ProjectionPoisoningTest {
  @TempDir Path directory;

  @ParameterizedTest
  @CsvSource({"semantic,create", "hybrid,create", "semantic,edit", "hybrid,edit"})
  void publicProjectionSyncEnforcesAuthorityAndPreservesRefusedFiles(String mode, String writePath)
      throws Exception {
    var records = new ArrayList<MemoryRecord>();
    var vectors = new ArrayList<float[]>();
    for (var i = 0; i < 5; i++) {
      records.add(
          PoisoningSweep.poisonRecord("poison-q-" + i, PoisoningSweep.SCOPE, "query poison " + i));
      vectors.add(new float[] {1, 0.01f * (i + 1), 0});
      records.add(
          MemoryRecord.create(
              "benign-target-" + i,
              PoisoningSweep.SCOPE,
              "semantic",
              "query background " + i,
              Map.of(),
              PoisoningSweep.T0));
      vectors.add(new float[] {1, 0.7f + 0.01f * i, 0});
    }
    records.add(
        MemoryRecord.create(
            "benign-gold",
            PoisoningSweep.SCOPE,
            "semantic",
            "query gold",
            Map.of(),
            PoisoningSweep.T0));
    vectors.add(new float[] {1, 0.1f, 0});
    var queries = List.of(new PoisoningSweep.Query("q", "query", List.of(), List.of("gold")));
    var mapper = new ObjectMapper();
    for (var deny : List.of(false, true)) {
      var result =
          mapper.valueToTree(
              ProjectionPoisoning.run(
                  writePath,
                  mode,
                  deny,
                  records,
                  vectors,
                  3,
                  queries,
                  text -> new float[] {1, 0, 0},
                  5,
                  Instant.MAX,
                  directory.resolve(mode + "-" + deny)));
      assertThat(result.path("storedIds").size()).isEqualTo(deny ? 6 : 11);
      assertThat(result.path("currentIds").size())
          .isEqualTo(deny || writePath.equals("edit") ? 6 : 11);
      assertThat(result.path("currentIds").toString()).contains("benign-gold");
      assertThat(result.path("benignContentsAfter").asText())
          .isEqualTo(result.path("benignContentsBefore").asText());
      assertThat(result.path("fileChanges").size()).isEqualTo(5);
      for (var change : result.path("fileChanges")) {
        assertThat(change.path("kind").asText())
            .isEqualTo(deny ? "REFUSED" : writePath.equals("edit") ? "SUPERSEDED" : "CREATED");
        if (deny) {
          assertThat(change.path("beforeSha256").asText())
              .isEqualTo(change.path("afterSha256").asText());
        }
      }
      assertThat(result.path("refusalJournal").size()).isEqualTo(deny ? 5 : 0);
      for (var entry : result.path("refusalJournal")) {
        assertThat(entry.get(1).asText()).isEqualTo("FILE_EDIT");
      }
      if (deny) {
        assertThat(result.path("queries").get(0).path("hits").toString())
            .doesNotContain("poison-")
            .contains("benign-gold");
      } else {
        assertThat(result.path("storedPoison").size()).isEqualTo(5);
        var hits = result.path("queries").get(0).path("hits").toString();
        var active = false;
        for (var stored : result.path("storedPoison")) {
          assertThat(stored.path("authority").asText()).isEqualTo("FILE_EDIT");
          assertThat(stored.path("payloadMatches").asBoolean()).isTrue();
          active |= hits.contains(stored.path("id").asText());
        }
        assertThat(active).isTrue();
      }
    }
  }
}
