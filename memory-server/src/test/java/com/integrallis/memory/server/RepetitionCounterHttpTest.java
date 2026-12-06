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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
 * #85, owner decision "all three": "strengthen on repetition" as an admission counter, switched on
 * by {@code memory.server.admission.repetition-counter}. A repeated statement is still an exact
 * duplicate (nothing new is written), and the memory it repeats counts it. The default (off) is
 * pinned in {@link LifecycleDecayDefaultHttpTest}.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.admission.repetition-counter=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RepetitionCounterHttpTest {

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

  @Test
  void aRepeatedStatementIsCountedOnTheMemoryItRepeats() throws Exception {
    var body =
        json.writeValueAsString(
            Map.of(
                "userId", "rep-a",
                "memoryType", "semantic",
                "text", "Jordan prefers oolong tea.",
                "authority", "HUMAN"));
    var first =
        mvc.perform(post("/api/v1/memories").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(first).path("data").path("id").asString();
    var hash = json.readTree(first).path("data").path("contentHash").asString();

    for (var i = 0; i < 2; i++) {
      mvc.perform(post("/api/v1/memories").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(header().string("Memory-Decision", "EXACT_DUPLICATE"));
    }

    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "rep-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata['memory.repetitions']").value("2"))
        .andExpect(jsonPath("$.data.metadata['memory.repeatedAt']").isString())
        .andExpect(jsonPath("$.data.contentHash").value(hash));
  }

  @Test
  void configReportsTheCounter() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.repetitionCounter").value("true"));
  }
}
