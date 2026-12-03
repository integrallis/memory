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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.MemoryStore;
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

/**
 * Review of #475 (round c), with agent memories private: no write route tells an agent that another
 * agent's private memory exists. A stale If-Match PUT on a chain that ends in another agent's
 * private record names neither its id nor its hash; a PUT or DELETE of another agent's private id
 * answers exactly as for an id that does not exist.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PrivateRecordOracleHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  @Autowired private Embedder embedder;

  private String store(String user, String agent, String text) throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        JSON.writeValueAsString(
                            Map.of(
                                "userId",
                                user,
                                "agentId",
                                agent,
                                "memoryType",
                                "semantic",
                                "text",
                                text,
                                "authority",
                                "AGENT"))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JSON.readTree(body).path("data").path("id").asString();
  }

  private org.springframework.test.web.servlet.ResultActions putAs(
      String user, String agent, String id, String ifMatch) throws Exception {
    var request =
        put("/api/v1/memories/semantic/" + id)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                JSON.writeValueAsString(
                    Map.of(
                        "userId",
                        user,
                        "agentId",
                        agent,
                        "memoryType",
                        "semantic",
                        "text",
                        "Coder rewrites it.",
                        "authority",
                        "AGENT")));
    return mvc.perform(ifMatch == null ? request : request.header("If-Match", ifMatch));
  }

  @Test
  void aStalePutNeverNamesTheHeadOfAChainThatEndsInAnotherAgentsPrivateRecord() throws Exception {
    var c0 = store("oracle-a", "coder", "Coder's draft of the release date.");
    // The user (not an agent) replaces the coder's draft with a reading private to the planner.
    var scope = MemoryScope.of("default", "oracle-a");
    var secret =
        MemoryRecord.create(
            "secret-head",
            scope.withAgent("planner"),
            "semantic",
            "Planner: the release is on Friday.",
            Map.of("authority", "HUMAN"),
            Instant.now());
    memory
        .engine()
        .supersede(
            scope.withAgent("coder"),
            c0,
            null,
            secret,
            embedder.embed(secret.content()),
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            Instant.now(),
            "oracle-a",
            MemoryStore.CandidateAccess.system("test: the user's own replacement"));
    var planner = memory.engine().get(scope, "secret-head").orElseThrow();

    var response = putAs("oracle-a", "coder", c0, "\"beef\"").andReturn().getResponse();
    var retract =
        mvc.perform(
                delete("/api/v1/memories/semantic/" + c0)
                    .param("userId", "oracle-a")
                    .param("agentId", "coder")
                    .header("If-Match", "\"beef\""))
            .andReturn()
            .getResponse();

    for (var answer : java.util.List.of(response, retract)) {
      assertThat(answer.getStatus()).isIn(409, 412);
      assertThat(String.valueOf(answer.getHeader("ETag"))).doesNotContain(planner.contentHash());
      assertThat(answer.getContentAsString())
          .doesNotContain("secret-head")
          .doesNotContain(planner.contentHash());
    }
  }

  /**
   * Owner decision on the #469 review, superseding #83's 403: a GET of a memory the caller may not
   * read answers exactly as for an id that does not exist.
   */
  @Test
  void aGetOfAnotherAgentsPrivateIdAnswersAsAMissingId() throws Exception {
    var planners = store("oracle-c", "planner", "Planner: the launch code is zqxv.");
    var toPrivate =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                        "/api/v1/memories/semantic/" + planners)
                    .param("userId", "oracle-c")
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse();
    var toMissing =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                        "/api/v1/memories/semantic/mem-no-such-id")
                    .param("userId", "oracle-c")
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse();
    assertThat(toPrivate.getStatus()).isEqualTo(404).isEqualTo(toMissing.getStatus());
    assertThat(shape(toPrivate.getContentAsString().replace(planners, "ID")))
        .isEqualTo(shape(toMissing.getContentAsString().replace("mem-no-such-id", "ID")));
    assertThat(toPrivate.getContentAsString()).doesNotContain("zqxv");
  }

  /** No refusal line the refused agent can read names another agent's memory. */
  @Test
  void theRefusedAgentsJournalNamesNoneOfAnotherAgentsMemories() throws Exception {
    var planners = store("oracle-d", "planner", "Planner: the safe is behind the painting.");
    putAs("oracle-d", "coder", planners, null);
    mvc.perform(
        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/memories/semantic/" + planners)
            .param("userId", "oracle-d")
            .param("agentId", "coder"));

    var coderLog =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                        "/api/v1/journal")
                    .param("userId", "oracle-d")
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(coderLog).doesNotContain(planners).doesNotContain("ACCESS_DENIED");
  }

  @Test
  void aPutOrDeleteOfAnotherAgentsPrivateIdAnswersAsAMissingId() throws Exception {
    var planners = store("oracle-b", "planner", "Planner: the budget is 40k.");

    var toPrivate = putAs("oracle-b", "coder", planners, null).andReturn().getResponse();
    var toMissing = putAs("oracle-b", "coder", "mem-no-such-id", null).andReturn().getResponse();
    assertThat(toPrivate.getStatus()).isEqualTo(404).isEqualTo(toMissing.getStatus());
    assertThat(shape(toPrivate.getContentAsString().replace(planners, "ID")))
        .isEqualTo(shape(toMissing.getContentAsString().replace("mem-no-such-id", "ID")));

    var deletePrivate =
        mvc.perform(
                delete("/api/v1/memories/semantic/" + planners)
                    .param("userId", "oracle-b")
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse();
    var deleteMissing =
        mvc.perform(
                delete("/api/v1/memories/semantic/mem-no-such-id")
                    .param("userId", "oracle-b")
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse();
    assertThat(deletePrivate.getStatus()).isEqualTo(404).isEqualTo(deleteMissing.getStatus());
    assertThat(
            memory
                .engine()
                .get(MemoryScope.of("default", "oracle-b"), planners)
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
  }

  /** A body with its timestamp normalised: two answers are never the same instant. */
  private static String shape(String body) {
    return body.replaceAll("\"timestamp\":\"[^\"]*\"", "\"timestamp\":\"T\"");
  }
}
