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
 * #614: a task's progress and the authored lifecycle (#58) used to share the metadata key {@code
 * status}; #614 item 2 gave progress its own key, {@code metadata.progress}. A task write whose
 * progress is not {@code open}, {@code in-progress} or {@code done} is refused with a 400 naming
 * the accepted values, on a create and on an update.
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
  void aProgressOutsideTheTaskValuesIsRefused() throws Exception {
    task("task-a", Map.of("taskId", "rotate", "progress", "deprecated"), null)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", Matchers.containsString("open, in-progress or done")));
    task("task-a", Map.of("taskId", "rotate", "status", "banana"), null)
        .andExpect(status().isBadRequest());
    // metadata.status (progress, for one release) with a top-level status (lifecycle) would both
    // land on one key.
    task("task-a", Map.of("taskId", "rotate", "status", "open"), "deprecated")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", Matchers.containsString("metadata.progress")));
  }

  /**
   * #614 item 2: progress has its own key, {@code metadata.progress}; {@code metadata.status} is
   * still accepted for one release and stored as progress; and the top-level {@code status} is the
   * task's authored lifecycle, beside its progress.
   */
  @Test
  void progressHasItsOwnKeyAndTheOldFieldIsMappedToIt() throws Exception {
    var created =
        task("task-b", Map.of("taskId", "rotate", "status", "in-progress"), null)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.metadata.progress").value("in-progress"))
            .andExpect(jsonPath("$.data.metadata.status").doesNotExist())
            .andReturn();
    var id = json.readTree(created.getResponse().getContentAsString()).at("/data/id").asString();

    task("task-c", Map.of("taskId", "audit", "progress", "open"), "deprecated")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.metadata.progress").value("open"))
        .andExpect(jsonPath("$.data.status").value("deprecated"));

    var update = new LinkedHashMap<String, Object>();
    update.put("userId", "task-b");
    update.put("memoryType", "task");
    update.put("text", "Rotate the signing key.");
    update.put("authority", "AGENT");
    update.put("metadata", Map.of("progress", "banana"));
    mvc.perform(
            put("/api/v1/memories/task/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)))
        .andExpect(status().isBadRequest());

    update.put("metadata", Map.of("progress", "done"));
    mvc.perform(
            put("/api/v1/memories/task/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata.progress").value("done"));
  }

  @Test
  void configReportsTheMigration() throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.taskProgressMigrated").value("0"));
  }
}
