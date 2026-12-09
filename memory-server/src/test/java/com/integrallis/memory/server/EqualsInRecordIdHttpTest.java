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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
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
 * Review of #677 (#493's rule): a record id may contain '=' (an OKF concept file {@code
 * facts/a=b.md} is imported as {@code facts/a=b--<hex>}). A shared record that names such a private
 * record under {@code derivedFrom} is shown to an agent that may not read it without that id, as
 * every link to an unreadable record is: the id is checked whole, never split.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true",
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EqualsInRecordIdHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    com.integrallis.memory.api.inference.Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  @Autowired private MockMvc mvc;
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void aPrivateIdContainingEqualsIsNotShownToAnAgentThatMayNotReadIt() throws Exception {
    var user = "eqleak";
    var files = new TreeMap<String, String>();
    files.put(
        "index.md",
        "---\nokf_version: \"0.2\"\n---\n\n# Notes\n\n* [Plan](facts/a=b.md) - Secret plan.\n");
    files.put(
        "facts/a=b.md",
        "---\ntype: Policy\ntitle: Plan\ndescription: Secret plan.\n"
            + "generated: { by: human/riley, at: 2026-10-01T09:00:00Z }\n---\n\n# Plan\n\n"
            + "The zqxv secret plan.\n");
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("agentId", "planner");
    body.put("files", files);
    var report =
        JSON.readTree(
            mvc.perform(
                    post("/api/v1/okf/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(body)))
                .andReturn()
                .getResponse()
                .getContentAsString());
    String privateId = null;
    for (var item : report.path("data").path("items")) {
      if (!item.path("recordId").asString().isEmpty()) {
        privateId = item.path("recordId").asString();
      }
    }
    assertThat(privateId).as("the imported private record's id").contains("=");

    var create =
        Map.of(
            "userId", user,
            "memoryType", "decision",
            "authority", "HUMAN",
            "text", "The zqxv shared summary.",
            "metadata", Map.of("rationale", "zqxv", "derivedFrom", privateId));
    var created =
        JSON.readTree(
            mvc.perform(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(create)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
    var sharedId = created.path("data").path("id").asString();

    var asUser =
        mvc.perform(get("/api/v1/memories/decision/" + sharedId).param("userId", user))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(asUser).as("the user reads the link").contains(privateId);
    var asCoder =
        mvc.perform(
                get("/api/v1/memories/decision/" + sharedId)
                    .param("userId", user)
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(asCoder).as("the coder reads the decision").contains(sharedId);
    assertThat(asCoder)
        .as("the coder must not see the planner's private id")
        .doesNotContain(privateId);
  }
}
