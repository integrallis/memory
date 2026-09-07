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
package com.integrallis.memory.core.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypePolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Vertical memory types, pinned at the properties that make them safe.
 *
 * <p>The feature is that a deployment can parameterise the techniques per data class — atomise
 * contracts, leave support tickets alone. The danger is that a policy changes extraction or
 * retrieval and nobody can see that it did, which is the failure {@code AblationTest} exists to
 * prevent arriving through configuration instead of through a bug. So the tests here are about
 * inheritance being genuinely inert, and about every override being nameable.
 */
class MemoryTypePolicyTest {

  @Test
  @DisplayName("every built-in inherits, so today's behaviour is exactly yesterday's")
  void builtInsInheritEverything() {
    var registry = TypeRegistry.withBuiltIns();

    assertThat(registry.all())
        .isNotEmpty()
        .allSatisfy(spec -> assertThat(spec.policy().inheritsEverything()).isTrue());
  }

  @Test
  @DisplayName("a vertical can decline atomisation — the support-ticket case")
  void aVerticalCanDeclineExtraction() {
    var ticket =
        MemoryTypeSpec.of(
            "support-ticket",
            "Support ticket",
            TtlPolicy.none(),
            ForgettingPolicy.never(),
            MemoryTypePolicy.inherit().withExtractClaims(false));

    assertThat(ticket.policy().extractClaims()).contains(false);
    assertThat(ticket.policy().inheritsEverything()).isFalse();
  }

  @Test
  @DisplayName("an override is always nameable, and inheritance says so rather than being blank")
  void overridesAreReportable() {
    assertThat(MemoryTypePolicy.inherit().describe()).isEqualTo("inherits");
    assertThat(MemoryTypePolicy.inherit().withExtractClaims(false).withRetrieveNum(40).describe())
        .isEqualTo("extractClaims=false retrieveNum=40");
    assertThat(MemoryTypePolicy.inherit().withRetrieveNum(40).overrides())
        .containsExactly(org.assertj.core.api.Assertions.entry("retrieveNum", "40"));
  }

  @Test
  @DisplayName("a registered vertical keeps its policy, and cannot shadow a built-in")
  void registrationKeepsPolicyAndRefusesShadowing() {
    var vertical =
        MemoryTypeSpec.of(
            "contract-clause",
            "Contract clause",
            TtlPolicy.none(),
            ForgettingPolicy.never(),
            MemoryTypePolicy.inherit().withRetrieveNum(40));

    var registry = TypeRegistry.withBuiltIns().register(vertical);
    assertThat(registry.spec("contract-clause")).isPresent();
    assertThat(registry.spec("contract-clause").orElseThrow().policy().retrieveNum()).contains(40);

    // Shadowing a built-in would silently change core lifecycle semantics for existing data.
    assertThatThrownBy(
            () ->
                registry.register(
                    MemoryTypeSpec.of(
                        "semantic", "Hijacked", TtlPolicy.none(), ForgettingPolicy.never())))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("a policy cannot declare a retrieval breadth that is not a breadth")
  void nonsenseIsRejectedAtConstruction() {
    assertThatThrownBy(() -> MemoryTypePolicy.inherit().withRetrieveNum(0))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
