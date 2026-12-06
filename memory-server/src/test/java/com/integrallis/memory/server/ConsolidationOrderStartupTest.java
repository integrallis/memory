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
 * Review of #602: {@code memory.server.consolidation.order} is parsed strictly. An unknown value
 * stops the server at startup, naming the property and the value, rather than running as arrival
 * under another name; each known value starts and is the order the server holds. The order is read
 * whether or not consolidation is on, so a misspelt value is caught before anyone turns it on.
 */
class ConsolidationOrderStartupTest {

  private static org.springframework.context.ConfigurableApplicationContext boot(String value) {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test")
        .run(
            "--server.port=0",
            "--memory.server.index=brute",
            "--memory.server.facts.enabled=false",
            "--memory.server.consolidation.order=" + value);
  }

  @ParameterizedTest
  @ValueSource(strings = {"chronological", "eventtime", "EVENT_TIME", ""})
  void anUnknownOrderStopsTheServerNamingThePropertyAndTheValue(String value) {
    assertThatThrownBy(() -> boot(value).close())
        .hasStackTraceContaining("memory.server.consolidation.order")
        .hasStackTraceContaining("'" + value + "'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"arrival", "event-time", "session"})
  void eachKnownOrderStartsAndIsTheOrderTheServerHolds(String value) {
    try (var app = boot(value)) {
      var service =
          app.getBean(com.integrallis.memory.server.consolidation.ConsolidationService.class);
      assertThat(service.order().configName()).isEqualTo(value);
    }
  }
}
