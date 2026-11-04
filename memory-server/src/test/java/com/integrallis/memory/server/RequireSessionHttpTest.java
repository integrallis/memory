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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code isolation.require-session} can be satisfied over REST (#83): a store naming its {@code
 * sessionId} carries the session component the policy requires and is admitted, and one naming none
 * is refused. Before the fix the session went into metadata only, so every store was refused
 * whatever it sent.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.require-session=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RequireSessionHttpTest {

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

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  @Test
  void aStoreNamingItsSessionIsAdmittedAndReadsBackWithIt() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "rs-kai",
                "memoryType", "semantic",
                "text", "Kai's flight leaves at nine.",
                "authority", "HUMAN",
                "sessionId", "trip-1"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.sessionId", is("trip-1")));

    // Still found by a search that names no session: the session narrows the scope it was
    // written under, not the segment the user reads.
    send("/api/v1/memories/search", Map.of("userId", "rs-kai", "query", "flight", "limit", 5))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].text", containsString("flight")));
  }

  @Test
  void aStoreNamingNoSessionIsStillRefused() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "rs-lee",
                "memoryType", "semantic",
                "text", "Lee's train leaves at ten.",
                "authority", "HUMAN"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("session")));
  }
}
