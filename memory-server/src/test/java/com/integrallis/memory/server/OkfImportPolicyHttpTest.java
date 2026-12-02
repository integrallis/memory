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

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
 * #19 over REST under a write policy that admits only HUMAN writes: an import is refused with 403
 * before anything is read or written, and {@code /api/v1/config} reports the refusal.
 */
@SpringBootTest(properties = "memory.server.admission.policy.may-admit=HUMAN")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfImportPolicyHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  @Autowired private MockMvc refusing;

  @Test
  void anImportIsRefusedWithNothingWrittenAndTheConfigSaysSo() throws Exception {
    OkfHttpTest.importInto(refusing, "okf-refused", OkfHttpTest.bundle())
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("does not admit IMPORT")));
    refusing
        .perform(get("/api/v1/records").param("userId", "okf-refused").param("namespace", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()", is(0)));
    refusing
        .perform(get("/api/v1/config"))
        .andExpect(
            jsonPath(
                "$.data.okf",
                is("export, import (refused as IMPORT by the default write policy)")));
  }
}
