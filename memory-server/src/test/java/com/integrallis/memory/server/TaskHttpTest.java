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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #292 over REST: {@code POST /api/v1/tasks}, {@code /tasks/{id}/notes} and {@code /tasks/{id}/end}
 * map one to one onto {@code Memory.openTask}, {@code TaskScope.note} and {@code succeed}/{@code
 * fail}/{@code close}. A failed task leaves search unchanged, a verified success is searchable, a
 * child's notes join its parent's, and every counter and switch is on {@code /api/v1/config}. Agent
 * privacy is on, so another agent's task is a 403.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskHttpTest {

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

  private ResultActions post(String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  private JsonNode data(ResultActions result) throws Exception {
    return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
  }

  private String begin(Map<String, Object> body) throws Exception {
    return data(post("/api/v1/tasks", body).andExpect(status().isCreated()))
        .get("taskId")
        .asString();
  }

  private static Map<String, Object> body(Object... pairs) {
    var map = new HashMap<String, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      map.put((String) pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private String search(String userId, String query) throws Exception {
    return mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(Map.of("userId", userId, "query", query, "limit", 10))))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private long config(String key) throws Exception {
    return Long.parseLong(
        data(mvc.perform(get("/api/v1/config")).andExpect(status().isOk())).get(key).asString());
  }

  @Test
  void aFailedTaskLeavesSearchUnchangedAndIsCounted() throws Exception {
    var before = config("sessionStagedFailed");
    var task = begin(body("userId", "task-fail"));
    post("/api/v1/tasks/" + task + "/notes", body("userId", "task-fail", "text", "Zebra cache."))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.staged").value(1));
    assertThat(search("task-fail", "zebra cache")).doesNotContain("Zebra cache.");

    post(
            "/api/v1/tasks/" + task + "/end",
            body("userId", "task-fail", "outcome", "failed", "reason", "tests red"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outcome").value("FAILED"))
        .andExpect(jsonPath("$.data.settlement").value("DISCARDED"))
        .andExpect(jsonPath("$.data.discarded").value(1));

    assertThat(search("task-fail", "zebra cache")).doesNotContain("Zebra cache.");
    assertThat(config("sessionStagedFailed")).isEqualTo(before + 1);
    // Settled means gone: a second end finds no open task.
    post("/api/v1/tasks/" + task + "/end", body("userId", "task-fail", "outcome", "failed"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aVerifiedSuccessIsPromotedAndSearchable() throws Exception {
    var task = begin(body("userId", "task-ok"));
    post("/api/v1/tasks/" + task + "/notes", body("userId", "task-ok", "text", "Quokka build."))
        .andExpect(status().isCreated());

    var result =
        data(
            post(
                    "/api/v1/tasks/" + task + "/end",
                    body(
                        "userId",
                        "task-ok",
                        "outcome",
                        "succeeded",
                        "authority",
                        "VERIFIER",
                        "command",
                        "./gradlew test",
                        "exitCode",
                        0,
                        "reportHash",
                        "sha256:feed"))
                .andExpect(status().isOk()));
    assertThat(result.get("settlement").asString()).isEqualTo("PROMOTED");
    assertThat(result.get("promoted").asInt()).isEqualTo(1);
    assertThat(result.get("authority").asString()).isEqualTo("VERIFIER");
    assertThat(result.get("refused").asInt()).isZero();
    assertThat(result.get("queuedForReview").asInt()).isZero();
    assertThat(search("task-ok", "quokka build")).contains("Quokka build.");
  }

  @Test
  void aSuccessMustSayWhoReportedIt() throws Exception {
    var task = begin(body("userId", "task-auth"));
    post("/api/v1/tasks/" + task + "/end", body("userId", "task-auth", "outcome", "succeeded"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("authority")));
  }

  @Test
  void theContextIsReturnedAtBegin() throws Exception {
    var seed = begin(body("userId", "task-ctx"));
    post("/api/v1/tasks/" + seed + "/notes", body("userId", "task-ctx", "text", "Ocelot deploys."));
    post(
        "/api/v1/tasks/" + seed + "/end",
        body("userId", "task-ctx", "outcome", "succeeded", "authority", "HUMAN"));

    post(
            "/api/v1/tasks",
            body("userId", "task-ctx", "contextQuery", "ocelot deploys", "contextLimit", 3))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.context[0].text").value("Ocelot deploys."));
  }

  @Test
  void aChildsNotesJoinItsParentAndAFailingParentDiscardsThem() throws Exception {
    var parent = begin(body("userId", "task-nest"));
    var child = begin(body("userId", "task-nest", "parentTaskId", parent));
    post("/api/v1/tasks/" + child + "/notes", body("userId", "task-nest", "text", "Child note."))
        .andExpect(status().isCreated());
    post(
            "/api/v1/tasks/" + child + "/end",
            body("userId", "task-nest", "outcome", "succeeded", "authority", "AGENT"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.settlement").value("MERGED_INTO_PARENT"))
        .andExpect(jsonPath("$.data.parentTaskId").value(parent));

    post("/api/v1/tasks/" + parent + "/end", body("userId", "task-nest", "outcome", "failed"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.staged").value(1))
        .andExpect(jsonPath("$.data.discarded").value(1));
    assertThat(search("task-nest", "child note")).doesNotContain("Child note.");
  }

  @Test
  void endWithNoOutcomeAppliesTheTasksUnsettledRule() throws Exception {
    var task = begin(body("userId", "task-none", "onUnsettled", "promote"));
    post("/api/v1/tasks/" + task + "/notes", body("userId", "task-none", "text", "Narwhal."));
    post("/api/v1/tasks/" + task + "/end", body("userId", "task-none"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outcome").value("ABANDONED"))
        .andExpect(jsonPath("$.data.settlement").value("PROMOTED"))
        .andExpect(jsonPath("$.data.authority").value("AGENT"));
  }

  @Test
  void anotherAgentsTaskIsForbiddenAndAnUnknownOneIsNotFound() throws Exception {
    var task = begin(body("userId", "task-iso", "agentId", "planner"));
    post(
            "/api/v1/tasks/" + task + "/notes",
            body("userId", "task-iso", "agentId", "coder", "text", "Injected."))
        .andExpect(status().isForbidden());
    post(
            "/api/v1/tasks/" + task + "/end",
            body("userId", "task-iso", "agentId", "coder", "outcome", "failed"))
        .andExpect(status().isForbidden());
    post(
            "/api/v1/tasks/" + task + "/notes",
            body("userId", "task-iso", "agentId", "planner", "text", "Mine."))
        .andExpect(status().isCreated());
    post("/api/v1/tasks/task-missing/notes", body("userId", "task-iso", "text", "x"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aBodyNamingAFieldTheRouteDoesNotTakeIsRefused() throws Exception {
    post("/api/v1/tasks", body("userId", "task-strict", "sessionId", "s-1"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("sessionId")));
    var task = begin(body("userId", "task-strict"));
    post(
            "/api/v1/tasks/" + task + "/end",
            body("userId", "task-strict", "outcome", "succeded", "authority", "AGENT"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("succeded")));
  }

  @Test
  void theOutcomeGateIsReportedOffAndEveryTaskCounterIsOnConfig() throws Exception {
    var config = data(mvc.perform(get("/api/v1/config")).andExpect(status().isOk()));
    assertThat(config.get("taskOutcomeGate").asString()).isEqualTo("false");
    for (var key :
        new String[] {"sessionStagedFailed", "sessionStagedAbandoned", "sessionStagedUnverified"}) {
      assertThat(config.has(key)).as(key).isTrue();
    }
  }

  @Test
  void theStatusRouteReportsAnOpenTaskThenItsSettlement() throws Exception {
    var parent = begin(body("userId", "task-status"));
    var child = begin(body("userId", "task-status", "parentTaskId", parent));
    post("/api/v1/tasks/" + parent + "/notes", body("userId", "task-status", "text", "Note one."))
        .andExpect(status().isCreated());
    post("/api/v1/tasks/" + parent + "/notes", body("userId", "task-status", "text", "Note two."))
        .andExpect(status().isCreated());

    mvc.perform(get("/api/v1/tasks/" + parent).param("userId", "task-status"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.taskId").value(parent))
        .andExpect(jsonPath("$.data.state").value("OPEN"))
        .andExpect(jsonPath("$.data.staged").value(2))
        .andExpect(jsonPath("$.data.children[0].taskId").value(child))
        .andExpect(jsonPath("$.data.children[0].state").value("OPEN"))
        .andExpect(jsonPath("$.data.outcome").doesNotExist());
    // Read-only: the notes are still there to settle.
    mvc.perform(get("/api/v1/tasks/" + parent).param("userId", "task-status"))
        .andExpect(jsonPath("$.data.staged").value(2));

    post("/api/v1/tasks/" + parent + "/end", body("userId", "task-status", "outcome", "failed"))
        .andExpect(status().isOk());
    mvc.perform(get("/api/v1/tasks/" + parent).param("userId", "task-status"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.state").value("SETTLED"))
        .andExpect(jsonPath("$.data.outcome").value("FAILED"))
        .andExpect(jsonPath("$.data.settlement").value("DISCARDED"))
        .andExpect(jsonPath("$.data.staged").value(2))
        .andExpect(jsonPath("$.data.children[0].state").value("SETTLED"))
        .andExpect(jsonPath("$.data.children[0].outcome").value("ABANDONED"));
    mvc.perform(get("/api/v1/tasks/" + child).param("userId", "task-status"))
        .andExpect(jsonPath("$.data.parentTaskId").value(parent));
  }

  @Test
  void anotherAgentsTaskStatusIsForbiddenAndAnUnknownOneIsNotFound() throws Exception {
    var task = begin(body("userId", "task-status-iso", "agentId", "planner"));
    mvc.perform(
            get("/api/v1/tasks/" + task)
                .param("userId", "task-status-iso")
                .param("agentId", "coder"))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/tasks/" + task)
                .param("userId", "task-status-iso")
                .param("agentId", "planner"))
        .andExpect(status().isOk());
    post(
            "/api/v1/tasks/" + task + "/end",
            body("userId", "task-status-iso", "agentId", "planner", "outcome", "failed"))
        .andExpect(status().isOk());
    mvc.perform(
            get("/api/v1/tasks/" + task)
                .param("userId", "task-status-iso")
                .param("agentId", "coder"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/tasks/task-missing").param("userId", "task-status-iso"))
        .andExpect(status().isNotFound());
  }

  @Test
  void anUnknownRouteVerbIsNotMapped() throws Exception {
    mvc.perform(get("/api/v1/tasks/x/status")).andExpect(status().is4xxClientError());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/v1/tasks/x/promote"))
        .andExpect(status().is4xxClientError());
  }
}
