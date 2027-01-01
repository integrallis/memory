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

import com.integrallis.memory.api.inference.Embedder;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code memory.server.retrieval.fused-rerank-window} (#844) reaches the server's retrieval: {@code
 * /api/v1/config} reports the window, and a non-default one is named in {@code retrieval}.
 */
class FusedRerankWindowHttpTest {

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

  @Nested
  @SpringBootTest
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @org.springframework.context.annotation.Import(Toys.class)
  class ByDefault {
    @Autowired private MockMvc mvc;

    @Test
    void theWindowIsNine() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.fusedRerankWindow", Matchers.is("9")))
          .andExpect(
              jsonPath("$.data.retrieval", Matchers.not(Matchers.containsString("fusedRerank"))));
    }
  }

  @Nested
  @SpringBootTest(properties = "memory.server.retrieval.fused-rerank-window=0")
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @org.springframework.context.annotation.Import(Toys.class)
  class SwitchedOff {
    @Autowired private MockMvc mvc;

    @Test
    void theWindowIsZeroAndNamed() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.fusedRerankWindow", Matchers.is("0")))
          .andExpect(jsonPath("$.data.retrieval", Matchers.endsWith(" fusedRerank=0")));
    }
  }
}
