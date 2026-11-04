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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #245, option B (owner decision 2026-11-04). A deployment profile supplies every policy setting,
 * and the profile wins. A policy property set beside it to a different value is named in a WARN at
 * start and in {@code profile.overridden} on {@code /api/v1/config}, so the discarded setting is
 * visible where arms verify configuration.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
    properties = {
      "memory.server.profile=harness",
      "memory.server.review.enabled=true",
      "memory.server.isolation.require-agent=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProfileOverridesPropertiesTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void aPropertyThatDiffersFromTheProfileIsWarnedAndReportedAndTheProfileWins(CapturedOutput output)
      throws Exception {
    // review.enabled differs from harness (false); require-agent equals it (true), so it is not
    // named: only a property whose value the profile discards is an override.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data['profile.overridden']", is("memory.server.review.enabled")))
        .andExpect(jsonPath("$.data['profile.review.enabled']", is("false")))
        .andExpect(jsonPath("$.data.reviewQueue", is("off")));
    assertThat(output.getAll())
        .contains("WARN")
        .contains("memory.server.review.enabled")
        .contains("harness");
  }
}
