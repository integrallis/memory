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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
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
 * Review of #467 (third pass), E1 over HTTP: the REST write routes refuse a system authority
 * (CONSOLIDATION) with 400 and store nothing. REST takes no free-form metadata, so reserved keys
 * cannot be named here at all; {@code EngineProvenanceConformanceTest} covers them on the facade
 * paths every surface writes through.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EngineProvenanceHttpTest {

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
  @Autowired private Memory memory;

  private String body(String user, String text, String authority) throws Exception {
    return json.writeValueAsString(
        Map.of("userId", user, "text", text, "memoryType", "semantic", "authority", authority));
  }

  @Test
  void aWriteStatingConsolidationIsRefusedAndStoresNothing() throws Exception {
    var user = "u-forge";
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Forged summary.", "CONSOLIDATION")))
        .andExpect(status().isBadRequest());
    assertThat(memory.engine().records(MemoryScope.of("default", user))).isEmpty();
  }

  @Test
  void anUpdateStatingConsolidationIsRefusedAndLeavesTheRecordOpen() throws Exception {
    var user = "u-forge-update";
    var stored =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body(user, "Jordan likes tea.", "HUMAN")))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(stored).path("data").path("id").asString();
    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Jordan likes coffee.", "CONSOLIDATION")))
        .andExpect(status().isBadRequest());
    var scope = MemoryScope.of("default", user);
    assertThat(memory.engine().get(scope, id).orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(memory.engine().records(scope)).hasSize(1);
  }
}
