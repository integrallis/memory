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
import com.integrallis.memory.api.inference.Summarizer;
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
 * Part of #473: {@code POST /api/v1/memories/consolidate} acts as the caller, as {@code
 * /maintenance} does. Before, the route built no principal and consolidation ran as its own agent
 * for whatever segment the body named, so neither a read-only attachment nor agent isolation could
 * stop a caller triggering it. The full fix (the caller from its credential) is credential identity
 * slice S1.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidateRoutePrincipalHttpTest {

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

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY";
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  @Test
  void theSegmentsOwnUserMayConsolidate() throws Exception {
    send("/api/v1/memories/consolidate", Map.of("userId", "c-owner")).andExpect(status().isOk());
  }

  @Test
  void aReadOnlyAttachmentRefusesConsolidation() throws Exception {
    send("/api/v1/attachments", Map.of("userId", "c-ro", "scope", "c-ro", "mode", "READ_ONLY"))
        .andExpect(status().isOk());

    send("/api/v1/memories/consolidate", Map.of("userId", "c-ro"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("read-only")));
  }

  @Test
  void anAgentIsRefusedWhileAgentMemoriesArePrivate() throws Exception {
    send("/api/v1/memories/consolidate", Map.of("userId", "c-iso", "agentId", "helper"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("agent memories are private")));
  }
}
