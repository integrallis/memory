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

import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CantorSourceSchemaTest {
  @TempDir Path directory;

  private CantorCatalog catalog(boolean inverse) {
    var descriptors =
        Map.of(
            "book-author", new ResourceDescriptor("Book", "profile", "test", "author"),
            "book-tags", new ResourceDescriptor("Book", "profile", "test", "tag"),
            "ann", new ResourceDescriptor("Ann", "profile", "test", "employer"),
            "ann-prod", new ResourceDescriptor("Ann", "profile", "prod", "employer"),
            "ann-other", new ResourceDescriptor("Ann", "other", "test", "employer"),
            "annette", new ResourceDescriptor("Annette", "profile", "test", "employer"),
            "punctuation", new ResourceDescriptor("C++", "profile", "test", "author"),
            "underscore", new ResourceDescriptor("Under_Score", "profile", "test", "employer"));
    var policies = new LinkedHashMap<String, Object>();
    descriptors.forEach(
        (key, ignored) ->
            policies.put(
                key,
                Map.of(
                    "writers",
                    List.of("owner"),
                    "cardinality",
                    key.equals("book-tags") ? "many" : "one")));
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog",
            LocalDate.of(2026, 1, 1),
            Set.of("owner"),
            descriptors);
    var settings =
        new GuardedServerSettings(
            directory.toString(),
            policies,
            contract,
            GroundedAdmissionTest.catalog(directory).settings().credentials());
    return new CantorCatalog(
        settings,
        Map.of("The Book", "Book", "A.N.", "Ann"),
        Map.of("written by", "author", "tags", "tag", "works at", "employer"),
        inverse ? Map.of("author of", "author") : Map.of());
  }

  private static Map<?, ?> field(Map<String, Object> schema, String key) {
    return (Map<?, ?>) schema.get(key);
  }

  @Test
  void aliasMentionKeepsEveryRelationAndPolicyForTheCanonicalEntity() {
    var catalog = catalog(false);
    var schema = catalog.schemaForSource("The Book was written by New Person.", "profile", "test");
    assertThat(field(schema, "descriptors").keySet()).isEqualTo(Set.of("book-author", "book-tags"));
    assertThat(field(schema, "policies"))
        .isEqualTo(
            Map.of(
                "book-author", catalog.settings().policies().get("book-author"),
                "book-tags", catalog.settings().policies().get("book-tags")));
    assertThat(field(schema, "entityAliases"))
        .isEqualTo(Map.of("book", "Book", "the book", "Book"));
    assertThat(field(schema, "relationAliases"))
        .isEqualTo(Map.of("author", "author", "written by", "author", "tag", "tag", "tags", "tag"));
    assertThat(schema.get("catalogVersion")).isEqualTo("catalog");
    assertThat(schema.get("sourceUpdatePolicy")).isEqualTo("product_explicit");
  }

  @Test
  void wholeEntityBoundariesAndNormalizationMatchAdmission() {
    var catalog = catalog(false);
    assertThat(
            field(catalog.schemaForSource("Annette moved.", "profile", "test"), "descriptors")
                .keySet())
        .isEqualTo(Set.of("annette"));
    assertThat(field(catalog.schemaForSource("Ann\u0301 moved.", "profile", "test"), "descriptors"))
        .isEmpty();
    assertThat(
            field(
                    catalog.schemaForSource("Under-Score works here.", "profile", "test"),
                    "descriptors")
                .keySet())
        .isEqualTo(Set.of("underscore"));
    assertThat(
            field(catalog.schemaForSource("A.N. moved.", "profile", "test"), "descriptors")
                .keySet())
        .isEqualTo(Set.of("ann"));
  }

  @Test
  void matchingNameCannotCrossResourceOrEnvironment() {
    var catalog = catalog(false);
    assertThat(
            field(catalog.schemaForSource("Ann works here.", "profile", "test"), "descriptors")
                .keySet())
        .isEqualTo(Set.of("ann"));
    assertThat(
            field(catalog.schemaForSource("Ann works here.", "profile", "prod"), "descriptors")
                .keySet())
        .isEqualTo(Set.of("ann-prod"));
    assertThat(
            field(catalog.schemaForSource("Ann works here.", "other", "test"), "descriptors")
                .keySet())
        .isEqualTo(Set.of("ann-other"));
  }

  @Test
  void missingMentionStaysEmptyAndGlobalCatalogIdentityDoesNotChange() {
    var catalog = catalog(false);
    var full = catalog.schema();
    String identity = CatalogBinding.schemaSha256(catalog);
    var schema = catalog.schemaForSource("She works here.", "profile", "test");
    for (String key :
        List.of(
            "descriptors", "policies", "entityAliases", "relationAliases", "inverseRelations")) {
      assertThat(field(schema, key)).isEmpty();
    }
    assertThat(catalog.schema()).isEqualTo(full);
    assertThat(CatalogBinding.schemaSha256(catalog)).isEqualTo(identity);
    assertThat(field(full, "descriptors")).hasSize(8);
  }

  @Test
  void inversePresenceDisablesEntityPruningButStillEnforcesResourceScope() {
    var catalog = catalog(true);
    var schema = catalog.schemaForSource("Bea authored C++Builder.", "profile", "test");
    assertThat(catalog.entityMention("C++", "Bea authored C++Builder.")).isFalse();
    assertThat(field(schema, "descriptors").keySet())
        .isEqualTo(
            Set.of("book-author", "book-tags", "ann", "annette", "punctuation", "underscore"));
    assertThat(field(schema, "policies").keySet()).isEqualTo(field(schema, "descriptors").keySet());
    for (String key : List.of("entityAliases", "relationAliases", "inverseRelations")) {
      assertThat(schema.get(key)).isEqualTo(catalog.schema().get(key));
    }
  }

  @Test
  void ingestionReceivesProjectedSchemaAndAcceptsAnUndeclaredObjectLiteral() {
    var catalog = catalog(false);
    String source = "The Book was written by New Person.";
    try (var store = new InMemoryDocumentStore()) {
      var session = GroundedAdmissionTest.session(store, catalog);
      var admission =
          new GroundedAdmission(
              catalog,
              (stage, request) -> {
                assertThat(stage).isEqualTo("extract");
                assertThat(request.get("schema"))
                    .isEqualTo(catalog.schemaForSource(source, "profile", "test"));
                assertThat(request.get("schema")).isNotEqualTo(catalog.schema());
                return Map.of(
                    "claims",
                    List.of(
                        GroundedAdmissionTest.claim(
                            source, source, "Book", "written by", "New Person", "assert")));
              });
      assertThat(
              admission
                  .ingest(
                      session,
                      GroundedAdmissionTest.OWNER,
                      GroundedAdmissionTest.request("source", source, 1))
                  .get("status"))
          .isEqualTo("accepted");
      assertThat(
              GroundedAdmissionTest.query(
                      session, catalog.settings().contract().descriptors().get("book-author"), 1, 1)
                  .toString())
          .contains("New Person");
    }
  }

  @Test
  void emptySourceProjectionDoesNotRelaxSubjectAdmission() {
    var catalog = catalog(false);
    String source = "She was written by New Person.";
    try (var store = new InMemoryDocumentStore()) {
      var session = GroundedAdmissionTest.session(store, catalog);
      var before = session.snapshot(GroundedAdmissionTest.OWNER);
      var admission =
          new GroundedAdmission(
              catalog,
              (stage, request) -> {
                assertThat(request.get("schema"))
                    .isEqualTo(catalog.schemaForSource(source, "profile", "test"));
                return Map.of(
                    "claims",
                    List.of(
                        GroundedAdmissionTest.claim(
                            source, source, "Book", "author", "New Person", "assert")));
              });
      var result =
          admission.ingest(
              session,
              GroundedAdmissionTest.OWNER,
              GroundedAdmissionTest.request("source", source, 1));
      assertThat(result.get("status")).isEqualTo("rejected");
      assertThat(result.get("diagnostics").toString()).contains("subject_not_grounded");
      assertThat(session.snapshot(GroundedAdmissionTest.OWNER)).isEqualTo(before);
    }
  }

  @Test
  void inverseFallbackPreservesExistingPunctuationEdgeAdmission() {
    var catalog = catalog(true);
    String source = "Bea authored C++Builder.";
    try (var store = new InMemoryDocumentStore()) {
      var session = GroundedAdmissionTest.session(store, catalog);
      var admission =
          new GroundedAdmission(
              catalog,
              (stage, request) -> {
                assertThat(request.get("schema"))
                    .isEqualTo(catalog.schemaForSource(source, "profile", "test"));
                return Map.of(
                    "claims",
                    List.of(
                        GroundedAdmissionTest.claim(
                            source, source, "Bea", "author of", "C++", "assert")));
              });
      // This documents the existing acceptance boundary, not its semantic correctness.
      assertThat(
              admission
                  .ingest(
                      session,
                      GroundedAdmissionTest.OWNER,
                      GroundedAdmissionTest.request("source", source, 1))
                  .get("status"))
          .isEqualTo("accepted");
    }
  }
}
