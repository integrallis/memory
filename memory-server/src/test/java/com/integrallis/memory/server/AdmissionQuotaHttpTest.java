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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import tools.jackson.databind.ObjectMapper;

/**
 * The per-writer admission quota (#56) through the server: {@code
 * memory.server.admission.quota.max-per-writer} bounds how many records one asserted segment owner
 * admits into one segment; the write past the bound is a 429, nothing is stored, the refusal is a
 * REFUSED journal line, and {@code /api/v1/config} names the quota. {@code SupersessionToggleTest}
 * asserts the default, {@code admissionQuota=none}.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.quota.max-per-writer=2",
      "memory.server.audit.journal=" + AdmissionQuotaHttpTest.JOURNAL
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionQuotaHttpTest {

  static final String JOURNAL = "build/admission-quota-test.ndjson";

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
  private final ObjectMapper json = new ObjectMapper();

  private String store(String user, String authority, String text, ResultMatcher expected)
      throws Exception {
    return storeAs(user, null, authority, text, expected);
  }

  private String storeAs(
      String user, String agent, String authority, String text, ResultMatcher expected)
      throws Exception {
    var body = new java.util.HashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", authority);
    if (agent != null) {
      body.put("agentId", agent);
    }
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(expected)
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  @Test
  void theWritePastTheQuotaIsA429AndAJournalledRefusal() throws Exception {
    var user = "quota-" + UUID.randomUUID();
    store(user, "AGENT", "Jordan prefers email.", status().isCreated());
    store(user, "AGENT", "Jordan moved to Lisbon.", status().isCreated());

    store(user, "AGENT", "Jordan works at Acme.", status().isTooManyRequests());

    // Per writer, not per role: the same caller naming another authority is still that writer.
    store(user, "HUMAN", "Jordan works at Acme.", status().isTooManyRequests());
    // An agent in the same segment shares its user's count until agent identity is
    // credential-bound (#458 S1): rotating agentId gains nothing.
    storeAs(user, "planner", "AGENT", "Jordan works at Acme.", status().isTooManyRequests());

    var refusals =
        Files.readAllLines(Path.of(JOURNAL)).stream()
            .filter(line -> line.contains(user))
            .map(AdmissionJournal.Entry::parse)
            .filter(entry -> entry.outcome() == AdmissionJournal.Outcome.REFUSED)
            .toList();
    assertThat(refusals).hasSize(3);
    assertThat(refusals.getFirst().detail()).startsWith("quota exceeded");
  }

  @Test
  void anUpdatePastTheQuotaIsA429AndTheOldVersionStaysCurrent() throws Exception {
    var user = "quota-" + UUID.randomUUID();
    var first = store(user, "AGENT", "Jordan's desk is on floor three.", status().isCreated());
    store(user, "AGENT", "Jordan prefers tea.", status().isCreated());

    mvc.perform(
            put("/api/v1/memories/semantic/" + first)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", user,
                            "memoryType", "semantic",
                            "text", "Jordan's desk moved to floor five.",
                            "authority", "AGENT"))))
        .andExpect(status().isTooManyRequests());

    mvc.perform(get("/api/v1/memories/semantic/" + first).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value("Jordan's desk is on floor three."))
        .andExpect(jsonPath("$.data.metadata.supersededBy").doesNotExist())
        .andExpect(jsonPath("$.data.validTo").doesNotExist());
  }

  @Test
  void aNoOpUpdatePastTheQuotaIsNotRefused() throws Exception {
    var user = "quota-" + UUID.randomUUID();
    var first = store(user, "AGENT", "Jordan's desk is on floor three.", status().isCreated());
    store(user, "AGENT", "Jordan prefers tea.", status().isCreated());

    // The same text: nothing changes, so nothing is refused (#475 review R3).
    mvc.perform(
            put("/api/v1/memories/semantic/" + first)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", user,
                            "memoryType", "semantic",
                            "text", "Jordan's desk is on floor three.",
                            "authority", "AGENT"))))
        .andExpect(status().isOk());
  }

  @Test
  void anExactDuplicateDoesNotCountAgainstTheQuota() throws Exception {
    var user = "quota-" + UUID.randomUUID();
    store(user, "AGENT", "Jordan prefers email.", status().isCreated());
    store(user, "AGENT", "Jordan prefers email.", status().isCreated());
    store(user, "AGENT", "Jordan moved to Lisbon.", status().isCreated());
    store(user, "AGENT", "Jordan works at Acme.", status().isTooManyRequests());
  }

  @Test
  void aPromotionPastTheQuotaKeepsTheRefusedMemoriesStagedAndSaysSo() throws Exception {
    var user = "quota-" + UUID.randomUUID();
    for (var turn : java.util.List.of("I moved to Oslo.", "I work at Acme.", "I play chess.")) {
      mvc.perform(
              post("/api/v1/sessions/s1/messages")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of("userId", user, "role", "user", "content", turn))))
          .andExpect(status().isCreated());
    }

    // Two admitted, one held: 200, and the message names what was kept staged.
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.message", containsString("1 kept staged")))
        .andExpect(jsonPath("$.message", containsString("quota exceeded")));
    // Nothing admissible now: 429, and the memory is still staged for a later promotion.
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.error", containsString("1 kept staged")));
  }

  @Test
  void theQuotaIsReportedOnConfig() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.admissionQuota", containsString("max=2")));
  }
}
