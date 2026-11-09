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
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * #267, #309 over HTTP: with consolidation on, a memory removed by {@code DELETE} or by a scoped
 * forget leaves no current section, arc or global carrying it, under the default derived-source
 * policy ({@code off}). A segment erased through the erasure route leaves no summary of any
 * version, and the tier writes nothing afterwards that names an erased id. Trunks are out of scope
 * (E127): one test pins that a trunk keeps a deleted claim.
 *
 * <p>The summariser is verbatim, so a summary carries exactly what reached the tier.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2",
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RemovalReachesTierHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          vector[Math.floorMod(text.hashCode(), 64)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> String.join("\n", texts);
    }
  }

  private static final String FAR_FUTURE = "2100-01-01T00:00:00Z";
  private static final String LOCKER = "The locker code is 4471.";

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String remember(String user, Map<String, Object> fields) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.putAll(fields);
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private String remember(String user, String text) throws Exception {
    return remember(user, Map.of("text", text));
  }

  private void postOk(String path, Map<String, Object> body) throws Exception {
    mvc.perform(
            post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isOk());
  }

  private void consolidate(String user) throws Exception {
    postOk("/api/v1/memories/consolidate", Map.of("userId", user));
  }

  /** Six memories, condensed: three sections, an arc, a global; the first is the locker code. */
  private String condenseSix(String user) throws Exception {
    var locker = remember(user, LOCKER);
    remember(user, "The office is on the third floor.");
    remember(user, "The cafeteria opens at eight.");
    remember(user, "Parking is on level three.");
    remember(user, "The badge reader is by the lift.");
    remember(user, "Visitors sign in at reception.");
    consolidate(user);
    summaries(user, "summary.global", LOCKER, "never-stored");
    return locker;
  }

  /** The segment's records valid far in the future: every current one, none closed. */
  private org.springframework.test.web.servlet.ResultActions currentRecords(String user)
      throws Exception {
    return mvc.perform(get("/api/v1/records").param("userId", user).param("validAt", FAR_FUTURE))
        .andExpect(status().isOk());
  }

  /** Some current summary of {@code type} holds {@code holds}, and none carries {@code never}. */
  private void summaries(String user, String type, String holds, String never) throws Exception {
    var texts = "$.data[?(@.memoryType == '" + type + "')].text";
    currentRecords(user)
        .andExpect(jsonPath(texts, hasItem(containsString(holds))))
        .andExpect(jsonPath(texts, everyItem(not(containsString(never)))));
  }

  private void noCurrentSummaryCarries(String user, String text) throws Exception {
    summaries(user, "summary.section", "third floor", text);
    summaries(user, "summary.arc", "third floor", text);
    summaries(user, "summary.global", "third floor", text);
  }

  @Test
  void aDeletedMemoryLeavesNoCurrentSummaryCarryingIt() throws Exception {
    var user = "delete-owner";
    var locker = condenseSix(user);

    mvc.perform(delete("/api/v1/memories/semantic/" + locker).param("userId", user))
        .andExpect(status().isOk());
    consolidate(user);

    noCurrentSummaryCarries(user, "4471");
  }

  @Test
  void aForgottenMemoryLeavesNoCurrentSummaryCarryingIt() throws Exception {
    var user = "forget-owner";
    remember(
        user,
        Map.of(
            "text", LOCKER,
            "subject", "locker",
            "predicate", "code",
            "object", "4471"));
    remember(user, "The office is on the third floor.");
    remember(user, "The cafeteria opens at eight.");
    remember(user, "Parking is on level three.");
    remember(user, "The badge reader is by the lift.");
    remember(user, "Visitors sign in at reception.");
    consolidate(user);
    summaries(user, "summary.global", LOCKER, "never-stored");

    var preview =
        mvc.perform(
                post("/api/v1/memories/forget/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", user, "predicate", "code"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var previewId = json.readTree(preview).path("data").path("previewId").asString();
    postOk(
        "/api/v1/memories/forget/apply",
        Map.of("userId", user, "previewId", previewId, "authority", "HUMAN"));
    consolidate(user);

    noCurrentSummaryCarries(user, "4471");
  }

  /**
   * Known limitation, pinned so that it cannot change unnoticed: trunks are out of scope for this
   * fix (E127 part B, no option met the frozen rule). Under {@code off} a trunk keeps a deleted
   * claim, and a rebuild narrates it again as history. When trunks are handled, this test flips and
   * the docs that state the limitation ({@code docs/rest-api.md}, the CHANGELOG) change with it.
   */
  @Test
  void aDeletedClaimStaysInItsTrunkAndARebuildNarratesItAgain() throws Exception {
    var user = "trunk-owner";
    remember(
        user,
        Map.of(
            "text", "Igor of Kiev married Olga of Kiev.",
            "subject", "igor-of-kiev",
            "predicate", "spouse",
            "object", "Olga of Kiev"));
    var death =
        remember(
            user,
            Map.of(
                "text", "Olga of Kiev died in Rodez.",
                "subject", "olga-of-kiev",
                "predicate", "death-place",
                "object", "Rodez"));
    postOk("/api/v1/memories/trunks", Map.of("userId", user));
    var trunks = "$.data[?(@.memoryType == 'trunk')].text";
    currentRecords(user).andExpect(jsonPath(trunks, hasItem(containsString("Rodez"))));

    mvc.perform(delete("/api/v1/memories/semantic/" + death).param("userId", user))
        .andExpect(status().isOk());

    currentRecords(user).andExpect(jsonPath(trunks, hasItem(containsString("Rodez"))));
    postOk("/api/v1/memories/trunks", Map.of("userId", user));
    currentRecords(user).andExpect(jsonPath(trunks, hasItem(containsString("Rodez"))));
  }

  @Test
  void anErasedSegmentLeavesNoSummaryAndTheTierNamesNoErasedIdAfterwards() throws Exception {
    var user = "erase-owner";
    condenseSix(user);
    // One more source, pending in the tier when the erasure runs.
    remember(user, "The spare key is under the mat.");
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"default","subjectId":"%s","requestId":"DSAR-309",\
                    "issuedBy":"dpo@acme","confirmSegment":"default/%s","dryRun":false}"""
                        .formatted(user, user)))
        .andExpect(status().isOk());
    var all = records(user);
    assertThat(all).as("records after the erasure").isEmpty();

    remember(user, "Riley joined the team.");
    remember(user, "Riley sits by the door.");
    remember(user, "Riley likes jazz.");
    consolidate(user);

    var after = records(user);
    var summaries = new ArrayList<JsonNode>();
    after.forEach(
        record -> {
          if (record.path("memoryType").asString().startsWith("summary.")) {
            summaries.add(record);
          }
        });
    assertThat(summaries).extracting(r -> r.path("memoryType").asString()).contains("summary.arc");
    var ids = new java.util.HashSet<String>();
    after.forEach(record -> ids.add(record.path("id").asString()));
    for (var summary : summaries) {
      assertThat(summary.path("text").asString()).doesNotContain("locker", "spare key");
      var derivedFrom = summary.path("metadata").path("derivedFrom").asString();
      for (var named : derivedFrom.split(",")) {
        assertThat(ids).as(summary.path("id").asString() + " names " + named).contains(named);
      }
    }
  }

  /** Every record of the segment, every version. */
  private List<JsonNode> records(String user) throws Exception {
    var response =
        mvc.perform(get("/api/v1/records").param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new ArrayList<JsonNode>();
    json.readTree(response).path("data").forEach(out::add);
    return out;
  }
}
