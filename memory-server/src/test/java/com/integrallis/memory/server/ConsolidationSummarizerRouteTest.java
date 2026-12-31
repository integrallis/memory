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

import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Consolidation builds a summarizer of its own when the summarizer stage is off, from {@code
 * memory.server.summarizer.model}. {@code /config} must say which model that is and where it runs:
 * a {@code summarizerRoute} ending in {@code (off)} while consolidation calls a model, possibly a
 * hosted one, is a declaration contradicting the effect.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.summarizer.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.summarizer.model=modeljars:org.example:stub-summary:1.0.0"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsolidationSummarizerRouteTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };
    }

    @Bean
    @Primary
    LocalModels stubLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String route() {
              return "modeljars/stub-backend";
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              return "A summary.";
            }
          };
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void theSummarizerConsolidationBuiltIsReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.summarizerRoute", endsWith("(off)")))
        .andExpect(jsonPath("$.data.consolidationSummarizerRoute", is("modeljars/stub-backend")));
  }
}
