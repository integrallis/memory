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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code memory.facts.fail-on-error} means the same on the local extractor as on the hosted one:
 * with it on, a store whose extraction call failed is refused rather than stored whole as though
 * extraction had found nothing. Before the fix only the hosted extractor read the setting.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:failing-chat:1.0.0",
      "memory.facts.fail-on-error=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LocalFactsFailOnErrorTest {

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
    @Primary
    LocalModels failingLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              throw new IllegalStateException("model failed to load");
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
  private final ObjectMapper json = new ObjectMapper();

  /**
   * The failure propagates, as the hosted extractor's does: a running server answers it with 500,
   * and MockMvc rethrows it, so the test asserts the exception and that nothing was stored.
   */
  @Test
  void aFailedExtractionIsAnErrorNotAWholeTextStore() throws Exception {
    var store =
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                json.writeValueAsString(
                    Map.of(
                        "userId", "ff-ada",
                        "memoryType", "semantic",
                        "text", "Ada works at Initech.",
                        "authority", "HUMAN")));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> mvc.perform(store))
        .hasRootCauseMessage("model failed to load");

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "ff-ada", "query", "Ada works at Initech.", "limit", 5))))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                "$.data", org.hamcrest.Matchers.hasSize(0)));
  }
}
