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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * PR #451 review: the PR states the server refuses to start "so a switch never sits in config doing
 * nothing", and does so for difficulty-gate without rerank. Two equivalent no-op configurations
 * start anyway and are reported on /config as if in force.
 */
class RetrievalKnobsNoOpConfigTest {

  private static void refusesToStart(String... properties) {
    var args = new ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1"));
    args.add("--memory.server.index=brute");
    args.addAll(List.of(properties));
    assertThatThrownBy(
            () ->
                new SpringApplicationBuilder(
                        MemoryServerApplication.class, RetrievalKnobsHttpTest.Fixture.class)
                    .profiles("test")
                    .run(args.toArray(String[]::new))
                    .close())
        .hasRootCauseInstanceOf(IllegalArgumentException.class);
  }

  /**
   * The intent gate's only effect is skipping rerank (MemoryStore recall); with no reranker it does
   * nothing.
   */
  @Test
  void anIntentGateWithoutTheRerankerStopsTheServer() {
    refusesToStart("--memory.server.retrieval.intent-gate=heuristic");
  }

  /** One retriever is never fused (rankings.size() == 1 -> capped), so additive changes nothing. */
  @Test
  void aNonDefaultFusionWithASingleRetrieverStopsTheServer() {
    refusesToStart(
        "--memory.server.retrieval.mode=semantic", "--memory.server.retrieval.fusion=additive");
  }
}
