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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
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
 * Review of #609 over HTTP: an update ({@code PUT}) whose tier re-derivation fails leaves no
 * current section holding the text it replaced. The update reaches the tier through {@code
 * ConsolidationService.onRetired}, and the replacement through the governor (a {@code Contradicts}
 * naming the old version); both were contained by counting the failure only. The tier had already
 * dropped the old version from its index, so no later removal re-derived the section, and a user
 * who edited sensitive text out kept seeing it in the section.
 *
 * <p>The summariser fails only for a tier section, and only once the test turns it on.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UpdateUnderFailingTierHttpTest {

  /** Set to make the summariser fail every tier section it is asked for. */
  static volatile boolean failSections;

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              v[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return v;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> {
        if (failSections && instruction.startsWith("Summarize these passages")) {
          throw new IllegalStateException("summarizer unavailable");
        }
        return "SUMMARY<" + String.join(" | ", texts) + ">";
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired com.integrallis.memory.facade.Memory memory;

  private final ObjectMapper json = new ObjectMapper();

  @AfterEach
  void restore() {
    failSections = false;
  }

  private JsonNode data(org.springframework.test.web.servlet.RequestBuilder request)
      throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  private String remember(String user, String text) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                user,
                                "memoryType",
                                "semantic",
                                "authority",
                                "HUMAN",
                                "text",
                                text))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  /** The texts of the user's current {@code summary.section} records. */
  private List<String> sectionTexts(String user) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<String>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(
            r -> {
              if ("summary.section".equals(r.path("memoryType").asString())) {
                out.add(r.path("text").asString());
              }
            });
    return out;
  }

  @Test
  void anUpdateWhoseReDerivationFailsLeavesNoCurrentSectionHoldingTheOldText() throws Exception {
    var user = "tier-fail-update";
    var diagnosis = remember(user, "My diagnosis is condition X.");
    remember(user, "I bought a red bike for commuting.");
    assertThat(sectionTexts(user)).anyMatch(text -> text.contains("diagnosis"));

    failSections = true;
    var response =
        mvc.perform(
                put("/api/v1/memories/semantic/" + diagnosis)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", user,
                                "memoryType", "semantic",
                                "authority", "HUMAN",
                                "text", "I drink green tea."))))
            .andReturn()
            .getResponse();
    assertThat(response.getStatus()).as("update status").isEqualTo(200);

    assertThat(sectionTexts(user))
        .as("current sections after an update whose re-derivation failed")
        .noneMatch(text -> text.contains("diagnosis"));
  }

  private static com.integrallis.memory.api.model.MemoryRecord fact(
      String id, String user, String text, Map<String, String> extra, Instant at) {
    var metadata = new java.util.HashMap<String, String>(Map.of("authority", "HUMAN"));
    metadata.putAll(extra);
    return com.integrallis.memory.api.model.MemoryRecord.create(
        id,
        com.integrallis.memory.api.model.MemoryScope.of("acme", user),
        "semantic",
        text,
        metadata,
        at);
  }

  /**
   * A write that contradicts a condensed reading retires it through the tier's {@code Contradicts}
   * branch; with the re-derivation failing, no current section keeps the retired reading.
   */
  @Test
  void aContradictionWhoseReDerivationFailsLeavesNoCurrentSectionHoldingTheOldReading()
      throws Exception {
    var user = "tier-fail-contradiction";
    var who = com.integrallis.memory.api.security.Principal.user(user, "acme");
    var lives = Map.of("subject", user, "predicate", "lives_in");
    var start = Instant.now().minusSeconds(60);
    memory.remember(who, fact("berlin-" + user, user, "I live in Berlin.", lives, start));
    memory.remember(
        who, fact("bike-" + user, user, "I bought a red bike.", Map.of(), start.plusSeconds(1)));
    assertThat(engineSections(user)).anyMatch(text -> text.contains("Berlin"));

    failSections = true;
    var decision =
        memory.remember(
            who, fact("lisbon-" + user, user, "I live in Lisbon.", lives, start.plusSeconds(2)));
    assertThat(decision)
        .isInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Contradicts.class);

    assertThat(engineSections(user))
        .as("current sections after a contradiction whose re-derivation failed")
        .noneMatch(text -> text.contains("Berlin"));
  }

  /**
   * The texts of the current {@code summary.section} records of tenant acme's user, read direct.
   */
  private List<String> engineSections(String user) {
    return memory
        .engine()
        .records(com.integrallis.memory.api.model.MemoryScope.of("acme", user))
        .stream()
        .filter(r -> r.typeId().equals("summary.section"))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .map(com.integrallis.memory.api.model.MemoryRecord::content)
        .toList();
  }
}
