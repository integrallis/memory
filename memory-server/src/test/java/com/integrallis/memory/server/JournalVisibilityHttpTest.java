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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #307 over REST: {@code GET /api/v1/journal} lists a failed task's discarded note, its {@code
 * TASK_SETTLED} line and a forget's {@code FORGET_APPLIED} line to the segment's user, lists the
 * task's lines to the agent that ran it, and lists neither to another agent while agent memories
 * are private. The rule is {@code Memory.journal}'s; {@code JournalVisibilityTest} holds its table.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JournalVisibilityHttpTest {

  private static final String USER = "journal-vis";

  @DynamicPropertySource
  static void journal(DynamicPropertyRegistry registry) throws IOException {
    var file = Files.createTempDirectory("journal-vis-").resolve("journal.ndjson");
    file.toFile().deleteOnExit();
    file.getParent().toFile().deleteOnExit();
    registry.add("memory.server.audit.journal", file::toString);
    registry.add("memory.server.isolation.agent-private", () -> "true");
  }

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

  private ResultActions send(String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private JsonNode data(ResultActions result) throws Exception {
    return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
  }

  private List<AdmissionJournal.Entry> journalAs(String agentId) throws Exception {
    var request = get("/api/v1/journal").param("userId", USER);
    if (agentId != null) {
      request = request.param("agentId", agentId);
    }
    var lines = data(mvc.perform(request).andExpect(status().isOk()));
    var entries = new ArrayList<AdmissionJournal.Entry>();
    lines.forEach(line -> entries.add(AdmissionJournal.Entry.parse(line.asString())));
    return entries;
  }

  @Test
  void discardTaskAndForgetLinesReachTheUserAndTheProducingAgentOnly() throws Exception {
    var task =
        data(send("/api/v1/tasks", Map.of("userId", USER, "agentId", "planner"))
                .andExpect(status().isCreated()))
            .get("taskId")
            .asString();
    var note =
        data(send(
                    "/api/v1/tasks/" + task + "/notes",
                    Map.of("userId", USER, "agentId", "planner", "text", "Vault key note."))
                .andExpect(status().isCreated()))
            .get("noteId")
            .asString();
    send(
            "/api/v1/tasks/" + task + "/end",
            Map.of("userId", USER, "agentId", "planner", "outcome", "failed"))
        .andExpect(status().isOk());

    send(
            "/api/v1/memories",
            Map.of(
                "userId",
                USER,
                "memoryType",
                "episodic",
                "text",
                "Forget me.",
                "authority",
                "HUMAN"))
        .andExpect(status().isCreated());
    var previewId =
        data(send("/api/v1/memories/forget/preview", Map.of("userId", USER, "type", "episodic"))
                .andExpect(status().isOk()))
            .get("previewId")
            .asString();
    send(
            "/api/v1/memories/forget/apply",
            Map.of("userId", USER, "previewId", previewId, "authority", "HUMAN"))
        .andExpect(status().isOk());

    var user = journalAs(null);
    assertThat(user).anyMatch(e -> e.recordId().equals(note) && isRetired(e));
    assertThat(user).anyMatch(e -> isSettled(e, task));
    assertThat(user).anyMatch(e -> e.outcome() == AdmissionJournal.Outcome.FORGET_APPLIED);

    var planner = journalAs("planner");
    assertThat(planner).anyMatch(e -> e.recordId().equals(note) && isRetired(e));
    assertThat(planner).anyMatch(e -> isSettled(e, task));
    assertThat(planner).noneMatch(e -> e.outcome() == AdmissionJournal.Outcome.FORGET_APPLIED);

    var coder = journalAs("coder");
    assertThat(coder).noneMatch(e -> e.recordId().equals(note));
    assertThat(coder).noneMatch(e -> isSettled(e, task));
    assertThat(coder).noneMatch(e -> e.outcome() == AdmissionJournal.Outcome.FORGET_APPLIED);
  }

  private static boolean isRetired(AdmissionJournal.Entry entry) {
    return entry.outcome() == AdmissionJournal.Outcome.RETIRED;
  }

  private static boolean isSettled(AdmissionJournal.Entry entry, String task) {
    return entry.outcome() == AdmissionJournal.Outcome.TASK_SETTLED
        && entry.otherId().filter(task::equals).isPresent();
  }
}
