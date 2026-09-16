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
package com.integrallis.memory.api.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StructuredGuardContractTest {
  private static final ResourceDescriptor RESOURCE =
      new ResourceDescriptor("entity", "database", "prod", "owner");

  @Test
  void catalogsAreImmutableAndDuplicateTuplesCannotCreateAmbiguousBindings() {
    var keys = new HashMap<>(Map.of("key", RESOURCE));
    var writers = new HashSet<>(Set.of("author"));
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1", "catalog", LocalDate.of(2026, 1, 1), writers, keys);
    keys.clear();
    writers.clear();
    assertThat(contract.descriptors()).containsOnlyKeys("key");
    assertThat(contract.dateAttestors()).containsExactly("author");
    assertThat(contract.asData()).containsEntry("epoch", "2026-01-01");
    assertThatThrownBy(
            () ->
                new StructuredGuardContract(
                    "cantor-guard-contract-v1",
                    "catalog",
                    contract.epoch(),
                    Set.of(),
                    Map.of("a", RESOURCE, "b", RESOURCE)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingIdentityAndUnknownContractVersionsAreRejected() {
    for (String invalid : new String[] {null, "", " "}) {
      assertThatThrownBy(() -> new ResourceDescriptor(invalid, "db", "prod", "owner"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () ->
                  new StructuredGuardContract(
                      "cantor-guard-contract-v1",
                      invalid,
                      LocalDate.of(2026, 1, 1),
                      Set.of(),
                      Map.of("a", RESOURCE)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (var keys :
        java.util.List.of(Map.<String, ResourceDescriptor>of(), Map.of(" ", RESOURCE))) {
      assertThatThrownBy(
              () ->
                  new StructuredGuardContract(
                      "cantor-guard-contract-v1",
                      "catalog",
                      LocalDate.of(2026, 1, 1),
                      Set.of(),
                      keys))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(
            () ->
                new StructuredGuardContract(
                    "v2", "catalog", LocalDate.of(2026, 1, 1), Set.of(), Map.of("a", RESOURCE)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new StructuredGuardContract(
                    "cantor-guard-contract-v1",
                    "catalog",
                    LocalDate.of(2026, 1, 1),
                    Set.of(" "),
                    Map.of("a", RESOURCE)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void scopedApiDisallowsRawHistoryModeAndMissingBindings() {
    var supported = new TemporalQuery("question", 0, 0, 1, 1, "alias");
    var bound = new ScopedTemporalQuery(supported, "catalog", RESOURCE);
    assertThat(bound.query()).isEqualTo(supported);
    assertThat(bound.resource()).isEqualTo(RESOURCE);
    assertThat(bound.catalogVersion()).isEqualTo("catalog");
    var query = new TemporalQuery("question", 0, 0, 1, 1, "admitted_hybrid");
    assertThatThrownBy(() -> new ScopedTemporalQuery(query, "catalog", RESOURCE))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ScopedTemporalQuery(query, "", RESOURCE))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ScopedTemporalQuery(null, "catalog", RESOURCE))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new ScopedTemporalQuery(query, "catalog", null))
        .isInstanceOf(NullPointerException.class);
  }
}
