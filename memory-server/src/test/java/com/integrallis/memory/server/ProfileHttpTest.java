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

import static org.hamcrest.Matchers.hasLength;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #36/#37: a profile file sets the server's policy, and /config reports the profile's name, hash
 * and every field as applied — the same settings the individual properties would have set.
 */
@SpringBootTest(
    properties = "memory.server.profile=src/test/resources/test-profiles/harness-test.yml")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProfileHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0, 0, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void configReportsTheProfileAndThePolicyItApplied() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.profile", is("harness-test")))
        .andExpect(jsonPath("$.data.profileHash", hasLength(12)))
        .andExpect(jsonPath("$.data['profile.isolation.grants']", is("coder>planner:2")))
        // applied, not only echoed: the settings the profile drives report its values
        .andExpect(jsonPath("$.data.reviewQueue", is("on")))
        .andExpect(jsonPath("$.data.eventsEnabled", is("true")))
        .andExpect(
            jsonPath(
                "$.data.isolationPolicy",
                is(
                    "requireAgent=false requireSession=false agentPrivate=true grants=coder>planner:2")))
        .andExpect(
            jsonPath(
                "$.data.admissionPolicy",
                is("default: admit=ALL supersede=HUMAN,PIPELINE,CONSOLIDATION")));
  }
}
