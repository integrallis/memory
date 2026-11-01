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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * The server refuses to start when a hosted stage is enabled under an alias.
 *
 * <p>Through the real wiring, not the class alone: the bean reads {@code memory.server.facts.model}
 * and hands it to the extractor, and this is the path a benchmark box takes. A unit test on the
 * constructor says the rule exists; this says the deployment cannot get around it.
 */
class HostedModelPinningTest {

  private static SpringApplicationBuilder server() {
    return new SpringApplicationBuilder(
            MemoryServerApplication.class,
            StructuredServerIntegrationTest.DeterministicInference.class)
        .profiles("test");
  }

  @Test
  void factExtractionEnabledUnderAnAliasIsAStartupRefusalNamingTheRule() {
    assertThatThrownBy(
            () ->
                server()
                    .run(
                        "--server.port=0",
                        "--server.address=127.0.0.1",
                        "--memory.server.index=brute",
                        "--memory.server.facts.enabled=true",
                        "--memory.server.facts.model=gpt-4o-mini")
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .rootCause()
        .hasMessageContaining("memory.server.facts.model")
        .hasMessageContaining("'gpt-4o-mini' is an alias");
  }

  @Test
  void aDatedSnapshotPassesTheRuleAndIsThenStoppedOnlyByTheMissingCredential() {
    // The order matters for the message an operator reads: configuration first, environment
    // second. Without a key in the environment the dated id gets past the rule and the refusal
    // that follows is about the key -- which is also what proves the rule accepted the id.
    Assumptions.assumeTrue(
        System.getenv("OPENAI_API_KEY") == null, "only meaningful without credentials");
    assertThatThrownBy(
            () ->
                server()
                    .run(
                        "--server.port=0",
                        "--server.address=127.0.0.1",
                        "--memory.server.index=brute",
                        "--memory.server.facts.enabled=true",
                        "--memory.server.facts.model=gpt-4o-mini-2024-07-18")
                    .close())
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .rootCause()
        .hasMessageContaining("OPENAI_API_KEY");
  }
}
