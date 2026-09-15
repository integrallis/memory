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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StructuredMemorySessionTest {
  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "subject");
  private static final Principal OWNER = Principal.agent("owner", "tenant", "subject");

  private static Map<String, Object> event(String id, String value) {
    var record = new LinkedHashMap<String, Object>();
    record.put("id", id);
    record.put("source", "owner");
    record.put("recorded_at", 0L);
    record.put("text", "Use " + value);
    record.put("key", "address");
    record.put("value", value);
    record.put("valid_from", 0L);
    record.put("valid_to", null);
    record.put("metadata_status", "verified");
    record.put("supersedes", List.of());
    return record;
  }

  private static Map<String, Object> policies() {
    return Map.of(
        "address",
        Map.of(
            "writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one"));
  }

  @Test
  void aReopenedSessionReplaysItsImmutableHistoryAndExactRetriesDoNotAppend() {
    try (var store = new InMemoryDocumentStore()) {
      var calls = new AtomicInteger();
      var first =
          new StructuredMemorySession(
              SCOPE,
              policies(),
              store,
              text -> {
                calls.incrementAndGet();
                return new float[] {1, 0};
              });
      first.ingestEvents(OWNER, List.of(event("old", "Oak")));
      int keys = store.size();
      assertThat(first.ingestEvents(OWNER, List.of(event("old", "Oak"))).getFirst().get("replayed"))
          .isEqualTo(true);
      assertThat(store.size()).isEqualTo(keys);
      var reopened =
          new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      assertThat(reopened.snapshot(OWNER)).isEqualTo(first.snapshot(OWNER));
      assertThat(
              reopened
                  .retrieve(OWNER, new TemporalQuery("Where?", 0, 0, 1, 6, "alias"))
                  .get("hits"))
          .isEqualTo(List.of("old"));
      assertThat(calls).hasValue(0);
    }
  }

  @Test
  void tenantSubjectAndSourceIdentityAreRequiredBeforeWriting() {
    try (var store = new InMemoryDocumentStore()) {
      var session =
          new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      for (var denied :
          List.of(
              Principal.agent("owner", "another", "subject"),
              Principal.user("stranger", "tenant"))) {
        assertThatThrownBy(() -> session.ingestEvents(denied, List.of(event("old", "Oak"))))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> session.snapshot(denied)).isInstanceOf(SecurityException.class);
      }
      var forged = event("forged", "Oak");
      forged.put("source", "reviewer");
      assertThatThrownBy(() -> session.ingestEvents(OWNER, List.of(forged)))
          .isInstanceOf(SecurityException.class);
      assertThat(session.snapshot(OWNER).get("admissions")).isEqualTo(List.of());
    }
  }

  @Test
  void changedPoliciesFailOnReopenAndCorruptPersistedOperationsFailClosed() {
    try (var store = new InMemoryDocumentStore()) {
      var session =
          new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      session.ingestEvents(OWNER, List.of(event("old", "Oak")));
      var changed =
          Map.<String, Object>of(
              "address", Map.of("writers", List.of("reporter"), "cardinality", "one"));
      assertThatThrownBy(
              () -> new StructuredMemorySession(SCOPE, changed, store, text -> new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
      String operationKey =
          store.keysWithPrefix("structured-temporal:").stream()
              .filter(k -> k.contains(":operation:"))
              .findFirst()
              .orElseThrow();
      store.put(operationKey, "corrupted operation");
      assertThatThrownBy(() -> session.snapshot(OWNER))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void authorizedBoundedResolutionSurvivesReopenWithoutRewritingHistoricalReview() {
    try (var store = new InMemoryDocumentStore()) {
      var session =
          new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      var pending = event("pending", "Pine");
      pending.put("recorded_at", 5L);
      pending.put("metadata_status", "uncertain");
      session.ingestEvents(OWNER, List.of(event("old", "Oak"), pending));
      var resolution = new LinkedHashMap<String, Object>();
      resolution.put("id", "dismissal");
      resolution.put("key", "address");
      resolution.put("source", "reviewer");
      resolution.put("recorded_at", 10L);
      resolution.put("valid_from", 5L);
      resolution.put("valid_to", 15L);
      resolution.put("pending_ids", List.of("pending"));
      resolution.put("decision", "dismiss");
      resolution.put("replacement_ids", List.of());
      var reviewer = Principal.agent("reviewer", "tenant", "subject");
      assertThatThrownBy(() -> session.resolvePending(OWNER, List.of(resolution)))
          .isInstanceOf(SecurityException.class);
      assertThat(session.resolvePending(reviewer, List.of(resolution)).getFirst().get("status"))
          .isEqualTo("accepted");
      int keys = store.size();
      var reopened =
          new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      assertThat(reopened.resolvePending(reviewer, List.of(resolution)).getFirst().get("replayed"))
          .isEqualTo(true);
      assertThat(store.size()).isEqualTo(keys);
      assertThat(
              reopened
                  .retrieve(OWNER, new TemporalQuery("Where?", 10, 8, 1, 6, "alias"))
                  .get("hits"))
          .isEqualTo(List.of());
      assertThat(
              reopened
                  .retrieve(OWNER, new TemporalQuery("Where?", 10, 12, 1, 6, "alias"))
                  .get("hits"))
          .isEqualTo(List.of("old"));
      assertThat(
              reopened
                  .retrieve(OWNER, new TemporalQuery("Where?", 20, 20, 1, 6, "alias"))
                  .get("hits"))
          .isEqualTo(List.of());
    }
  }

  @Test
  void differentTenantsNeverShareEventIdentitiesOrSupport() {
    try (var store = new InMemoryDocumentStore()) {
      var first = new StructuredMemorySession(SCOPE, policies(), store, text -> new float[] {1, 0});
      var second =
          new StructuredMemorySession(
              MemoryScope.of("other", "subject"), policies(), store, text -> new float[] {1, 0});
      var otherOwner = Principal.agent("owner", "other", "subject");
      first.ingestEvents(OWNER, List.of(event("same-id", "Oak")));
      second.ingestEvents(otherOwner, List.of(event("same-id", "Pine")));
      assertThat(first.snapshot(OWNER).toString()).contains("Oak").doesNotContain("Pine");
      assertThat(second.snapshot(otherOwner).toString()).contains("Pine").doesNotContain("Oak");
    }
  }
}
