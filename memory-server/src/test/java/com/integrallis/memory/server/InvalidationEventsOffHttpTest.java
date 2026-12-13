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

/** #26 over HTTP, events off. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InvalidationEventsOffHttpTest {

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

  private static final MemoryScope SCOPE = MemoryScope.of("default", "events-off");
  private static final Principal WHO = Principal.user("events-off", "default");

  private void claim(String id, String predicate, String text) {
    memory.remember(
        WHO,
        MemoryRecord.create(
            id,
            SCOPE,
            "semantic",
            text,
            Map.of("subject", "issue-17", "predicate", predicate, "authority", "AGENT"),
            Instant.parse("2026-03-01T00:00:00Z")));
  }

  private org.springframework.test.web.servlet.ResultActions fire(String predicate)
      throws Exception {
    var body =
        Map.of(
            "userId",
            "events-off",
            "source",
            "ci",
            "subject",
            "issue-17",
            "predicate",
            predicate,
            "reason",
            "corrected",
            "authority",
            "PIPELINE",
            "reference",
            "PR #412 merged");
    return mvc.perform(
        post("/api/v1/events")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  @Test
  void multiPartitionPreviewAndApplyAreAlsoDisabled() throws Exception {
    for (var route : java.util.List.of("preview", "apply")) {
      mvc.perform(
              post("/api/v1/events/" + route).contentType(MediaType.APPLICATION_JSON).content("{}"))
          .andExpect(status().isConflict());
    }
  }

  @Test
  void withEventsOffTheEndpointRefusesAndTheClaimStaysOpen() throws Exception {
    claim("off-open", "status.open", "Issue 17 is open.");

    fire("status.*").andExpect(status().isConflict());

    assertThat(memory.get(WHO, SCOPE, "off-open").orElseThrow().validity().isOpenValidity())
        .isTrue();
    mvc.perform(get("/api/v1/config")).andExpect(jsonPath("$.data.eventsEnabled", is("false")));
  }
}
