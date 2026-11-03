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

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.List;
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
import tools.jackson.databind.ObjectMapper;

/** #85 over HTTP: no apply without a dry run, no ids outside it, a certificate naming both. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ForgetEndpointTest {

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

  private org.springframework.test.web.servlet.ResultActions send(
      String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private String store(String user, String type, String text) throws Exception {
    var body =
        send(
                "/api/v1/memories",
                Map.of("userId", user, "memoryType", type, "text", text, "authority", "AGENT"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  @Test
  void anApplyWithoutADryRunIsRefused() throws Exception {
    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId", "fg-a", "previewId", "nope", "ids", List.of("x"), "authority", "HUMAN"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("dry run")));
  }

  @Test
  void idsOutsideTheDryRunAreRefusedAndTheCertificateNamesSelectorAndAuthority() throws Exception {
    var episode = store("fg-b", "episodic", "Attended the launch.");
    var fact = store("fg-b", "semantic", "Jordan works at Acme.");
    var preview =
        json.readTree(
            send("/api/v1/memories/forget/preview", Map.of("userId", "fg-b", "type", "episodic"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ids", contains(episode)))
                .andReturn()
                .getResponse()
                .getContentAsString());
    var previewId = preview.path("data").path("previewId").asString();

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fg-b",
                "previewId",
                previewId,
                "ids",
                List.of(episode, fact),
                "authority",
                "HUMAN"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString(fact)));

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fg-b",
                "previewId",
                previewId,
                "ids",
                List.of(episode),
                "authority",
                "HUMAN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.selector", is("type=episodic")))
        .andExpect(jsonPath("$.data.authority", is("HUMAN")))
        .andExpect(jsonPath("$.data.forgotten", contains(episode)));
  }
}
