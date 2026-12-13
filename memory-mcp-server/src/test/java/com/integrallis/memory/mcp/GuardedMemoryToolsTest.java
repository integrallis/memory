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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GuardedMemoryToolsTest {
  static final ResourceDescriptor DB = new ResourceDescriptor("north", "db", "prod", "owner");
  static final ResourceDescriptor WEB = new ResourceDescriptor("north", "web", "prod", "owner");
  static final Map<String, Object> POLICIES =
      Map.of(
          "db",
          Map.of(
              "writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one"),
          "web",
          Map.of("writers", List.of("owner"), "cardinality", "one"));
  static final StructuredGuardContract CONTRACT =
      new StructuredGuardContract(
          "cantor-guard-contract-v1",
          "catalog",
          LocalDate.of(2026, 1, 1),
          Set.of("owner", "reviewer"),
          Map.of("db", DB, "web", WEB));

  static Map<String, Object> event(String id, String key) {
    var result =
        new LinkedHashMap<String, Object>(
            Map.of(
                "id",
                id,
                "source",
                "owner",
                "key",
                key,
                "value",
                "Alder",
                "text",
                "Owner Alder",
                "recorded_at",
                0,
                "valid_from",
                0,
                "metadata_status",
                "verified",
                "supersedes",
                List.of()));
    result.put("valid_to", null);
    result.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return result;
  }

  static Map<String, Object> query() {
    return Map.of(
        "question",
        "Owner?",
        "validAt",
        1,
        "knownAt",
        1,
        "k",
        1,
        "candidateLimit",
        2,
        "mode",
        "alias");
  }

  private static com.integrallis.memory.facade.Memory hostMemory() {
    return com.integrallis.memory.facade.Memory.builder()
        .embedder(
            new com.integrallis.memory.api.inference.Embedder() {
              public float[] embed(String text) {
                return new float[] {1, 0};
              }

              public int dimension() {
                return 2;
              }
            })
        .build();
  }

  @Test
  void hostBindingSurvivesModelHintsAndCannotBeChangedThroughArguments() throws Exception {
    try (var documents = new InMemoryDocumentStore();
        var memory = hostMemory()) {
      var journal = new GuardedJournal(documents, POLICIES, CONTRACT);
      var session =
          new GuardedMemorySession(
              MemoryScope.of("tenant", "subject"), journal, text -> new float[] {1, 0});
      var tools =
          new GuardedMemoryTools(
              session,
              Principal.agent("owner", "tenant", "subject"),
              "catalog",
              DB,
              StructuredCodec::encode);
      var reviewer =
          new GuardedMemoryTools(
              session,
              Principal.agent("reviewer", "tenant", "subject"),
              "catalog",
              DB,
              StructuredCodec::encode);
      try (var client = new McpContractClient(memory, "tenant", "subject", tools.specs());
          var audit = new McpContractClient(memory, "tenant", "subject", tools.auditSpecs());
          var review = new McpContractClient(memory, "tenant", "subject", reviewer.specs())) {
        assertThat(
                client.success(
                    "cantor_guarded_ingest",
                    Map.of("events", List.of(event("db-1", "db"), event("web-1", "web")))))
            .contains("accepted");
        var result =
            StructuredCodec.decode(
                client.success("cantor_guarded_retrieve", Map.of("query", query())));
        assertThat(result.get("hits")).isEqualTo(List.of("db-1"));
        assertThat(client.client().listTools().tools())
            .extracting(io.modelcontextprotocol.spec.McpSchema.Tool::name)
            .doesNotContain("cantor_guarded_snapshot");
        assertThat(audit.success("cantor_guarded_snapshot", Map.of())).contains("web-1");
        var forged = new LinkedHashMap<>(query());
        forged.put("resource", WEB.asData());
        assertThat(client.failure("cantor_guarded_retrieve", Map.of("query", forged)))
            .containsAnyOf(ToolAnswers.CANNOT, "input validation failed");
        assertThat(
                client.failure(
                    "cantor_guarded_retrieve", Map.of("query", query(), "principal", "reviewer")))
            .containsAnyOf(ToolAnswers.CANNOT, "input validation failed");
        assertThat(
                StructuredCodec.decode(
                        client.success("cantor_guarded_retrieve", Map.of("query", query())))
                    .get("hits"))
            .isEqualTo(List.of("db-1"));
        var pending = event("pending", "db");
        pending.remove("temporal_basis");
        client.success("cantor_guarded_ingest", Map.of("events", List.of(pending)));
        assertThat(client.success("cantor_guarded_retrieve", Map.of("query", query())))
            .contains("needs_review");
        var resolution = event("resolution", "db");
        resolution.put("source", "reviewer");
        resolution.put("pending_ids", List.of("pending"));
        resolution.put("replacement_ids", List.of());
        resolution.put("decision", "dismiss");
        assertThat(
                review.success(
                    "cantor_guarded_resolve", Map.of("resolutions", List.of(resolution))))
            .contains("accepted");
      }
    }
  }

  @Test
  void malformedCallsCannotAppendAndWrongPrincipalCannotRead() throws Exception {
    try (var documents = new InMemoryDocumentStore();
        var memory = hostMemory()) {
      var session =
          new GuardedMemorySession(
              MemoryScope.of("tenant", "subject"),
              new GuardedJournal(documents, POLICIES, CONTRACT),
              text -> new float[] {1, 0});
      var tools =
          new GuardedMemoryTools(
              session,
              Principal.agent("owner", "tenant", "subject"),
              "catalog",
              DB,
              StructuredCodec::encode);
      var stranger =
          new GuardedMemoryTools(
              session,
              Principal.agent("owner", "other", "subject"),
              "catalog",
              DB,
              StructuredCodec::encode);
      try (var client = new McpContractClient(memory, "tenant", "subject", tools.specs());
          var audit = new McpContractClient(memory, "tenant", "subject", tools.auditSpecs());
          var denied = new McpContractClient(memory, "tenant", "subject", stranger.auditSpecs())) {
        for (Object bad :
            List.of(
                "text",
                List.of(),
                List.of("text"),
                List.of(Map.of(1, true)),
                java.util.Collections.nCopies(257, event("a", "db")))) {
          assertThat(client.failure("cantor_guarded_ingest", Map.of("events", bad)))
              .containsAnyOf(ToolAnswers.CANNOT, "input validation failed");
        }
        assertThat(audit.failure("cantor_guarded_snapshot", Map.of("unexpected", true)))
            .containsAnyOf(ToolAnswers.CANNOT, "input validation failed");
        assertThat(client.failure("cantor_guarded_retrieve", Map.of("query", "bad")))
            .containsAnyOf(ToolAnswers.CANNOT, "input validation failed");
        assertThat(denied.failure("cantor_guarded_snapshot", Map.of()))
            .isEqualTo(ToolAnswers.FAILED);
        assertThat(
                session.snapshot(Principal.agent("owner", "tenant", "subject")).get("operations"))
            .isEqualTo(List.of());
      }
    }
  }
}
