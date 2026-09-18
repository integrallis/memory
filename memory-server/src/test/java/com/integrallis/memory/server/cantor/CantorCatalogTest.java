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
import com.integrallis.memory.server.structured.StructuredServerSettings;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CantorCatalogTest {
  private static CantorCatalog catalog() {
    var descriptors =
        Map.of(
            "k1", new ResourceDescriptor("Soviet Union", "bench", "prod", "head_of_state"),
            "k2", new ResourceDescriptor("Soviet Union", "bench", "prod", "capital"),
            "k3", new ResourceDescriptor("United Kingdom", "bench", "prod", "head_of_state"),
            "k4", new ResourceDescriptor("Endymion", "bench", "prod", "author"),
            "k5", new ResourceDescriptor("John Keats", "bench", "prod", "death_city"),
            "k6", new ResourceDescriptor("Elsewhere", "other", "prod", "author"));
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
                        "one")));
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog-t",
            LocalDate.of(2026, 1, 1),
            Set.of("owner"),
            descriptors);
    var settings =
        new GuardedServerSettings(
            "/tmp/cantor-catalog-test",
            policies,
            contract,
            List.of(
                new StructuredServerSettings.Account(
                    "a".repeat(64), "owner", "tenant", Set.of("subject"))));
    return new CantorCatalog(
        settings, Map.of("USSR", "Soviet Union"), Map.of("leader", "head_of_state"), Map.of());
  }

  @Test
  void plannerSchemaOffersMentionedEntitiesWithTheirRelationsAndTheRelationInventory() {
    var schema =
        catalog()
            .schemaForQuestion(
                "What is the name of the current head of state in Soviet Union?", "bench", "prod");
    assertThat(schema.get("candidateSelection")).isEqualTo("mentioned");
    assertThat(schema.get("candidateEntities"))
        .isEqualTo(Map.of("Soviet Union", List.of("capital", "head_of_state")));
    assertThat(schema.get("relations"))
        .isEqualTo(List.of("author", "capital", "death_city", "head_of_state"));
    assertThat(schema).doesNotContainKeys("descriptors", "policies");
  }

  @Test
  void aliasesCountAsMentionsAndOtherResourcesAreExcluded() {
    var schema = catalog().schemaForQuestion("Who leads the USSR now?", "bench", "prod");
    assertThat(schema.get("candidateEntities"))
        .isEqualTo(Map.of("Soviet Union", List.of("capital", "head_of_state")));
    assertThat(schema.get("relations").toString()).doesNotContain("Elsewhere");
  }

  @Test
  void multiHopQuestionOffersOnlyTheStartingEntityAndTheFullInventoryForLaterHops() {
    var schema =
        catalog()
            .schemaForQuestion(
                "What is the place of death of the author of Endymion?", "bench", "prod");
    assertThat(schema.get("candidateEntities")).isEqualTo(Map.of("Endymion", List.of("author")));
    assertThat(schema.get("relations").toString()).contains("death_city");
  }

  @Test
  void relationTemplatesDescribeOnlyInventoryRelations() {
    var descriptors = Map.of("k1", new ResourceDescriptor("Fatah", "bench", "prod", "chairperson"));
    var policies = new LinkedHashMap<String, Object>();
    policies.put(
        "k1",
        Map.of("writers", List.of("owner"), "resolvers", List.of("owner"), "cardinality", "one"));
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog-g",
            LocalDate.of(2026, 1, 1),
            Set.of("owner"),
            descriptors);
    var settings =
        new GuardedServerSettings(
            "/tmp/cantor-catalog-test",
            policies,
            contract,
            List.of(
                new StructuredServerSettings.Account(
                    "a".repeat(64), "owner", "tenant", Set.of("subject"))));
    var catalog =
        new CantorCatalog(
            settings,
            Map.of(),
            Map.of(),
            Map.of(),
            CantorCatalog.SourceUpdatePolicy.PRODUCT_EXPLICIT,
            Map.of(
                "chairperson",
                List.of("the chairperson of {subject} is {value}"),
                "other",
                List.of("x")));
    var schema = catalog.schemaForQuestion("Who chairs Fatah?", "bench", "prod");
    assertThat(schema.get("relationTemplates"))
        .isEqualTo(Map.of("chairperson", List.of("the chairperson of {subject} is {value}")));
    assertThat(catalog.relationsOf("Fatah", "bench", "prod")).isEqualTo(List.of("chairperson"));
    assertThat(catalog.relationsOf("Nobody", "bench", "prod")).isEmpty();
  }

  @Test
  void tokenOverlapIsABoundedFallbackWhenNoWholeNameOccurs() {
    var schema = catalog().schemaForQuestion("Which kingdom has a united crown?", "bench", "prod");
    assertThat(schema.get("candidateSelection")).isEqualTo("token_overlap");
    assertThat(schema.get("candidateEntities"))
        .isEqualTo(Map.of("United Kingdom", List.of("head_of_state")));
    var none = catalog().schemaForQuestion("Nothing relevant here?", "bench", "prod");
    assertThat(none.get("candidateEntities")).isEqualTo(Map.of());
  }
}
