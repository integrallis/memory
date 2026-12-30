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

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.context.budget-tokens=500",
      "memory.server.context.slices=classpath:context-slices.properties"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ContextPackingHttpTest.Fixture.class)
class ContextSlicesHttpTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @Test
  void surfaceUsesQueryIntentAndReportsTheExactPolicyAndSliceUsage() throws Exception {
    for (var type : new String[] {"semantic", "episodic"}) {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Authored.body(
                              Map.of(
                                  "userId",
                                  "slice-reader",
                                  "memoryType",
                                  type,
                                  "text",
                                  type.equals("semantic")
                                      ? "The office is in Phoenix."
                                      : "The office opened last Tuesday.")))))
          .andExpect(status().isCreated());
    }
    var config =
        json.readTree(
                mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString())
            .path("data");
    assertThat(config.path("contextSlices").asText()).isEqualTo("functional-v1");
    assertThat(config.path("contextSlice.GENERAL.facts").asText()).isEqualTo("1000");
    assertThat(config.path("contextSlice.GENERAL.history").asText()).isEqualTo("0");
    for (var query : new String[] {"Office information", "When did the office open?"}) {
      var data =
          json.readTree(
                  mvc.perform(
                          post("/api/v1/memories/context")
                              .contentType(MediaType.APPLICATION_JSON)
                              .content(
                                  json.writeValueAsString(
                                      Map.of(
                                          "userId", "slice-reader", "query", query, "limit", 10))))
                      .andExpect(status().isOk())
                      .andReturn()
                      .getResponse()
                      .getContentAsString())
              .path("data");
      boolean temporal = query.startsWith("When");
      assertThat(data.path("text").asText()).contains(temporal ? "last Tuesday" : "in Phoenix");
      assertThat(data.path("text").asText())
          .doesNotContain(temporal ? "in Phoenix" : "last Tuesday");
      assertThat(data.path("allocation").path("intent").asText())
          .isEqualTo(temporal ? "TEMPORAL" : "GENERAL");
      assertThat(data.path("allocation").path("fixedTokens").asInt()).isPositive();
      assertThat(data.path("included").size()).isEqualTo(1);
      assertThat(data.path("dropped").size()).isEqualTo(1);
    }
  }
}
