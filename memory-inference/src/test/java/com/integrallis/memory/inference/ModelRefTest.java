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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The one rule every model setting obeys (#201): a provider prefix, or a startup refusal. */
class ModelRefTest {

  private static final String SETTING = "memory.server.facts.model";

  @Test
  void aModelJarsCoordinateIsLocalAndKeepsItsWholeCoordinate() {
    var ref =
        ModelRef.parse(SETTING, "modeljars:org.modeljars.huggingface:a.b-gguf.q4_k_m:3.5.0-q.2");
    assertThat(ref.provider()).isEqualTo(ModelRef.Provider.MODELJARS);
    assertThat(ref.local()).isTrue();
    assertThat(ref.hosted()).isFalse();
    assertThat(ref.id()).isEqualTo("org.modeljars.huggingface:a.b-gguf.q4_k_m:3.5.0-q.2");
    assertThat(ref.configured())
        .isEqualTo("modeljars:org.modeljars.huggingface:a.b-gguf.q4_k_m:3.5.0-q.2");
    assertThat(ref.route()).isEqualTo("modeljars");
    assertThat(ref.setting()).isEqualTo(SETTING);
  }

  @Test
  void anOpenAiPrefixIsHostedAndTheIdIsWhatTheVendorIsAskedFor() {
    var ref = ModelRef.parse(SETTING, "openai:gpt-4o-mini-2024-07-18");
    assertThat(ref.provider()).isEqualTo(ModelRef.Provider.OPENAI);
    assertThat(ref.hosted()).isTrue();
    assertThat(ref.local()).isFalse();
    assertThat(ref.id()).isEqualTo("gpt-4o-mini-2024-07-18");
    assertThat(ref.configured()).isEqualTo("openai:gpt-4o-mini-2024-07-18");
    assertThat(ref.route()).isEqualTo("hosted");
  }

  @Test
  void surroundingWhitespaceIsNotPartOfTheSetting() {
    assertThat(ModelRef.parse(SETTING, "  openai:gpt-4o-mini-2024-07-18 ").id())
        .isEqualTo("gpt-4o-mini-2024-07-18");
  }

  @Test
  void aBareIdIsRefusedWithTheSettingAndBothPrefixesInTheMessage() {
    assertThatThrownBy(() -> ModelRef.parse(SETTING, "gpt-4o-mini-2024-07-18"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING)
        .hasMessageContaining("'gpt-4o-mini-2024-07-18'")
        .hasMessageContaining("openai:gpt-4o-mini-2024-07-18")
        .hasMessageContaining("modeljars:");
  }

  @Test
  void aProxyStyleSlashIsNotAProviderPrefix() {
    assertThatThrownBy(() -> ModelRef.parse(SETTING, "openai/gpt-4o-2024-08-06"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("openai:openai/gpt-4o-2024-08-06");
  }

  @Test
  void anUnknownProviderIsRefusedByName() {
    assertThatThrownBy(() -> ModelRef.parse(SETTING, "acme:large-2025-01-01"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING)
        .hasMessageContaining("unknown provider 'acme'")
        .hasMessageContaining("modeljars:")
        .hasMessageContaining("openai:");
  }

  @Test
  void aPrefixWithNothingAfterItIsRefused() {
    assertThatThrownBy(() -> ModelRef.parse(SETTING, "openai:"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING);
    assertThatThrownBy(() -> ModelRef.parse(SETTING, "modeljars:  "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING);
  }

  @Test
  void anEmptySettingIsRefused() {
    assertThatThrownBy(() -> ModelRef.parse(SETTING, ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING);
    assertThatThrownBy(() -> ModelRef.parse(SETTING, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(SETTING);
  }

  @Test
  void theProviderPrefixesAreTheOnesTheParserAccepts() {
    assertThat(ModelRef.Provider.MODELJARS.prefix()).isEqualTo(LocalChatModel.PREFIX);
    assertThat(ModelRef.Provider.OPENAI.prefix()).isEqualTo("openai:");
  }
}
