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
package com.integrallis.memory.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Pins the built-in memory-type identifiers. Types are open strings so third parties can register
 * domain-specific types; this enum only names the ones that ship.
 */
class MemoryTypeTest {

  @Test
  void taxonomy_hasTheSevenBuiltInTypes() {
    assertThat(MemoryType.values())
        .containsExactlyInAnyOrder(
            MemoryType.SEMANTIC,
            MemoryType.EPISODIC,
            MemoryType.PROCEDURAL,
            MemoryType.ENTITY,
            MemoryType.PERSONA,
            MemoryType.TOOLBOX,
            MemoryType.WORKFLOW);
  }

  @Test
  void id_isTheLowercaseWireIdentifier() {
    assertThat(MemoryType.SEMANTIC.id()).isEqualTo("semantic");
    assertThat(MemoryType.WORKFLOW.id()).isEqualTo("workflow");
  }

  @Test
  void everyBuiltInHasADistinctNonBlankId() {
    assertThat(MemoryType.values())
        .extracting(MemoryType::id)
        .doesNotContainNull()
        .doesNotHaveDuplicates()
        .allSatisfy(id -> assertThat(id).isNotBlank());
  }

  @Test
  void isBuiltIn_recognizesOnlyRegisteredIds() {
    assertThat(MemoryType.isBuiltIn("semantic")).isTrue();
    assertThat(MemoryType.isBuiltIn("clinical-finding")).isFalse();
    assertThat(MemoryType.isBuiltIn(null)).isFalse();
  }

  @Test
  void fromId_resolvesBuiltInsAndIsEmptyForCustomTypes() {
    assertThat(MemoryType.fromId("episodic")).contains(MemoryType.EPISODIC);
    assertThat(MemoryType.fromId("clinical-finding")).isEmpty();
    assertThat(MemoryType.fromId(null)).isEmpty();
  }
}
