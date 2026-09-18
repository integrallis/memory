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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Bm25MemorySessionTest {
  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "subject");
  private static final Principal OWNER = Principal.agent("owner", "tenant", "subject");
  private static final ResourceDescriptor DB =
      new ResourceDescriptor("entity", "database", "prod", "owner");
  private static final Map<String, Object> POLICY =
      Map.of("writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one");
  private static final Map<String, Object> POLICIES = Map.of("db", POLICY, "web", POLICY);
  private static final Embedder FORBIDDEN =
      text -> {
        throw new AssertionError("BM25 must not invoke embedder: " + text);
      };

  private static ScopedTemporalQuery query(String question, long known) {
    return new ScopedTemporalQuery(
        new TemporalQuery(question, 2, known, 1, 2, "alias_bm25"), "catalog-1", DB);
  }

  @Test
  void scopedCurrentVersionReadUsesNoEmbeddingsAndFiltersBeforeScoring() {
    try (var documents = new InMemoryDocumentStore()) {
      var session =
          new GuardedMemorySession(
              SCOPE,
              new GuardedJournal(documents, POLICIES, GuardedMemorySessionTest.contract()),
              FORBIDDEN);
      var old = GuardedMemorySessionTest.event("old", "Alder");
      old.put("text", "legacy escalation database instructions Alder");
      var newer = GuardedMemorySessionTest.event("new", "Birch");
      newer.put("text", "Birch");
      newer.put("valid_from", 1L);
      newer.put("recorded_at", 1L);
      newer.put("supersedes", List.of("old"));
      var elsewhere = GuardedMemorySessionTest.event("web", "Cedar");
      elsewhere.put("key", "web");
      elsewhere.put("text", "legacy legacy legacy escalation Cedar");
      var future = GuardedMemorySessionTest.event("future", "Elm");
      future.put("recorded_at", 10L);
      future.put("text", "legacy legacy escalation Elm");
      session.ingestEvents(OWNER, List.of(old, newer, elsewhere, future));
      var result = session.retrieveScoped(OWNER, query("legacy escalation", 2));
      assertThat(result.get("hits")).isEqualTo(List.of("new"));
      assertThat(result.get("mode")).isEqualTo("alias_bm25");
      var diagnostics = (Map<?, ?>) result.get("diagnostics");
      assertThat(((Number) diagnostics.get("bm25_documents_scored")).intValue()).isEqualTo(2);
      assertThat(((Number) diagnostics.get("dense_documents_scored")).intValue()).isZero();
      assertThat(session.retrieveScoped(OWNER, query("no_matching_terms", 2)).get("hits"))
          .isEqualTo(List.of("new"));
      assertThat(session.retrieveScoped(OWNER, query("legacy escalation", 0)).get("hits"))
          .isEqualTo(List.of("old"));
      assertThatThrownBy(
              () ->
                  session.retrieveScoped(
                      Principal.agent("owner", "wrong", "subject"), query("legacy", 2)))
          .isInstanceOf(SecurityException.class);
    }
  }

  @Test
  void unsupportedPendingEvidenceNeverBecomesReaderSupportOrRankingInput() {
    try (var documents = new InMemoryDocumentStore()) {
      var session =
          new GuardedMemorySession(
              SCOPE,
              new GuardedJournal(documents, POLICIES, GuardedMemorySessionTest.contract()),
              FORBIDDEN);
      var accepted = GuardedMemorySessionTest.event("accepted", "Alder");
      var pending = GuardedMemorySessionTest.event("pending", "Birch");
      pending.remove("temporal_basis");
      pending.put("text", "legacy escalation");
      session.ingestEvents(OWNER, List.of(accepted, pending));
      var result = session.retrieveScoped(OWNER, query("legacy escalation", 2));
      assertThat(result.get("hits")).isEqualTo(List.of());
      assertThat(result.get("status")).isEqualTo("needs_review");
      var diagnostics = (Map<?, ?>) result.get("diagnostics");
      assertThat(((Number) diagnostics.get("bm25_documents_scored")).intValue()).isEqualTo(1);
      assertThat(((Number) diagnostics.get("dense_documents_scored")).intValue()).isZero();
    }
  }

  @Test
  void unguardedStructuredFacadeAlsoSkipsEmbeddingInBm25Mode() {
    try (var documents = new InMemoryDocumentStore()) {
      var session = new StructuredMemorySession(SCOPE, POLICIES, documents, FORBIDDEN);
      session.ingestEvents(OWNER, List.of(GuardedMemorySessionTest.event("a", "Alder")));
      var result = session.retrieve(OWNER, new TemporalQuery("Alder", 2, 2, 1, 2, "alias_bm25"));
      assertThat(result.get("hits")).isEqualTo(List.of("a"));
    }
  }

  @Test
  void readerPacketKeepsGroundingButNeverRawDocumentsProposalsOrUnknownAuditFields() {
    try (var documents = new InMemoryDocumentStore()) {
      var session =
          new GuardedMemorySession(
              SCOPE,
              new GuardedJournal(documents, POLICIES, GuardedMemorySessionTest.contract()),
              FORBIDDEN);
      var evidence = GuardedMemorySessionTest.event("one", "Alder");
      evidence.put(
          "source_document",
          Map.of("source_text", "OBSOLETE SECRET", "proposals", Map.of("untrusted", "RAW")));
      evidence.put("future_audit_extension", "ANOTHER SECRET");
      var grounding =
          Map.of(
              "doc_id",
              "doc1",
              "source_sha256",
              "abc",
              "source_span",
              Map.of("start", 0L, "end", 9L, "text", "Use Alder"));
      evidence.put("grounding", grounding);
      session.ingestEvents(OWNER, List.of(evidence));
      var result = session.retrieveScoped(OWNER, query("Alder", 2));
      var support = (Map<?, ?>) ((List<?>) result.get("current_support")).getFirst();
      assertThat(support.get("grounding")).isEqualTo(grounding);
      assertThat(support.containsKey("source_document")).isFalse();
      assertThat(support.containsKey("future_audit_extension")).isFalse();
      assertThat(result.toString())
          .doesNotContain("OBSOLETE SECRET", "ANOTHER SECRET", "untrusted");
      assertThat(session.snapshot(OWNER).toString()).contains("OBSOLETE SECRET", "ANOTHER SECRET");
      assertThat(((Map<?, ?>) result.get("diagnostics")).get("channels_used"))
          .isEqualTo(List.of("bm25"));
    }
  }
}
