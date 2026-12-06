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
 * The fusion check through the properties path (review of #603): with one retriever, a non-default
 * fusion starts the server when {@code memory.server.retrieval.temporal-window} adds a ranking, and
 * {@code /api/v1/config} reports all three, the check living in {@code MemoryProfile.Retrieval}
 * since #588.
 */
@SpringBootTest(
    properties = {
      "memory.server.retrieval.mode=semantic",
      "memory.server.retrieval.fusion=adaptive",
      "memory.server.retrieval.temporal-window=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FusionWithTemporalWindowPropertiesHttpTest {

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

  @Test
  void anAdaptiveFusionOverOneRetrieverStartsWhenTheWindowAddsARanking() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.fusion").value("adaptive"))
        .andExpect(jsonPath("$.data.temporalWindow").value("true"))
        .andExpect(jsonPath("$.data.entityBoost").value("false"))
        .andExpect(jsonPath("$.data.retrieval", org.hamcrest.Matchers.startsWith("semantic")));
  }
}
