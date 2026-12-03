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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * Review of #469 (F4): memory.server.erasure.enabled was read two ways, as exactly "true" by the
 * controller's registration and as a Spring boolean (which also takes "on", "yes", "1") by
 * /api/v1/config and the startup line, so "on" reported erasure enabled on a server with no route.
 * It is now parsed once, strictly: "true" or "false", anything else refuses to start, naming the
 * property. (The review's test asked that config and route agree; under strict parsing the
 * disagreement cannot arise because such a server does not start.)
 */
class ErasureEnabledSpellingTest {

  private static org.springframework.context.ConfigurableApplicationContext boot(String value) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--memory.server.index=brute",
            "--memory.server.facts.enabled=false",
            "--memory.server.erasure.enabled=" + value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"on", "yes", "1", "TRUE ", "enabled", ""})
  void anySpellingButTrueOrFalseRefusesToStart(String value) {
    assertThatThrownBy(() -> boot(value).close())
        .hasStackTraceContaining("memory.server.erasure.enabled");
  }

  @ParameterizedTest
  @ValueSource(strings = {"true", "false"})
  void trueAndFalseStartAndTheRouteAndConfigAgree(String value) {
    try (var app = boot(value)) {
      var enabled = app.getBean(com.integrallis.memory.server.api.ErasureSwitch.class).enabled();
      assertThat(enabled).isEqualTo(value.equals("true"));
      assertThat(app.getBeanNamesForType(com.integrallis.memory.server.api.ErasureController.class))
          .hasSize(enabled ? 1 : 0);
    }
  }
}
