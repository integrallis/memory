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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

/**
 * Review of #602: {@code memory.server.consolidation.order=session} keeps a section inside one
 * session when the sessions come from the REST request's {@code sessionId}. Two sessions' notes on
 * the same day arrive interleaved; event-time would cut the first two to arrive, session cuts the
 * first session's two.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2",
      "memory.server.consolidation.order=session"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidationOrderSessionHttpTest extends ConsolidationOrderHttpBase {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SECTION OVER " + String.join(" + ", texts);
    }
  }

  @Test
  void aSectionKeepsToTheSessionOfItsEarliestSource() throws Exception {
    assertThat(config("consolidationOrder")).isEqualTo("session");
    var a1 = remember("ses", "Planning note one.", EARLY, "plan");
    var b1 = remember("ses", "Hiring note one.", EARLY, "hire");
    var a2 = remember("ses", "Planning note two.", EARLY, "plan");
    assertThat(sections("ses")).as("three of a four-source window").isEmpty();
    remember("ses", "Hiring note two.", EARLY, "hire");
    assertThat(sections("ses")).containsExactly(a1 + "," + a2).doesNotContain(a1 + "," + b1);
  }
}
