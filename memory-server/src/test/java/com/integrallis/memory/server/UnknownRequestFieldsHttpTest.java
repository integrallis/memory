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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * A request field the server does not apply is refused or named, never dropped. Two shapes of the
 * same defect: a typed body drops a field it has no property for (Jackson's default), and the
 * search body binds reference-system fields ({@code mode}, {@code textWeight}, ...) it then
 * ignores, saying so only in a log line printed once per process.
 */
@SpringBootTest(
    properties = {
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Disabled("#244: refusing or naming unknown fields changes what the API accepts; owner decision")
class UnknownRequestFieldsHttpTest {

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
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void aTypedBodyWithAFieldItDoesNotKnowIsRefused() throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"default","subjectId":"uf-a","requestId":"DSAR-1",\
                    "issuedBy":"dpo@acme","confirmSegment":"default/uf-a","dryRun":true,\
                    "dry_run":true}"""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("dry_run")));
  }

  @Test
  void aSearchNamingAFieldItIgnoresSaysSoInTheResponse() throws Exception {
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "uf-b", "query", "tea", "mode", "TEXT"))))
        .andExpect(jsonPath("$.message", containsString("mode")));
  }
}
