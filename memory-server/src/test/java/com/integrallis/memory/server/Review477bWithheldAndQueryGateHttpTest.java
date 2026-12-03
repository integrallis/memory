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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * Review of PR #477 at c1c95c96: the withheld-by-clearance journal line and QueryParametersGate.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class Review477bWithheldAndQueryGateHttpTest {

  @DynamicPropertySource
  static void journal(DynamicPropertyRegistry registry) throws IOException {
    var file = Files.createTempFile("review477b", ".ndjson");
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
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  /**
   * Owner decision: the uncleared caller gets no hint that anything was withheld. But the
   * ACCESS_DENIED read line names no stored memory, so Memory.journal shows it to every principal
   * acting for the segment, the uncleared agent included (agent memories not private, the default).
   */
  @Test
  void theUnclearedAgentCannotReadItsOwnWithheldCountFromTheJournal() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "wj-user",
                            "memoryType", "semantic",
                            "text", "Page the on-call at 415-555-0192.",
                            "authority", "HUMAN"))))
        .andExpect(status().isCreated());
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "wj-user", "agentId", "wj-bot", "query", "on call"))))
        .andExpect(status().isOk());
    var asAgent =
        mvc.perform(get("/api/v1/journal").param("userId", "wj-user").param("agentId", "wj-bot"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(asAgent)
        .as("the journal as the uncleared agent reads it")
        .doesNotContain("withheld");
  }

  private void notRefusedForParameters(MockHttpServletRequestBuilder request) throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    assertThat(body).as(request.toString()).doesNotContain("unknown query parameters");
  }

  /** Every query the CLI's RemoteBackend sends (principalQuery: userId, namespace, agentId). */
  @Test
  void theCliRemoteQueriesAreAccepted() throws Exception {
    String[] p = {"userId", "wq", "namespace", "default", "agentId", "bot"};
    for (var path :
        new String[] {
          "/api/v1/records/mem-x",
          "/api/v1/records/mem-x/versions",
          "/api/v1/records",
          "/api/v1/journal",
          "/api/v1/okf/export",
          "/api/v1/tasks/t-x"
        }) {
      var r = get(path);
      for (var i = 0; i < p.length; i += 2) r = r.param(p[i], p[i + 1]);
      notRefusedForParameters(r);
    }
    notRefusedForParameters(
        get("/api/v1/records").param("userId", "wq").param("since", "2026-01-01T00:00:00Z"));
    notRefusedForParameters(
        delete("/api/v1/memories/semantic/mem-x")
            .param("userId", "wq")
            .param("namespace", "default")
            .param("agentId", "bot"));
    notRefusedForParameters(
        get("/api/v1/config").param("namespace", "default").param("userId", "wq"));
    notRefusedForParameters(
        get("/api/v1/admin/erasure/r-x")
            .header("X-Erasure-Credential", "correct-horse")
            .param("tenantId", "default")
            .param("subjectId", "wq"));
    notRefusedForParameters(
        get("/api/v1/sessions/s-x").param("userId", "wq").param("namespace", "default"));
  }
}
