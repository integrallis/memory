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
      "memory.server.context.budget-tokens=150",
      "memory.server.context.tiers.enabled=true",
      "memory.server.context.tiers.summaries=true",
      "memory.server.context.tiers.pointers=true",
      "memory.server.context.tiers.expand=true",
      "memory.server.context.tiers.max-windows=7",
      "memory.server.context.tiers.window-lifetime=PT42S"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ContextPackingHttpTest.Fixture.class)
class TieredContextHttpTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @Test
  void restIssuesPointerAndOnlyIssuedReadableIdsExpand() throws Exception {
    var body = "Travel guide ".repeat(1000);
    var added =
        json.readTree(
                mvc.perform(
                        post("/api/v1/memories")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                json.writeValueAsString(
                                    Authored.body(
                                        Map.of(
                                            "userId",
                                            "tier-reader",
                                            "memoryType",
                                            "semantic",
                                            "text",
                                            body)))))
                    .andExpect(status().isCreated())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data");
    var id = added.path("id").asText();
    var packed =
        json.readTree(
                mvc.perform(
                        post("/api/v1/memories/context/tiered")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                json.writeValueAsString(
                                    Map.of("userId", "tier-reader", "query", "Travel guide"))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data");
    var window = packed.path("windowId").asText();
    assertThat(window).isNotBlank();
    assertThat(packed.path("context").path("text").asText())
        .contains("[pointer]", window)
        .doesNotContain(body);
    for (var requested : new String[] {id, "unissued"}) {
      var response =
          mvc.perform(
              post("/api/v1/memories/context/expand")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "userId",
                              "tier-reader",
                              "windowId",
                              window,
                              "memoryId",
                              requested))));
      if (requested.equals(id))
        assertThat(
                json.readTree(
                        response
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .path("data")
                    .path("text")
                    .asText())
            .isEqualTo(body);
      else response.andExpect(status().isNotFound());
    }
    mvc.perform(
            post("/api/v1/memories/context/expand")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "other", "windowId", window, "memoryId", id))))
        .andExpect(status().isNotFound());
    var config =
        json.readTree(
                mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString())
            .path("data");
    assertThat(config.path("contextTiers").asText()).isEqualTo("v1");
    assertThat(config.path("contextTierEstimator").asText()).isEqualTo("ceil(UTF-16-code-units/4)");
    assertThat(config.path("contextTierBudgetScope").asText())
        .isEqualTo("initial-context-only; expansion-is-additional");
    assertThat(config.path("contextTierSummaries").asText()).isEqualTo("true");
    assertThat(config.path("contextTierPointers").asText()).isEqualTo("true");
    assertThat(config.path("contextWindowMaximum").asText()).isEqualTo("7");
    assertThat(config.path("contextWindowLifetime").asText()).isEqualTo("PT42S");
  }

  @Test
  void anAuthorizedStoredSummaryHasExplicitSourceAndProducerProvenance() throws Exception {
    var body = "Museum transport source ".repeat(1000);
    var summary =
        new com.integrallis.memory.api.packing.StoredContextSummary(
            "Museum transport summary",
            com.integrallis.memory.api.packing.StoredContextSummary.sourceHash(body),
            "fixture-model",
            "fixture-v1");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "userId",
                                "summary-reader",
                                "memoryType",
                                "semantic",
                                "text",
                                body,
                                "metadata",
                                summary.metadata())))))
        .andExpect(status().isCreated());
    var packed =
        json.readTree(
                mvc.perform(
                        post("/api/v1/memories/context/tiered")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                json.writeValueAsString(
                                    Map.of(
                                        "userId", "summary-reader", "query", "Museum transport"))))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("context");
    assertThat(packed.path("text").asText())
        .contains("derived summary", "fixture-model", "fixture-v1", "Museum transport summary")
        .doesNotContain(body);
  }

  @Test
  void malformedSummaryCannotAssertTrustOrAnUnrelatedSource() throws Exception {
    for (var metadata :
        java.util.List.of(
            Map.of("contextSummary.text", "incomplete"),
            Map.of(
                "contextSummary.text",
                "short",
                "contextSummary.sourceHash",
                "0".repeat(64),
                "contextSummary.model",
                "m",
                "contextSummary.promptVersion",
                "p"),
            Map.of("trust", "TRUSTED"),
            Map.of("authority", "SYSTEM"))) {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Authored.body(
                              Map.of(
                                  "userId",
                                  "summary-invalid",
                                  "memoryType",
                                  "semantic",
                                  "text",
                                  "source",
                                  "metadata",
                                  metadata)))))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void currentContextRefusesHistoricalOrUnknownFieldsAndMissingRequiredIds() throws Exception {
    for (var extra :
        java.util.List.of(
            Map.of("believedAt", "2020-01-01T00:00:00Z"),
            Map.of("requiredIds", java.util.List.of("unknown")))) {
      var body = new java.util.HashMap<String, Object>(extra);
      body.put("userId", "strict-context");
      body.put("query", "travel");
      mvc.perform(
              post("/api/v1/memories/context/tiered")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(body)))
          .andExpect(status().isBadRequest());
    }
  }
}
