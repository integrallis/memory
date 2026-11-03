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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A query's documents iterate in the order the dataset gave them. Measured on 2026-11-02: with
 * {@code Map.copyOf} two JVM runs of the projection render sweep selected different turns from the
 * same LongMemEval-S file, because the copy's iteration order is salted per JVM.
 */
class EvalSetQueryOrderTest {

  @Test
  void documentsRelevantAndTimesKeepTheDatasetsOrder() {
    var documents = new LinkedHashMap<String, String>();
    var times = new LinkedHashMap<String, Instant>();
    var relevant = new LinkedHashSet<String>();
    for (var i = 0; i < 64; i++) {
      var id = "s" + (63 - i) + "#" + i;
      documents.put(id, "turn " + i);
      times.put(id, Instant.EPOCH.plusSeconds(i));
      if (i % 3 == 0) {
        relevant.add(id);
      }
    }

    var query = new EvalSet.Query("q", "text", documents, relevant, times, Instant.EPOCH);

    assertThat(List.copyOf(query.documents().keySet()))
        .containsExactlyElementsOf(documents.keySet());
    assertThat(List.copyOf(query.relevant())).containsExactlyElementsOf(relevant);
    assertThat(List.copyOf(query.documentTimes().keySet()))
        .containsExactlyElementsOf(times.keySet());
  }

  @Test
  void theCopiesAreUnmodifiableAndDetachedFromTheCallersMaps() {
    var documents = new LinkedHashMap<String, String>();
    documents.put("a", "x");
    var query =
        new EvalSet.Query(
            "q",
            "text",
            documents,
            new LinkedHashSet<>(List.of("a")),
            new LinkedHashMap<>(),
            Instant.EPOCH);
    documents.put("b", "y");

    assertThat(query.documents()).containsOnlyKeys("a");
    assertThatThrownBy(() -> query.documents().put("c", "z"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
