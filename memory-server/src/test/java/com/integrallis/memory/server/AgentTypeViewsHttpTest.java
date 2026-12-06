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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.jayway.jsonpath.JsonPath;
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
 * The four agent types (#40) reached over REST: their fields written through the ordinary create
 * and update routes ({@code metadata}, restricted to each type's vocabulary), and their typed views
 * read under {@code /api/v1/views}, through access control.
 */
@SpringBootTest(
    properties = {
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv",
      "memory.server.isolation.agent-private=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AgentTypeViewsHttpTest {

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

  private String store(String body) throws Exception {
    var result =
        mvc.perform(post("/api/v1/memories").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
    return JsonPath.read(result.getResponse().getContentAsString(), "$.data.id");
  }

  private static String task(String user, String text, String metadata) {
    return "{\"userId\":\""
        + user
        + "\",\"memoryType\":\"task\",\"authority\":\"HUMAN\",\"text\":\""
        + text
        + "\",\"metadata\":"
        + metadata
        + "}";
  }

  @Test
  void readyIsTheFrontierAndMovesWhenABlockerIsDone() throws Exception {
    var a = store(task("tv-ana", "Write the migration.", "{\"taskId\":\"a\"}"));
    store(task("tv-ana", "Backfill.", "{\"taskId\":\"b\",\"blockedBy\":\"a\"}"));
    store(task("tv-ana", "Profile.", "{\"taskId\":\"c\",\"status\":\"in-progress\"}"));

    mvc.perform(get("/api/v1/views/tasks/ready").param("userId", "tv-ana"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].taskId").value("a"));
    mvc.perform(get("/api/v1/views/tasks").param("userId", "tv-ana"))
        .andExpect(jsonPath("$.data.tasks", hasSize(3)))
        .andExpect(jsonPath("$.data.tasks[1].openBlockers[0]").value("a"))
        .andExpect(jsonPath("$.data.problems", hasSize(0)));

    mvc.perform(
            put("/api/v1/memories/task/" + a)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"tv-ana\",\"memoryType\":\"task\",\"authority\":\"HUMAN\","
                        + "\"text\":\"Write the migration.\",\"metadata\":{\"status\":\"done\"}}"))
        .andExpect(status().isOk());

    mvc.perform(get("/api/v1/views/tasks/ready").param("userId", "tv-ana"))
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].taskId").value("b"));
  }

  @Test
  void aFieldOutsideTheTypesVocabularyIsA400NamingIt() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(task("tv-bo", "Ship.", "{\"taskId\":\"s\",\"authority\":\"VERIFIER\"}")))
        .andExpect(status().isBadRequest())
        .andExpect(content().string(containsString("authority")));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"tv-bo\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                        + "\"text\":\"Tea.\",\"metadata\":{\"taskId\":\"t\"}}"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/views/tasks").param("userId", "tv-bo"))
        .andExpect(jsonPath("$.data.tasks", hasSize(0)));
  }

  @Test
  void anAgentsPrivateTaskIsOnNoOtherAgentsBoard() throws Exception {
    store(
        "{\"userId\":\"tv-cy\",\"agentId\":\"helper\",\"memoryType\":\"task\","
            + "\"authority\":\"AGENT\",\"text\":\"Draft the changelog.\","
            + "\"metadata\":{\"taskId\":\"changelog\"}}");

    mvc.perform(get("/api/v1/views/tasks").param("userId", "tv-cy").param("agentId", "helper"))
        .andExpect(jsonPath("$.data.tasks", hasSize(1)));
    mvc.perform(get("/api/v1/views/tasks").param("userId", "tv-cy").param("agentId", "other"))
        .andExpect(jsonPath("$.data.tasks", hasSize(0)))
        .andExpect(content().string(not(containsString("changelog"))));
  }

  @Test
  void theSkillIndexListsLinesAndLoadsAProcedureOnlyOnRequest() throws Exception {
    store(
        "{\"userId\":\"tv-di\",\"memoryType\":\"skill\",\"authority\":\"HUMAN\","
            + "\"text\":\"Run spotlessApply.\","
            + "\"metadata\":{\"skill\":\"format\",\"trigger\":\"spotless fails\"}}");

    mvc.perform(get("/api/v1/views/skills").param("userId", "tv-di"))
        .andExpect(jsonPath("$.data.lines[0]").value("- format: spotless fails"))
        .andExpect(content().string(not(containsString("spotlessApply"))));
    mvc.perform(get("/api/v1/views/skills/format").param("userId", "tv-di"))
        .andExpect(jsonPath("$.data.procedure").value("Run spotlessApply."));
    mvc.perform(get("/api/v1/views/skills/missing").param("userId", "tv-di"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aDecisionsEvidenceSplitsByWhetherItIsStillBelieved() throws Exception {
    var lag =
        store(
            "{\"userId\":\"tv-ed\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                + "\"text\":\"The replica lags ten minutes.\"}");
    var decision =
        store(
            "{\"userId\":\"tv-ed\",\"memoryType\":\"decision\",\"authority\":\"HUMAN\","
                + "\"text\":\"Serve reports from the replica.\","
                + "\"metadata\":{\"rationale\":\"lag is fine\",\"derivedFrom\":\""
                + lag
                + "\"}}");
    mvc.perform(get("/api/v1/views/decisions/" + decision).param("userId", "tv-ed"))
        .andExpect(jsonPath("$.data.rationale").value("lag is fine"))
        .andExpect(jsonPath("$.data.evidence.believed[0]").value(lag));

    mvc.perform(
            put("/api/v1/memories/semantic/" + lag)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"tv-ed\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                        + "\"text\":\"The replica lags an hour.\"}"))
        .andExpect(status().isOk());

    mvc.perform(get("/api/v1/views/decisions/" + decision).param("userId", "tv-ed"))
        .andExpect(jsonPath("$.data.evidence.believed", hasSize(0)))
        .andExpect(jsonPath("$.data.evidence.noLongerBelieved[0]").value(lag));
  }

  @Test
  void anUncheckedIdentityStatementIsListedButNotValidated() throws Exception {
    store(
        "{\"userId\":\"tv-fa\",\"memoryType\":\"identity\",\"authority\":\"HUMAN\","
            + "\"text\":\"Fa works in Lisbon time.\",\"metadata\":{\"aspect\":\"timezone\"}}");

    mvc.perform(get("/api/v1/views/identity").param("userId", "tv-fa"))
        .andExpect(jsonPath("$.data.all[0].standing").value("UNVERIFIED"))
        .andExpect(jsonPath("$.data.validated", hasSize(0)));
    mvc.perform(get("/api/v1/views/identity/timezone").param("userId", "tv-fa"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aViewWithoutAUserIsA400() throws Exception {
    mvc.perform(get("/api/v1/views/tasks")).andExpect(status().isBadRequest());
  }
}
