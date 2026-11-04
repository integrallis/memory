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
 * The forget routes refuse a field they do not know rather than dropping it. A dropped narrowing
 * field widens the selection, and applying a preview retires everything it matched, so an unknown
 * field is a 400 and nothing is previewed.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ForgetUnknownFieldHttpTest {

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

  private void claim(String user, String type, String text) throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", user,
                "memoryType", type,
                "text", text,
                "authority", "HUMAN",
                "subject", user,
                "predicate", "commute"))
        .andExpect(status().isCreated());
  }

  @Test
  void aPreviewWithAMisnamedSelectorIsRefusedNotWidened() throws Exception {
    claim("fu-a", "semantic", "Ana commutes by train.");
    claim("fu-a", "episodic", "Ana commuted by bus on Monday.");

    // "memoryType" is the field every other route names the type with; this one calls it "type".
    // Dropped, the preview matches the predicate in every type, and applying it retires both.
    send(
            "/api/v1/memories/forget/preview",
            Map.of("userId", "fu-a", "predicate", "commute", "memoryType", "episodic"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("memoryType")));
  }

  @Test
  void anApplyWithAnUnknownFieldIsRefused() throws Exception {
    claim("fu-b", "semantic", "Bo commutes by tram.");
    var preview =
        json.readTree(
            send(
                    "/api/v1/memories/forget/preview",
                    Map.of("userId", "fu-b", "predicate", "commute"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var previewId = preview.path("data").path("previewId").asString();

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fu-b",
                "previewId",
                previewId,
                "authority",
                "HUMAN",
                "memoryIds",
                java.util.List.of("not-this-one")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("memoryIds")));
  }
}
