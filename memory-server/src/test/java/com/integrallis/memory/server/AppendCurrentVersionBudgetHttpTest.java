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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.retrieval.append-current-version=true",
      "memory.server.context.budget-tokens=160"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(AppendCurrentVersionHttpTest.Toys.class)
class AppendCurrentVersionBudgetHttpTest {
  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  @Test
  void packedHttpContextExplicitlyNamesTheCorrectionThatDidNotFit() throws Exception {
    var old = remember("The release train departs on Tuesday.", "2000-01-01T00:00:00Z");
    var current =
        remember(
            "The release train departs on Thursday. " + "Additional route detail. ".repeat(100),
            "2020-01-01T00:00:00Z");
    var response =
        mvc.perform(
                post("/api/v1/memories/context")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                "bounded-current-version",
                                "query",
                                "When does the release train depart?",
                                "validAt",
                                "2010-01-01T00:00:00Z",
                                "limit",
                                1))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    JsonNode context = json.readTree(response).path("data");
    assertThat(context.path("text").asString())
        .contains(
            "Tuesday",
            "[historical; current version: " + current + "]",
            "[current version not included: " + current + "]")
        .doesNotContain("Thursday");
    assertThat(context.path("tokensUsed").asInt()).isPositive().isLessThanOrEqualTo(160);
    assertThat(context.path("included").toString()).contains(old).doesNotContain(current);
    assertThat(context.path("dropped").toString()).contains(current);
  }

  private String remember(String text, String validFrom) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                "bounded-current-version",
                                "memoryType",
                                "semantic",
                                "authority",
                                "HUMAN",
                                "text",
                                text,
                                "subject",
                                "release train",
                                "predicate",
                                "departs on",
                                "validFrom",
                                validFrom))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }
}
