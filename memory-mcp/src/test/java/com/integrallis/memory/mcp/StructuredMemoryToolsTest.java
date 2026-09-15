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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.facade.StructuredMemorySession;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StructuredMemoryToolsTest {
  private static Map<String, Object> event() {
    var event = new LinkedHashMap<String, Object>();
    event.put("id", "old");
    event.put("source", "owner");
    event.put("key", "address");
    event.put("value", "Oak");
    event.put("text", "Use Oak");
    event.put("recorded_at", 0L);
    event.put("valid_from", 0L);
    event.put("valid_to", null);
    event.put("metadata_status", "verified");
    event.put("supersedes", List.of());
    return event;
  }

  private static Map<String, Object> query() {
    return Map.of(
        "question",
        "Address?",
        "validAt",
        1,
        "knownAt",
        1L,
        "k",
        1,
        "candidateLimit",
        6,
        "mode",
        "alias");
  }

  private static Map<String, Object> policies() {
    return Map.of(
        "address",
        Map.of(
            "writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one"));
  }

  private static MemoryToolSpec spec(StructuredMemoryTools tools, String name) {
    return tools.specs().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
  }

  @Test
  void toolsReadAndWriteOneBoundScopeWithoutTrustingArgumentPrincipals() {
    try (var store = new InMemoryDocumentStore()) {
      var session =
          new StructuredMemorySession(
              MemoryScope.of("tenant", "subject"), policies(), store, text -> new float[] {1, 0});
      var tools =
          new StructuredMemoryTools(
              session, Principal.agent("owner", "tenant", "subject"), StructuredCodec::encode);
      assertThat(spec(tools, "cantor_ingest").call(Map.of("events", List.of(event()))))
          .contains("accepted");
      assertThat(
              ((Map<?, ?>)
                      ((List<?>)
                              StructuredCodec.decode(
                                      spec(tools, "cantor_ingest")
                                          .call(Map.of("events", List.of(event()))))
                                  .get("receipts"))
                          .getFirst())
                  .get("replayed"))
          .isEqualTo(true);
      var result =
          StructuredCodec.decode(spec(tools, "cantor_retrieve").call(Map.of("query", query())));
      assertThat(result.get("hits")).isEqualTo(List.of("old"));
      assertThat(spec(tools, "cantor_snapshot").call(Map.of())).contains("Oak");
      var pending = new LinkedHashMap<>(event());
      pending.put("id", "pending");
      pending.put("key", null);
      pending.put("supersedes", List.of("old"));
      assertThat(spec(tools, "cantor_ingest").call(Map.of("events", List.of(pending))))
          .contains("pending");
      var resolution =
          Map.<String, Object>of(
              "id",
              "resolution",
              "source",
              "reviewer",
              "key",
              "address",
              "recorded_at",
              1,
              "valid_from",
              0,
              "valid_to",
              10,
              "pending_ids",
              List.of("pending"),
              "decision",
              "dismiss",
              "replacement_ids",
              List.of());
      var reviewer =
          new StructuredMemoryTools(
              session, Principal.agent("reviewer", "tenant", "subject"), StructuredCodec::encode);
      assertThat(spec(reviewer, "cantor_resolve").call(Map.of("resolutions", List.of(resolution))))
          .contains("accepted");
      var stranger =
          new StructuredMemoryTools(
              session, Principal.agent("owner", "another", "subject"), StructuredCodec::encode);
      assertThatThrownBy(() -> spec(stranger, "cantor_snapshot").call(Map.of()))
          .isInstanceOf(SecurityException.class);
      assertThatThrownBy(
              () ->
                  spec(tools, "cantor_ingest")
                      .call(Map.of("events", List.of(event()), "principal", "reviewer")))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () -> spec(tools, "cantor_resolve").call(Map.of("resolutions", List.of(resolution))))
          .isInstanceOf(SecurityException.class);
    }
  }

  @Test
  void malformedArgumentsFailBeforeAnyAppendAndQueriesRequireExactIntegers() {
    try (var store = new InMemoryDocumentStore()) {
      var session =
          new StructuredMemorySession(
              MemoryScope.of("tenant", "subject"), policies(), store, text -> new float[] {1, 0});
      var tools =
          new StructuredMemoryTools(
              session, Principal.agent("owner", "tenant", "subject"), StructuredCodec::encode);
      for (Object bad :
          List.of(
              "text",
              List.of(),
              List.of("not-an-object"),
              List.of(Map.of(1, "bad-key")),
              java.util.Collections.nCopies(257, event()))) {
        assertThatThrownBy(() -> spec(tools, "cantor_ingest").call(Map.of("events", bad)))
            .isInstanceOf(IllegalArgumentException.class);
      }
      assertThatThrownBy(() -> spec(tools, "cantor_snapshot").call(Map.of("unexpected", true)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> spec(tools, "cantor_retrieve").call(Map.of("query", "bad")))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> StructuredMemoryTools.query(Map.of()))
          .isInstanceOf(IllegalArgumentException.class);
      for (var change :
          List.of(
              Map.entry("question", (Object) 5),
              Map.entry("mode", (Object) false),
              Map.entry("knownAt", (Object) 1.5))) {
        var invalid = new LinkedHashMap<>(query());
        invalid.put(change.getKey(), change.getValue());
        assertThatThrownBy(() -> StructuredMemoryTools.query(invalid))
            .isInstanceOf(IllegalArgumentException.class);
      }
      var overflow = new LinkedHashMap<>(query());
      overflow.put("k", Long.MAX_VALUE);
      assertThatThrownBy(() -> StructuredMemoryTools.query(overflow))
          .isInstanceOf(ArithmeticException.class);
      assertThat(session.snapshot(Principal.agent("owner", "tenant", "subject")).get("operations"))
          .isEqualTo(List.of());
      assertThat(StructuredMemoryTools.query(query()))
          .isEqualTo(new TemporalQuery("Address?", 1, 1, 1, 6, "alias"));
    }
  }
}
