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

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The single near-duplicate threshold #389 retired stops the server under every name it had, with a
 * message naming the keys that replace it, instead of being silently ignored.
 */
class RetiredNearDuplicateThresholdTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "memory.server.admission.reject-near-duplicates",
        "MEMORY_ADMISSION_REJECT_NEAR_DUPLICATES"
      })
  void eitherRetiredNameRefusesStartup(String key) {
    var environment = new StandardEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("set", Map.of(key, "0.9")));

    assertThatIllegalStateException()
        .isThrownBy(() -> AdmissionWiring.refuseRetiredNearDuplicateThreshold(environment))
        .withMessageContaining(key)
        .withMessageContaining("memory.server.admission.near-duplicate-rejection.enabled")
        .withMessageContaining("memory.server.admission.near-duplicate-rejection.cosine")
        .withMessageContaining("memory.server.admission.near-duplicate-rejection.jaccard");
  }

  @Test
  void theRelaxedEnvironmentFormOfThePropertyRefusesStartup() {
    var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "env",
                Map.<String, Object>of("MEMORY_SERVER_ADMISSION_REJECT_NEAR_DUPLICATES", "true")));

    assertThatIllegalStateException()
        .isThrownBy(() -> AdmissionWiring.refuseRetiredNearDuplicateThreshold(environment))
        .withMessageContaining("near-duplicate-rejection.enabled");
  }

  @TempDir Path data;

  @Test
  void theServerRefusesToStartWithTheRetiredKey() {
    // Booted as the packaged server boots, so the refusal is on the path an operator reaches.
    var boot =
        new SpringApplicationBuilder(
                MemoryServerApplication.class,
                StructuredServerIntegrationTest.DeterministicInference.class)
            .profiles("test");

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                boot.run(
                        "--server.port=0",
                        "--memory.server.index=brute",
                        "--memory.server.data-dir=" + data,
                        "--memory.server.admission.reject-near-duplicates=0.9")
                    .close())
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .rootCause()
        .hasMessageContaining("memory.server.admission.reject-near-duplicates is retired")
        .hasMessageContaining("near-duplicate-rejection.jaccard");
  }

  @Test
  void theNewKeysStartNormally() {
    var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "set",
                Map.of(
                    "memory.server.admission.near-duplicate-rejection.enabled", "true",
                    "memory.server.admission.near-duplicate-rejection.cosine", "0.9")));

    assertThatCode(() -> AdmissionWiring.refuseRetiredNearDuplicateThreshold(environment))
        .doesNotThrowAnyException();
  }
}
