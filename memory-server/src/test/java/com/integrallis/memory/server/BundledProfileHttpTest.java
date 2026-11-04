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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #41: {@code memory.server.profile=<name>} selects a shipped profile, and /config reports it by
 * name with the policy the running server applied, read from the beans that enforce it. One booted
 * server per shipped profile.
 */
class BundledProfileHttpTest {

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

  /** The /config a booted profile must report, as applied. */
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  abstract static class Booted {

    @Autowired private MockMvc mvc;

    void reports(
        String name,
        String reviewQueue,
        String eventsEnabled,
        String validator,
        String isolationPolicy,
        String admissionPolicy)
        throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.profile", is(name)))
          .andExpect(jsonPath("$.data.profileHash", hasLength(12)))
          .andExpect(jsonPath("$.data.supersede", is("true")))
          .andExpect(jsonPath("$.data.reviewQueue", is(reviewQueue)))
          .andExpect(jsonPath("$.data.eventsEnabled", is(eventsEnabled)))
          .andExpect(jsonPath("$.data.validator", is(validator)))
          .andExpect(jsonPath("$.data.isolationPolicy", is(isolationPolicy)))
          .andExpect(jsonPath("$.data.admissionPolicy", is(admissionPolicy)));
    }
  }

  @SpringBootTest(properties = "memory.server.profile=swe")
  static class Swe extends Booted {
    @Test
    void sweIsSelectedByNameAndReportedAsApplied() throws Exception {
      reports(
          "swe",
          "on",
          "true",
          "file-citation",
          "requireAgent=false requireSession=false agentPrivate=false grants=none",
          "default: admit=ALL supersede=HUMAN,HOOK,VERIFIER,FILE_EDIT,PIPELINE,IMPORT,CONSOLIDATION");
    }
  }

  @SpringBootTest(properties = "memory.server.profile=harness")
  static class Harness extends Booted {
    @Test
    void harnessIsSelectedByNameAndReportedAsApplied() throws Exception {
      reports(
          "harness",
          "off",
          "false",
          "none",
          "requireAgent=true requireSession=false agentPrivate=false grants=none",
          "default: admit=ALL supersede=ALL");
    }
  }

  @SpringBootTest(properties = "memory.server.profile=enterprise")
  static class Enterprise extends Booted {
    @Test
    void enterpriseIsSelectedByNameAndReportedAsApplied() throws Exception {
      reports(
          "enterprise",
          "on",
          "true",
          "attested-computation",
          "requireAgent=false requireSession=false agentPrivate=true grants=none",
          "default: admit=ALL supersede=HUMAN,VERIFIER,PIPELINE,IMPORT,CONSOLIDATION");
    }
  }

  @SpringBootTest(properties = "memory.server.profile=assistant")
  static class Assistant extends Booted {
    @Test
    void assistantIsSelectedByNameAndReportedAsApplied() throws Exception {
      reports(
          "assistant",
          "off",
          "false",
          "none",
          "requireAgent=false requireSession=false agentPrivate=false grants=none",
          "default: admit=ALL supersede=ALL");
    }
  }
}
