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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import tools.jackson.databind.ObjectMapper;

/**
 * #85, owner decision "all three": per-type decay as a profile setting, here through the property
 * the {@code adhoc} profile is built from ({@code memory.server.lifecycle.decay}). Episodic
 * memories get a one-day lifetime; maintenance retires a backdated episode and keeps a semantic
 * fact of the same age; {@code /api/v1/config} reports the setting and the type's constants. The
 * default (empty) is pinned in {@link LifecycleDecayDefaultHttpTest}.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.lifecycle.decay=episodic=ttl:P1D"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LifecycleDecayHttpTest {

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
  @Autowired private ObjectMapper json;

  static String store(MockMvc mvc, ObjectMapper json, String user, String type, String text)
      throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", user,
                                "memoryType", type,
                                "text", text,
                                "authority", "HUMAN",
                                "occurredAt", "2026-01-01T00:00:00Z"))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  static org.springframework.test.web.servlet.ResultActions maintain(
      MockMvc mvc, ObjectMapper json, String user) throws Exception {
    return mvc.perform(
        post("/api/v1/memories/maintenance")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("userId", user, "deduplicate", "false"))));
  }

  @Test
  void maintenanceRetiresOnlyTheConfiguredType() throws Exception {
    var episode = store(mvc, json, "decay-a", "episodic", "Lunch with Kim at the harbour.");
    var fact = store(mvc, json, "decay-a", "semantic", "Kim works at the harbour office.");

    maintain(mvc, json, "decay-a")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.lifecycle.episodic.expiredByTtl").value(1))
        .andExpect(jsonPath("$.data.lifecycle.semantic.expiredByTtl").value(0));
    mvc.perform(get("/api/v1/memories/episodic/" + episode).param("userId", "decay-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations[0].reason").value("EXPIRED"));
    mvc.perform(get("/api/v1/memories/semantic/" + fact).param("userId", "decay-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations.length()").value(0));
  }

  @Test
  void configReportsTheSettingAndTheTypesConstants() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data['profile.lifecycle.decay']").value("episodic=ttl:PT24H"))
        .andExpect(
            jsonPath("$.data['type.episodic.ttl']")
                .value(org.hamcrest.Matchers.startsWith("default=PT24H max=PT24H")))
        .andExpect(jsonPath("$.data['type.semantic.ttl']").value("none"));
  }
}
