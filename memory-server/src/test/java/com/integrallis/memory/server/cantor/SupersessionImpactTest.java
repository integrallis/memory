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
package com.integrallis.memory.server.cantor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.server.structured.StructuredServerSettings;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What a replacement costs, before it is accepted.
 *
 * <p>The store holds {@code Alice --employer--> Birch} and a city for each employer. Replacing the
 * employer is the interesting case precisely because the fact that disappears is not the one being
 * written: Birch's city stops being reachable from Alice, and no record of that loss exists
 * anywhere in the write itself.
 */
final class SupersessionImpactTest {
  private static final Principal OWNER = Principal.agent("owner", "tenant", "subject");

  @Test
  @DisplayName("replacing an employer reports the city that leaves with it")
  void reportsReachableLoss() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("alice-1", "alice-employer", "Birch", 0, 0),
          event("birch-1", "birch-city", "Bristol", 0, 0),
          event("acme-1", "acme-city", "Akron", 0, 0));

      var report = fixture.preview("Alice", "employer", "Acme");

      assertThat(report.get("outcome")).isEqualTo("retires_reachable_facts");
      assertThat(report.get("incumbentValues")).isEqualTo(List.of("Birch"));
      assertThat(report.get("losingCount")).isEqualTo(1L);
      assertThat(report.get("gainingCount")).isEqualTo(1L);
      assertThat(first(report, "losing").get("value")).isEqualTo("Bristol");
      assertThat(first(report, "gaining").get("value")).isEqualTo("Akron");
      assertThat(report.get("truncated")).isEqualTo(Boolean.FALSE);
    }
  }

  @Test
  @DisplayName("a replacement that carries nothing further away says so")
  void reportsNoReachableLoss() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("alice-1", "alice-employer", "Birch", 0, 0));

      var report = fixture.preview("Alice", "employer", "Acme");

      assertThat(report.get("outcome")).isEqualTo("no_reachable_loss");
      assertThat(report.get("losingCount")).isEqualTo(0L);
    }
  }

  @Test
  @DisplayName("a many-valued relation is an addition and retires nothing")
  void manyValuedRelationRetiresNothing() {
    try (var fixture = new Fixture("many")) {
      fixture.ingest(
          event("alice-1", "alice-employer", "Birch", 0, 0),
          event("birch-1", "birch-city", "Bristol", 0, 0));

      var report = fixture.preview("Alice", "employer", "Acme");

      assertThat(report.get("outcome")).isEqualTo("addition");
      assertThat(report.get("declaredCardinality")).isEqualTo("many");
      assertThat(report.get("losingCount")).isEqualTo(0L);
    }
  }

  @Test
  @DisplayName("proposing the value already held is not a change")
  void noChangeWhenValueAlreadyHeld() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("alice-1", "alice-employer", "Birch", 0, 0));

      assertThat(fixture.preview("Alice", "employer", "Birch").get("outcome"))
          .isEqualTo("no_change");
    }
  }

  @Test
  @DisplayName("an empty key reports that nothing is being replaced")
  void noIncumbentIsAnAddition() {
    try (var fixture = new Fixture("one")) {
      assertThat(fixture.preview("Alice", "employer", "Acme").get("outcome"))
          .isEqualTo("no_incumbent");
    }
  }

  @Test
  @DisplayName("the preview resolves aliases the same way the rest of the path does")
  void resolvesAliases() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("alice-1", "alice-employer", "Birch", 0, 0));

      var report = fixture.preview("Ali", "works for", "Acme");

      assertThat(report.get("entity")).isEqualTo("Alice");
      assertThat(report.get("relation")).isEqualTo("employer");
    }
  }

  @Test
  @DisplayName("the preview writes nothing")
  void previewDoesNotWrite() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("alice-1", "alice-employer", "Birch", 0, 0),
          event("birch-1", "birch-city", "Bristol", 0, 0));
      var before = fixture.session.snapshot(OWNER);

      fixture.preview("Alice", "employer", "Acme");

      assertThat(fixture.session.snapshot(OWNER)).isEqualTo(before);
    }
  }

  @Test
  @DisplayName("a missing field is rejected rather than guessed")
  void rejectsMissingFields() {
    try (var fixture = new Fixture("one")) {
      assertThatThrownBy(
              () -> fixture.impact().preview(fixture.session, OWNER, Map.of("entity", "Alice")))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  @DisplayName("another tenant's principal cannot preview this subject")
  void deniesForeignPrincipal() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("alice-1", "alice-employer", "Birch", 0, 0));
      assertThatThrownBy(
              () ->
                  fixture
                      .impact()
                      .preview(
                          fixture.session,
                          Principal.agent("owner", "other", "subject"),
                          request("Alice", "employer", "Acme")))
          .isInstanceOf(SecurityException.class);
    }
  }

  @Test
  @DisplayName("the searched depth bounds what the report can see, and it is reported")
  void depthBoundsTheWalk() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("alice-1", "alice-employer", "Birch", 0, 0),
          event("birch-1", "birch-city", "Bristol", 0, 0));

      var shallow = new LinkedHashMap<>(request("Alice", "employer", "Acme"));
      shallow.put("depth", 1);
      var report = fixture.impact().preview(fixture.session, OWNER, shallow);

      assertThat(report.get("depth")).isEqualTo(1L);
      assertThat(report).containsKey("losing");
      assertThat(report).doesNotContainKey("truncationNote");
    }
  }

  private static Map<String, Object> first(Map<String, Object> report, String field) {
    if (!(report.get(field) instanceof List<?> values) || values.isEmpty()) {
      throw new AssertionError("Expected a nonempty " + field);
    }
    if (!(values.get(0) instanceof Map<?, ?> found)) throw new AssertionError("Expected an object");
    var result = new LinkedHashMap<String, Object>();
    found.forEach((key, value) -> result.put(String.valueOf(key), value));
    return result;
  }

  private static Map<String, Object> request(String entity, String relation, String value) {
    return Map.of(
        "entity",
        entity,
        "relation",
        relation,
        "value",
        value,
        "resourceId",
        "work",
        "environment",
        "prod",
        "validAt",
        10L,
        "knownAt",
        10L);
  }

  private static Map<String, Object> event(
      String id, String key, String value, long recorded, long valid) {
    var event = new LinkedHashMap<String, Object>();
    event.put("id", id);
    event.put("key", key);
    event.put("value", value);
    event.put("text", key + " " + value);
    event.put("source", "owner");
    event.put("recorded_at", recorded);
    event.put("valid_from", valid);
    event.put("metadata_status", "verified");
    event.put("supersedes", List.of());
    event.put("valid_to", null);
    event.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return event;
  }

  private static final class Fixture implements AutoCloseable {
    private final InMemoryDocumentStore store = new InMemoryDocumentStore();
    private final CantorCatalog catalog;
    private final GuardedMemorySession session;

    Fixture(String cardinality) {
      var descriptors =
          Map.of(
              "alice-employer",
              new ResourceDescriptor("Alice", "work", "prod", "employer"),
              "birch-city",
              new ResourceDescriptor("Birch", "work", "prod", "city"),
              "acme-city",
              new ResourceDescriptor("Acme", "work", "prod", "city"));
      var policies = new LinkedHashMap<String, Object>();
      descriptors
          .keySet()
          .forEach(
              key ->
                  policies.put(
                      key,
                      Map.of(
                          "writers",
                          List.of("owner"),
                          "resolvers",
                          List.of("owner"),
                          "cardinality",
                          key.equals("alice-employer") ? cardinality : "one")));
      var contract =
          new StructuredGuardContract(
              "cantor-guard-contract-v1",
              "catalog-1",
              LocalDate.of(2026, 1, 1),
              Set.of("owner"),
              descriptors);
      var settings =
          new GuardedServerSettings(
              "/tmp/cantor-impact-test",
              policies,
              contract,
              List.of(
                  new StructuredServerSettings.Account(
                      "a".repeat(64), "owner", "tenant", Set.of("subject"))));
      catalog =
          new CantorCatalog(
              settings,
              Map.of("Ali", "Alice"),
              Map.of("works for", "employer"),
              Map.of("employs", "employer"));
      session =
          new GuardedMemorySession(
              MemoryScope.of("tenant", "subject"),
              new GuardedJournal(store, policies, contract),
              text -> {
                throw new AssertionError("Impact preview must never embed");
              });
    }

    @SafeVarargs
    final void ingest(Map<String, Object>... events) {
      session.ingestEvents(OWNER, List.of(events));
    }

    SupersessionImpact impact() {
      return new SupersessionImpact(catalog);
    }

    Map<String, Object> preview(String entity, String relation, String value) {
      return impact().preview(session, OWNER, request(entity, relation, value));
    }

    @Override
    public void close() {
      store.close();
    }
  }
}
