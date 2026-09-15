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
package com.integrallis.memory.core.temporal;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.TemporalQuery;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;

class StructuredConformanceTest {
  @Test
  void all234OriginalSchedulesAgreeWithThePinnedV2Oracle() throws IOException {
    try (var compressed = getClass().getResourceAsStream("original-schedule-v2.json.gz")) {
      assertThat(compressed).isNotNull();
      try (var source = new GZIPInputStream(compressed)) {
        var fixture =
            new ObjectMapper().readValue(source, new TypeReference<Map<String, Object>>() {});
        var memories = new LinkedHashMap<String, StructuredTemporalMemory>();
        for (var example : TemporalFields.objects(fixture.get("cases"))) {
          var memory = new StructuredTemporalMemory(TemporalFields.object(example.get("policies")));
          memory.ingestEvents(TemporalFields.objects(example.get("documents")));
          memories.put((String) example.get("id"), memory);
        }
        var vectors = vectors(fixture.get("vectors"));
        var queries = TemporalFields.objects(fixture.get("queries"));
        assertThat(queries).hasSize(234);
        for (var row : queries) {
          var request = TemporalFields.object(row.get("query"));
          var query =
              new TemporalQuery(
                  (String) request.get("question"),
                  number(request, "valid_at"),
                  number(request, "known_at"),
                  (int) number(request, "k"),
                  (int) number(request, "candidate_limit"),
                  (String) request.get("mode"));
          var actual = memories.get(row.get("case_id")).retrieve(query, vectors);
          assertThat(actual)
              .as("%s %s k%d", row.get("case_id"), query.mode(), query.k())
              .isEqualTo(StructuredData.copy(row.get("expected")));
        }
      }
    }
  }

  @Test
  void everyPinnedPythonLifecycleReceiptSnapshotAndQueryAgrees() throws IOException {
    try (var source = getClass().getResourceAsStream("lifecycle-conformance.json")) {
      assertThat(source).isNotNull();
      var fixture =
          new ObjectMapper().readValue(source, new TypeReference<Map<String, Object>>() {});
      var cases = TemporalFields.objects(fixture.get("cases"));
      assertThat(cases).hasSize(12);
      for (var example : cases) {
        var memory = new StructuredTemporalMemory(TemporalFields.object(example.get("policies")));
        for (var operation : TemporalFields.objects(example.get("operations"))) {
          var event = TemporalFields.object(operation.get("event"));
          var receipts =
              operation.get("type").equals("evidence")
                  ? memory.ingestEvents(List.of(event))
                  : memory.resolvePending(List.of(event));
          assertThat(receipts.getFirst())
              .as("%s receipt %s", example.get("id"), event.get("id"))
              .isEqualTo(StructuredData.copy(operation.get("expected_receipt")));
        }
        assertThat(memory.snapshot())
            .as("%s snapshot", example.get("id"))
            .isEqualTo(StructuredData.copy(example.get("expected_snapshot")));
        var vectors = vectors(example.get("vectors"));
        for (var request : TemporalFields.objects(example.get("queries"))) {
          var query =
              new TemporalQuery(
                  (String) request.get("question"),
                  number(request, "valid_at"),
                  number(request, "known_at"),
                  (int) number(request, "k"),
                  (int) number(request, "candidate_limit"),
                  (String) request.get("mode"));
          var result = memory.retrieve(query, vectors);
          for (var expected : TemporalFields.object(request.get("expected")).entrySet()) {
            assertThat(result.get(expected.getKey()))
                .as("%s query %s", example.get("id"), expected.getKey())
                .isEqualTo(StructuredData.copy(expected.getValue()));
          }
        }
      }
    }
  }

  static Map<String, double[]> vectors(Object value) {
    var result = new LinkedHashMap<String, double[]>();
    for (var entry : TemporalFields.object(value).entrySet()) {
      var array = (List<?>) entry.getValue();
      result.put(
          entry.getKey(), array.stream().mapToDouble(v -> ((Number) v).doubleValue()).toArray());
    }
    return result;
  }

  static long number(Map<String, Object> value, String key) {
    return ((Number) value.get(key)).longValue();
  }
}
