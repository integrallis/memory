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
 * #282 (C14): {@code memory.server.consolidation.order=event-time} reaches the tier the server
 * builds and is reported on {@code /api/v1/config}. Sections of two, arcs of two: the tier waits for
 * a window of four sources and cuts the two earliest by {@code occurredAt}, whatever order they
 * arrived in. {@link ConsolidationOrderDefaultHttpTest} is the arrival control.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2",
      "memory.server.consolidation.order=event-time"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidationOrderHttpTest extends ConsolidationOrderHttpBase {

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
  void theTierWaitsForItsWindowAndCutsTheEarliestByOccurredAt() throws Exception {
    assertThat(config("consolidationOrder")).isEqualTo("event-time");
    remember("evt", "Late note one.", LATE);
    var early1 = remember("evt", "Early note one.", EARLY);
    assertThat(sections("evt")).as("two of a four-source window: nothing cut yet").isEmpty();
    remember("evt", "Late note two.", LATE);
    var early2 = remember("evt", "Early note two.", EARLY);
    assertThat(sections("evt")).containsExactly(early1 + "," + early2);
  }
}
