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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Review of #469: a request body is capped before it is parsed (memory.server.max-request-bytes),
 * so an oversized JSON body is refused 413 without being read into a tree, on every API route; the
 * cap is reported on /api/v1/config.
 */
@SpringBootTest(properties = "memory.server.max-request-bytes=4096")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RequestSizeCapHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  @Autowired private MockMvc mvc;

  private static String big() {
    return "{\"userId\":\"cap\",\"files\":{\"a.md\":\"" + "x".repeat(8000) + "\"}}";
  }

  @Test
  void aBodyOverTheCapIsRefused413BeforeItIsParsed() throws Exception {
    mvc.perform(post("/api/v1/okf/import").contentType(MediaType.APPLICATION_JSON).content(big()))
        .andExpect(status().isPayloadTooLarge());
    mvc.perform(post("/api/v1/memories").contentType(MediaType.APPLICATION_JSON).content(big()))
        .andExpect(status().isPayloadTooLarge());
  }

  @Test
  void aBodyUnderTheCapIsServedAndTheConfigReportsTheCap() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"cap\",\"memoryType\":\"semantic\",\"text\":\"Small.\",\"authority\":\"HUMAN\"}"))
        .andExpect(status().isCreated());
    mvc.perform(get("/api/v1/config")).andExpect(jsonPath("$.data.maxRequestBytes", is("4096")));
  }
}
