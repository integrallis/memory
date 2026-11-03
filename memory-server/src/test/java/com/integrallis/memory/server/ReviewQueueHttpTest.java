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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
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

/** #84 over HTTP: a conflict is listed, resolving it settles it, /config reports the queue. */
@SpringBootTest(properties = "memory.server.review.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReviewQueueHttpTest {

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
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private static final MemoryScope SCOPE = MemoryScope.of("default", "rq-jordan");
  private static final Principal WHO = Principal.user("rq-jordan", "default");

  private void claim(String id, String text, String trust, String at) {
    memory.remember(
        WHO,
        MemoryRecord.create(
            id,
            SCOPE,
            "semantic",
            text,
            Map.of(
                "subject", "jordan", "predicate", "employer", "trust", trust, "authority", "AGENT"),
            Instant.parse(at)));
  }

  @Test
  void aConflictIsListedAndAcceptingItSettlesIt() throws Exception {
    claim("rq-old", "Jordan works at Acme.", "authoritative", "2026-03-01T00:00:00Z");
    claim("rq-new", "Jordan works at Globex.", "untrusted", "2026-04-01T00:00:00Z");

    var listed =
        json.readTree(
            mvc.perform(get("/api/v1/review").param("userId", "rq-jordan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].candidateId", is("rq-new")))
                .andReturn()
                .getResponse()
                .getContentAsString());
    var itemId = listed.path("data").get(0).path("id").asString();

    mvc.perform(
            post("/api/v1/review/" + itemId + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "rq-jordan",
                            "action",
                            "accept_candidate",
                            "authority",
                            "HUMAN",
                            "reason",
                            "checked"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status", is("RESOLVED")));

    assertThat(memory.get(WHO, SCOPE, "rq-old").orElseThrow().validity().isOpenValidity())
        .isFalse();
    mvc.perform(
            post("/api/v1/review/" + itemId + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "rq-jordan", "action", "dismiss", "authority", "HUMAN"))))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/config")).andExpect(jsonPath("$.data.reviewQueue", is("on")));
  }
}
