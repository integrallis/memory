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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.facade.Memory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * #269: {@code memory.server.facts.attribution} is {@code off}, {@code record} or {@code
 * speaker-precedence}. Each starts the server and is the setting in force ({@code /api/v1/config}
 * reporting it is checked by AdmissionSwitchesHttpTest and SpeakerPrecedenceHttpTest). Anything
 * else, including {@code discount} (the name the value had before the owner decided its meaning),
 * refuses to start, naming the property and the valid values.
 */
class ExtractionAttributionStartupTest {

  private static org.springframework.context.ConfigurableApplicationContext boot(String value) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--memory.server.index=brute",
            "--memory.server.facts.enabled=false",
            "--memory.server.facts.attribution=" + value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"discount", "speaker_precedence", "on", ""})
  void anUnknownValueRefusesToStartNamingThePropertyAndTheValidValues(String value) {
    assertThatThrownBy(() -> boot(value).close())
        .hasStackTraceContaining("memory.server.facts.attribution")
        .hasStackTraceContaining("off, record, speaker-precedence");
  }

  @ParameterizedTest
  @ValueSource(strings = {"off", "record", "speaker-precedence"})
  void eachValueStartsAndIsTheSettingInForce(String value) {
    try (var app = boot(value)) {
      assertThat(app.getBean(Memory.class).admissionSettings().extractionPolicy().attribution())
          .isEqualTo(ExtractionAttribution.parse(value));
    }
  }
}
