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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
import tools.jackson.databind.ObjectMapper;

/** #85 over HTTP: no apply without a dry run, no ids outside it, a certificate naming both. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ForgetEndpointTest {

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

  private org.springframework.test.web.servlet.ResultActions send(
      String path, Map<String, Object> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private String store(String user, String type, String text) throws Exception {
    var body =
        send(
                "/api/v1/memories",
                Map.of("userId", user, "memoryType", type, "text", text, "authority", "AGENT"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  @Test
  void anApplyWithoutADryRunIsRefused() throws Exception {
    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId", "fg-a", "previewId", "nope", "ids", List.of("x"), "authority", "HUMAN"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("dry run")));
  }

  @Test
  void idsOutsideTheDryRunAreRefusedAndTheCertificateNamesSelectorAndAuthority() throws Exception {
    var episode = store("fg-b", "episodic", "Attended the launch.");
    var fact = store("fg-b", "semantic", "Jordan works at Acme.");
    var preview =
        json.readTree(
            send("/api/v1/memories/forget/preview", Map.of("userId", "fg-b", "type", "episodic"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ids", contains(episode)))
                .andReturn()
                .getResponse()
                .getContentAsString());
    var previewId = preview.path("data").path("previewId").asString();

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fg-b",
                "previewId",
                previewId,
                "ids",
                List.of(episode, fact),
                "authority",
                "HUMAN"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString(fact)));

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fg-b",
                "previewId",
                previewId,
                "ids",
                List.of(episode),
                "authority",
                "HUMAN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.selector", is("type=episodic")))
        .andExpect(jsonPath("$.data.authority", is("HUMAN")))
        .andExpect(jsonPath("$.data.forgotten", contains(episode)));
  }

  @Autowired private com.integrallis.memory.facade.Memory memory;

  private String previewOf(String user, String type) throws Exception {
    var body =
        send("/api/v1/memories/forget/preview", Map.of("userId", user, "type", type))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.state").isString())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("previewId").asString();
  }

  private boolean current(String user, String id) {
    return memory
        .engine()
        .get(com.integrallis.memory.api.model.MemoryScope.of("default", user), id)
        .orElseThrow()
        .validity()
        .isOpenValidity();
  }

  @Test
  void anApplyWithoutIdsRetiresTheWholePreviewAndNamesTheReason() throws Exception {
    var first = store("fg-c", "episodic", "Attended the launch.");
    var second = store("fg-c", "episodic", "Lunch with Kim.");
    var previewId = previewOf("fg-c", "episodic");

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId", "fg-c", "previewId", previewId, "authority", "HUMAN", "reason", "asked"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.reason", is("asked")))
        .andExpect(jsonPath("$.data.forgotten", containsInAnyOrder(first, second)));
    assertThat(current("fg-c", first)).as("retired, still stored").isFalse();
    assertThat(
            memory
                .engine()
                .get(com.integrallis.memory.api.model.MemoryScope.of("default", "fg-c"), first))
        .isPresent();
  }

  @Test
  void aStalePreviewIs409WithTheCurrentStateAndRetiresNothing() throws Exception {
    var episode = store("fg-d", "episodic", "Attended the launch.");
    var previewId = previewOf("fg-d", "episodic");
    store("fg-d", "episodic", "Dinner with Ana.");

    send(
            "/api/v1/memories/forget/apply",
            Map.of("userId", "fg-d", "previewId", previewId, "authority", "HUMAN"))
        .andExpect(status().isConflict())
        .andExpect(header().exists("ETag"))
        .andExpect(jsonPath("$.error", containsString("moved")));
    assertThat(current("fg-d", episode)).isTrue();
  }

  @Test
  void aReadOnlyAttachmentIs403() throws Exception {
    var episode = store("fg-e", "episodic", "Attended the launch.");
    var previewId = previewOf("fg-e", "episodic");
    send("/api/v1/attachments", Map.of("userId", "fg-e", "scope", "fg-e", "mode", "READ_ONLY"))
        .andExpect(status().isOk());

    send(
            "/api/v1/memories/forget/apply",
            Map.of("userId", "fg-e", "previewId", previewId, "authority", "HUMAN"))
        .andExpect(status().isForbidden());
    assertThat(current("fg-e", episode)).isTrue();
  }

  @Test
  void aWritePolicyRefusalIs403AndAMissingAuthorityIs400() throws Exception {
    var episode = store("fg-f", "episodic", "Attended the launch.");
    var previewId = previewOf("fg-f", "episodic");
    var before = memory.engine().writePolicies();
    memory
        .engine()
        .writePolicies(
            com.integrallis.memory.api.admission.WritePolicies.of(
                before.defaults(),
                Map.of(
                    com.integrallis.memory.api.model.MemoryScope.of("default", "fg-f").segmentKey(),
                    com.integrallis.memory.api.admission.WritePolicy.of("ALL", "HUMAN"))));
    try {
      send("/api/v1/memories/forget/apply", Map.of("userId", "fg-f", "previewId", previewId))
          .andExpect(status().isBadRequest());
      send(
              "/api/v1/memories/forget/apply",
              Map.of("userId", "fg-f", "previewId", previewId, "authority", "AGENT"))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error", containsString("AGENT")));
    } finally {
      memory.engine().writePolicies(before);
    }
    assertThat(current("fg-f", episode)).isTrue();
  }

  /**
   * #85, owner decision "all three": a selector by query over HTTP. The dry run lists what recall
   * answers for the query and stays mandatory; the certificate names the query; /config describes
   * the selector.
   */
  @Test
  void aQuerySelectorPreviewsWhatRecallAnswersAndTheApplyStillNeedsTheDryRun() throws Exception {
    var locker = store("fg-q", "semantic", "Gale's locker code is zqxv4471.");
    var tea = store("fg-q", "semantic", "Riley drinks oolong tea every morning.");

    send(
            "/api/v1/memories/forget/apply",
            Map.of("userId", "fg-q", "previewId", "none", "authority", "HUMAN"))
        .andExpect(status().isConflict());
    // The selector's definition: what POST /search answers for the same query and limit.
    var searched =
        json.readTree(
                send(
                        "/api/v1/memories/search",
                        Map.of(
                            "userId", "fg-q", "query", "locker code", "limit", 1, "touch", false))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path(0)
            .path("id")
            .asString();
    var preview =
        json.readTree(
            send(
                    "/api/v1/memories/forget/preview",
                    Map.of("userId", "fg-q", "query", "locker code", "limit", 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ids", contains(searched)))
                .andExpect(jsonPath("$.data.selector", is("query=\"locker code\" limit=1")))
                .andReturn()
                .getResponse()
                .getContentAsString());
    send(
            "/api/v1/memories/forget/preview",
            Map.of("userId", "fg-q", "type", "semantic", "limit", 1))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("limit is given with query")));

    send(
            "/api/v1/memories/forget/apply",
            Map.of(
                "userId",
                "fg-q",
                "previewId",
                preview.path("data").path("previewId").asString(),
                "authority",
                "HUMAN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.selector", is("query=\"locker code\" limit=1")))
        .andExpect(jsonPath("$.data.forgotten", contains(searched)));
    var other = searched.equals(locker) ? tea : locker;
    assertThat(current("fg-q", searched)).isFalse();
    assertThat(current("fg-q", other)).isTrue();

    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.forgetSelectors", containsString("query=recall")))
        .andExpect(jsonPath("$.data.forgetSelectors", containsString("dryRun=mandatory")));
  }
}
