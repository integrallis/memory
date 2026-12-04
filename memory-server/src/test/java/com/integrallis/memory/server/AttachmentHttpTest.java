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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
 * #23 over HTTP: a read-only attachment is a 403 on write, widening it is 409, /config lists it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AttachmentHttpTest {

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
  private final ObjectMapper json = new ObjectMapper();

  private org.springframework.test.web.servlet.ResultActions send(
      String path, Map<String, String> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  @Test
  void aReadOnlyAttachmentRefusesWritesOverHttpAndCannotBeWidened() throws Exception {
    send(
            "/api/v1/attachments",
            Map.of("userId", "att-reader", "scope", "att-reader", "mode", "read_only"))
        .andExpect(status().isOk());

    send(
            "/api/v1/memories",
            Map.of(
                "userId",
                "att-reader",
                "memoryType",
                "semantic",
                "text",
                "A note.",
                "authority",
                "AGENT"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("attached read-only")));

    send(
            "/api/v1/attachments",
            Map.of("userId", "att-reader", "scope", "att-reader", "mode", "READ_WRITE"))
        .andExpect(status().isConflict());

    mvc.perform(get("/api/v1/config"))
        .andExpect(
            // A count since the #489 review, never the list.
            jsonPath("$.data.attachments", org.hamcrest.Matchers.matchesPattern("[1-9][0-9]*")));
  }

  @Test
  void anUnattachedPrincipalWritesAsBefore() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId",
                "att-free",
                "memoryType",
                "semantic",
                "text",
                "Free note.",
                "authority",
                "AGENT"))
        .andExpect(status().isCreated());
  }
}
