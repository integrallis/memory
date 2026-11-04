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

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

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
 * {@code /config} reports the embedder pool the server sizes, not the declared setting: {@code
 * embedder-workers=0} means "auto" (a third of the cores, at least one), and an arm that records
 * {@code embedderWorkers=0} beside its result has recorded a declaration, not a configuration.
 */
@SpringBootTest(properties = {"memory.server.embedder-workers=0"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EmbedderWorkersReportedTest {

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
  }

  @Autowired private MockMvc mvc;

  @Test
  void autoIsReportedAsThePoolSizeItResolvesTo() throws Exception {
    var expected = Math.max(1, Runtime.getRuntime().availableProcessors() / 3);
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.embedderWorkers", is(String.valueOf(expected))));
  }
}
