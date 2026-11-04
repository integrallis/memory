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
package com.integrallis.memory.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The workbench talks through its in-process model unless a hosted one is named (#201). */
class WorkbenchConfigTest {

  @Test
  void aKeyInTheEnvironmentNoLongerSelectsTheHostedTier() {
    assertThat(WorkbenchConfig.hostedChoice(Map.of("OPENAI_API_KEY", "k"))).isEmpty();
    assertThat(WorkbenchConfig.hostedChoice(Map.of())).isEmpty();
  }

  @Test
  void aPrefixedHostedModelWithItsKeyIsTheHostedTier() {
    var choice =
        WorkbenchConfig.hostedChoice(
            Map.of("WORKBENCH_CHAT_MODEL", "openai:gpt-5.4-mini", "OPENAI_API_KEY", "k"));
    assertThat(choice).isPresent();
    assertThat(choice.get().id()).isEqualTo("gpt-5.4-mini");
  }

  @Test
  void aBareIdIsRefusedNamingThePrefix() {
    assertThatThrownBy(
            () ->
                WorkbenchConfig.hostedChoice(
                    Map.of("WORKBENCH_CHAT_MODEL", "gpt-5.4-mini", "OPENAI_API_KEY", "k")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("openai:gpt-5.4-mini");
  }

  @Test
  void theRetiredVariableIsRefusedRatherThanIgnored() {
    assertThatThrownBy(
            () -> WorkbenchConfig.hostedChoice(Map.of("OPENAI_CHAT_MODEL", "gpt-5.4-mini")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("WORKBENCH_CHAT_MODEL=openai:gpt-5.4-mini");
  }

  @Test
  void aLocalCoordinateOrAMissingKeyIsRefused() {
    assertThatThrownBy(
            () ->
                WorkbenchConfig.hostedChoice(
                    Map.of("WORKBENCH_CHAT_MODEL", "modeljars:org.example:x:1")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("in-process model");
    assertThatThrownBy(
            () ->
                WorkbenchConfig.hostedChoice(Map.of("WORKBENCH_CHAT_MODEL", "openai:gpt-5.4-mini")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("OPENAI_API_KEY");
  }
}
