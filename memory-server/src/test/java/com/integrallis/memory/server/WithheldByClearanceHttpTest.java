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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * Owner decision on #462 (2026-12-02): a record withheld from a recall because the caller is not
 * cleared for it is shown to nobody who asked. The response carries no hint of it: no count, no id,
 * no message. Operators get a count only: {@code recallWithheldByClearance} on {@code
 * /api/v1/config}, and one audit-journal line per recall that withheld something, carrying the
 * count and the caller's id and no record id or content.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WithheldByClearanceHttpTest {

  private static java.nio.file.Path journalFile;

  @DynamicPropertySource
  static void journal(DynamicPropertyRegistry registry) throws IOException {
    journalFile = Files.createTempFile("withheld-by-clearance", ".ndjson");
    Files.delete(journalFile);
    journalFile.toFile().deleteOnExit();
    registry.add("memory.server.audit.journal", journalFile::toString);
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

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private long withheldCount() throws Exception {
    var body =
        mvc.perform(get("/api/v1/config"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.recallWithheldByClearance").exists())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("recallWithheldByClearance").asLong();
  }

  @Test
  void anUnclearedAgentsRecallCarriesNoHintAndOperatorsGetACountAndAJournalLine() throws Exception {
    var stored =
        send(
                "/api/v1/memories",
                Map.of(
                    "userId", "wh-user",
                    "memoryType", "semantic",
                    "text", "Page the on-call at 415-555-0192.",
                    "authority", "HUMAN"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(stored).path("data").path("id").asText();
    var before = withheldCount();

    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", "wh-user",
                                "agentId", "wh-bot",
                                "query", "who is on call"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.length()").value(0))
            .andReturn()
            .getResponse();
    var answer = response.getContentAsString();
    assertThat(answer)
        .doesNotContain(id)
        .doesNotContain("415-555")
        .doesNotContainIgnoringCase("withheld")
        .doesNotContainIgnoringCase("clearance")
        .doesNotContain("CONFIDENTIAL");
    assertThat(response.getHeaderNames())
        .noneMatch(h -> h.toLowerCase(java.util.Locale.ROOT).contains("withheld"));

    assertThat(withheldCount()).isEqualTo(before + 1);

    // Review of #477: the journal line is for operators. No reader the API serves at the default
    // clearance sees it: not the agent through GET /journal, not the user through the audit route,
    // so the uncleared agent cannot learn its own count or probe whether CONFIDENTIAL records
    // matched. Operators read it in the audit-journal file.
    var asAgent =
        mvc.perform(get("/api/v1/journal").param("userId", "wh-user").param("agentId", "wh-bot"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(asAgent).doesNotContainIgnoringCase("withheld");
    var asUser =
        mvc.perform(
                get("/api/v1/audit/journal")
                    .param("tenantId", "default")
                    .param("subjectId", "wh-user")
                    .param("id", "(read)"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(asUser).doesNotContainIgnoringCase("withheld");

    var operatorView =
        Files.readAllLines(journalFile).stream()
            .filter(line -> line.contains("withheld-by-clearance"))
            .toList();
    assertThat(operatorView).hasSize(1);
    assertThat(operatorView.getFirst())
        .contains("wh-bot")
        .contains("count=1")
        .contains("level=CONFIDENTIAL")
        .doesNotContain(id)
        .doesNotContain("415-555")
        .doesNotContain("on-call");
  }

  @Test
  void theSubjectReadingTheirOwnRecordIsNotCounted() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "wh-self",
                "memoryType", "semantic",
                "text", "My number is 415-555-0177.",
                "authority", "HUMAN"))
        .andExpect(status().isCreated());
    var before = withheldCount();

    send("/api/v1/memories/search", Map.of("userId", "wh-self", "query", "my number"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(1));

    assertThat(withheldCount()).isEqualTo(before);
  }
}
