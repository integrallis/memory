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

import com.integrallis.memory.api.inference.Embedder;
import java.io.IOException;
import java.nio.file.Files;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Review of #643: a dreaming proposal names the generation it was computed from, and that basis
 * counted every journal line, the refusals a probe of a hidden id writes included, and every
 * record, those the caller may not read included. Returned by {@code POST /dreaming/run} and {@code
 * GET /dreaming/proposals/{id}}, it told a caller a hidden id from an absent one (journalEntries 2
 * after probing a hidden id, 1 after an absent one). The caller-facing form leaves out the basis's
 * record and journal counts and its content hash; staleness keeps them internally. Probing an
 * absent id and then a hidden one leaves what a caller is shown of the next proposal identical.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DreamingBasisProbeHttpTest {

  @DynamicPropertySource
  static void journal(DynamicPropertyRegistry registry) throws IOException {
    var file = Files.createTempFile("dreaming-basis-probe", ".ndjson");
    Files.delete(file);
    file.toFile().deleteOnExit();
    registry.add("memory.server.audit.journal", file::toString);
  }

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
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

  private static final String USER = "basis-probe";
  private static final String AGENT = "probe-bot";

  private JsonNode data(org.springframework.test.web.servlet.RequestBuilder request)
      throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  /** What the agent is shown of a fresh proposal: the run's summary and the kept JSON line. */
  private ObjectNode dreamView() throws Exception {
    var run = data(post("/api/v1/dreaming/run").param("userId", USER).param("agentId", AGENT));
    var id = run.path("id").asString();
    var kept =
        data(get("/api/v1/dreaming/proposals/" + id).param("userId", USER).param("agentId", AGENT));
    var view = json.createObjectNode();
    var summary = ((ObjectNode) run.deepCopy());
    summary.remove(java.util.List.of("id", "proposedAt"));
    view.set("summary", summary);
    var line = (ObjectNode) json.readTree(kept.path("json").asString());
    line.remove(java.util.List.of("id", "proposedAt"));
    view.set("json", line);
    return view;
  }

  @Test
  void aHiddenIdProbeLeavesTheNextProposalAsAnAbsentOneDoes() throws Exception {
    var stored =
        data(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", USER,
                            "memoryType", "semantic",
                            "text", "Page the on-call at 415-555-0192.",
                            "authority", "HUMAN"))));
    var hidden = stored.path("id").asString();
    // The agent, at the default clearance, may not read the CONFIDENTIAL record.
    mvc.perform(
            get("/api/v1/memories/semantic/" + hidden)
                .param("userId", USER)
                .param("agentId", AGENT))
        .andExpect(status().isNotFound());

    var before = dreamView();
    mvc.perform(
            get("/api/v1/memories/semantic/mem-absent")
                .param("userId", USER)
                .param("agentId", AGENT))
        .andExpect(status().isNotFound());
    var afterAbsent = dreamView();
    mvc.perform(
            get("/api/v1/memories/semantic/" + hidden)
                .param("userId", USER)
                .param("agentId", AGENT))
        .andExpect(status().isNotFound());
    var afterHidden = dreamView();

    assertThat(afterAbsent).isEqualTo(before);
    assertThat(afterHidden).as("the proposal after probing a hidden id").isEqualTo(afterAbsent);
  }
}
