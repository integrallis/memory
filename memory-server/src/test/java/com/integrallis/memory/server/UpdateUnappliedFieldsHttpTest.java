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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * {@code PUT /api/v1/memories/{type}/{id}} refuses the create-only fields it does not apply, as
 * create refuses {@code singleValued} (#193): an update that silently kept the old claim key, the
 * old valid time or the old trust while answering 200 reads as though it had changed them.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UpdateUnappliedFieldsHttpTest {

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

  @ParameterizedTest
  @CsvSource({
    "singleValued, true",
    "subject, jordan",
    "predicate, employer",
    "object, Acme",
    "validFrom, 2020-01-01T00:00:00Z",
    "occurredAt, 2020-01-01T00:00:00Z",
    "source, connector:web",
    "sessionId, s-9"
  })
  void anUpdateNamingAFieldItDoesNotApplyIsRefused(String field, String value) throws Exception {
    var user = "up-" + field.toLowerCase(java.util.Locale.ROOT);
    var created =
        json.readTree(
            mvc.perform(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "userId", user,
                                    "memoryType", "semantic",
                                    "text", "Jordan works at Initech.",
                                    "authority", "HUMAN"))))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var id = created.path("data").path("id").asString();

    var body = new HashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("text", "Jordan works at Acme.");
    body.put("authority", "HUMAN");
    body.put(field, field.equals("singleValued") ? Boolean.valueOf(value) : value);
    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString(field)));
  }
}
