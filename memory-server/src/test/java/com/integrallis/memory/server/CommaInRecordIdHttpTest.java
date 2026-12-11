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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #696: every record link key separates ids with ',', so {@code SecuredMemoryStore.shownTo} split
 * an id containing a comma into parts that named nothing stored, and kept them. An OKF concept
 * {@code facts/a,b.md} became the record {@code facts/a,b--<hex>}; a planner's private version of
 * it superseded the shared one, and the shared record showed the planner's private id under {@code
 * supersededBy} to an agent that may not read it. A record id may not contain ',' any more: the
 * import fails that concept, so no such id is minted and none is shown.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true",
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CommaInRecordIdHttpTest {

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
  void aConceptWhoseIdContainsACommaIsRefusedAndNoPrivateIdLeaksThroughALink() throws Exception {
    var user = "commaleak";
    var shared = importConcept(user, null, "The zqxv shared plan.");
    var planner = importConcept(user, "planner", "The zqxv planner's private plan.");

    var listed =
        mvc.perform(get("/api/v1/records").param("userId", user).param("agentId", "coder"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    // The leak itself: no id of the planner's private record reaches the coder.
    var privateId = recordIdOf(planner);
    if (!privateId.isEmpty()) {
      assertThat(listed)
          .as("the coder must not see the planner's private id")
          .doesNotContain(privateId);
    }
    // The rule: the concept whose record id would hold the link separator fails on its own, as
    // the library's import reports it; nothing is stored for either import.
    for (var report : new JsonNode[] {shared, planner}) {
      var item = itemOf(report);
      assertThat(item.path("outcome").asString()).as("%s", report).isEqualTo("FAILED");
      assertThat(item.path("detail").asString()).as("%s", report).contains("','");
      assertThat(item.path("recordId").asString()).as("no record is stored: %s", report).isEmpty();
    }
    assertThat(listed).as("nothing under the comma id is stored").doesNotContain("a,b--");
  }

  /** The id the import report names for the concept {@code facts/a,b}, or empty. */
  private static String recordIdOf(JsonNode report) {
    return itemOf(report).path("recordId").asString();
  }

  /** The import report's item for the concept {@code facts/a,b}. */
  private static JsonNode itemOf(JsonNode report) {
    for (var item : report.path("data").path("items")) {
      if (item.path("conceptId").asString().equals("facts/a,b")) {
        return item;
      }
    }
    throw new AssertionError("no report item for facts/a,b: " + report);
  }

  /** Imports {@code facts/a,b.md} with {@code text}; the import's response body. */
  private JsonNode importConcept(String user, String agentId, String text) throws Exception {
    var files = new TreeMap<String, String>();
    files.put(
        "index.md",
        "---\nokf_version: \"0.2\"\n---\n\n# Notes\n\n* [Plan](facts/a,b.md) - The plan.\n");
    files.put(
        "facts/a,b.md",
        "---\ntype: Policy\ntitle: Plan\ndescription: The plan.\n"
            + "generated: { by: human/riley, at: 2026-10-01T09:00:00Z }\n---\n\n# Plan\n\n"
            + text
            + "\n");
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    if (agentId != null) {
      body.put("agentId", agentId);
    }
    body.put("files", files);
    return JSON.readTree(
        mvc.perform(
                post("/api/v1/okf/import")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
            .andReturn()
            .getResponse()
            .getContentAsString());
  }
}
