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
 * Review of #477: when the embedding model fails (the #466 race answered "softmax input contains
 * NaN" as a 400), the server answers 503, which says retry later, not 400, which says the request
 * was wrong and must not be retried.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ModelFailureIs503HttpTest {

  @TestConfiguration
  static class Toys {
    // The failure ModelJarsEmbedder raises when the model fails (ModelJarsEmbedderTest covers
    // that wrapping; models-api is not on this module's classpath).
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          throw inferenceFailure("embedding model failed: softmax input contains NaN at index 13");
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  /**
   * By name, so this test compiles (and fails, with the model's IllegalArgumentException) against a
   * build without the type.
   */
  static RuntimeException inferenceFailure(String message) {
    var cause = new IllegalArgumentException("softmax input contains NaN at index 13");
    try {
      return (RuntimeException)
          Class.forName("com.integrallis.memory.api.inference.InferenceFailedException")
              .getConstructor(String.class, Throwable.class)
              .newInstance(message, cause);
    } catch (ReflectiveOperationException absent) {
      return cause;
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void aStoreWhoseEmbeddingFailsAnswers503() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "mf",
                            "memoryType", "semantic",
                            "text", "Anything at all.",
                            "authority", "HUMAN"))))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error", org.hamcrest.Matchers.containsString("softmax")));
  }
}
