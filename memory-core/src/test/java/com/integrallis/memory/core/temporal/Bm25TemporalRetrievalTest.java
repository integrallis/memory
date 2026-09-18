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
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.temporal.TemporalQuery;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Bm25TemporalRetrievalTest {
  private static Map<String, Object> event(String id, String key, String value, String text) {
    var event =
        new LinkedHashMap<String, Object>(
            Map.of(
                "id",
                id,
                "key",
                key,
                "value",
                value,
                "text",
                text,
                "source",
                "owner",
                "recorded_at",
                0L,
                "valid_from",
                0L,
                "metadata_status",
                "verified",
                "supersedes",
                List.of()));
    event.put("valid_to", null);
    return event;
  }

  private static Map<String, Object> policy(String cardinality) {
    return Map.of(
        "writers", List.of("owner"), "resolvers", List.of("owner"), "cardinality", cardinality);
  }

  @Test
  void actualBm25ScoreIsReturnedWithoutAnyVectorsOrRankFusion() {
    var memory = new StructuredTemporalMemory(Map.of("key", policy("one")));
    memory.ingestEvents(List.of(event("one", "key", "needle", "needle")));
    var result = memory.retrieve(new TemporalQuery("needle", 0, 0, 1, 1, "alias_bm25"), Map.of());
    assertThat(result.get("hits")).isEqualTo(List.of("one"));
    var scores = (Map<?, ?>) result.get("scores");
    assertThat(((Number) scores.get("one")).doubleValue())
        .isCloseTo(Math.log(4.0 / 3), within(1e-12));
    assertThat(result.get("mode")).isEqualTo("alias_bm25");
    var diagnostics = (Map<?, ?>) result.get("diagnostics");
    assertThat(((Number) diagnostics.get("dense_documents_scored")).intValue()).isZero();
    assertThat(((Number) diagnostics.get("bm25_documents_scored")).intValue()).isEqualTo(1);
  }

  @Test
  void oldLexicalAnchorFindsTerseApplicableSuccessor() {
    var memory = new StructuredTemporalMemory(Map.of("key", policy("one")));
    var old = event("old", "key", "A", "legacy database escalation instructions A");
    var newer = event("new", "key", "B", "B");
    newer.put("recorded_at", 1L);
    newer.put("valid_from", 1L);
    newer.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(old, newer));
    var result =
        memory.retrieve(
            new TemporalQuery("legacy database escalation", 2, 2, 1, 1, "alias_bm25"), Map.of());
    assertThat(result.get("hits")).isEqualTo(List.of("new"));
    assertThat(((Map<?, ?>) result.get("diagnostics")).get("anchor_ids")).isEqualTo(List.of("old"));
  }

  @Test
  void truncatedMultivaluesAndEntirelyOmittedSelectedKeysAreNeverReportedComplete() {
    var memory = new StructuredTemporalMemory(Map.of("a", policy("many"), "b", policy("one")));
    memory.ingestEvents(
        List.of(
            event("a1", "a", "A", "needle A"),
            event("a2", "a", "B", "needle B"),
            event("b1", "b", "C", "needle C")));
    var result = memory.retrieve(new TemporalQuery("needle", 0, 0, 1, 3, "alias_bm25"), Map.of());
    assertThat(result.get("hits")).isEqualTo(List.of("a1"));
    assertThat(result.get("status")).isEqualTo("needs_review");
    assertThat(result.get("support_complete_for_selected_keys")).isEqualTo(false);
    assertThat(result.get("incomplete_keys")).isEqualTo(List.of("a", "b"));
    var complete = memory.retrieve(new TemporalQuery("needle", 0, 0, 3, 3, "alias_bm25"), Map.of());
    assertThat(complete.get("support_complete_for_selected_keys")).isEqualTo(true);
    assertThat(complete.get("hits")).isEqualTo(List.of("a1", "a2", "b1"));
  }
}
