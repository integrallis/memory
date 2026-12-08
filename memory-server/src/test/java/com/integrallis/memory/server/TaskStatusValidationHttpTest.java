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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
import java.util.Map;
import org.hamcrest.Matchers;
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
 * #614 item 2: a task's progress and the authored lifecycle (#58) share the metadata key {@code
 * status}. A task write whose status is not a task status ({@code open}, {@code in-progress},
 * {@code done}) is refused with a 400 naming the accepted values, whether the value came as {@code
 * metadata.status} or as the top-level {@code status}, on a create and on an update; before, {@code
 * "deprecated"} changed the task's authored lifecycle and any value was stored with a 201, leaving
 * a task the board could not read.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskStatusValidationHttpTest {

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

  private org.springframework.test.web.servlet.ResultActions task(
      String user, Map<String, String> metadata, String topLevelStatus) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "task");
    body.put("text", "Rotate the signing key.");
    body.put("metadata", metadata);
    if (topLevelStatus != null) {
      body.put("status", topLevelStatus);
    }
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Authored.body(body))));
  }

  @Test
  void aTaskStatusOutsideTheTaskValuesIsRefused() throws Exception {
    task("task-a", Map.of("taskId", "rotate", "status", "deprecated"), null)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", Matchers.containsString("open, in-progress or done")));
    task("task-a", Map.of("taskId", "rotate", "status", "banana"), null)
        .andExpect(status().isBadRequest());
    task("task-a", Map.of("taskId", "rotate"), "deprecated").andExpect(status().isBadRequest());
  }

  @Test
  void aTaskStatusIsAcceptedAndAnUpdateCannotCorruptIt() throws Exception {
    var created =
        task("task-b", Map.of("taskId", "rotate", "status", "in-progress"), null)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.metadata.status").value("in-progress"))
            .andReturn();
    var id = json.readTree(created.getResponse().getContentAsString()).at("/data/id").asString();

    var update = new LinkedHashMap<String, Object>();
    update.put("userId", "task-b");
    update.put("memoryType", "task");
    update.put("text", "Rotate the signing key.");
    update.put("authority", "AGENT");
    update.put("status", "deprecated");
    mvc.perform(
            put("/api/v1/memories/task/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)))
        .andExpect(status().isBadRequest());

    update.remove("status");
    update.put("metadata", Map.of("status", "done"));
    mvc.perform(
            put("/api/v1/memories/task/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata.status").value("done"));
  }
}
