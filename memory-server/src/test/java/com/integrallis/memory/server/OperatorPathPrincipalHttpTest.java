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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * The REST routes that reach working memory and curation (sessions, {@code /maintenance}) act as
 * the principal the request names, as every other write does (#157's shape, over HTTP): a
 * read-only attachment refuses them with 403 and leaves the store as it was. Before the fix each of
 * these called an operator path of {@code Memory} that takes no principal, so the attachment was
 * never consulted (#216).
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OperatorPathPrincipalHttpTest {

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

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY";
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private void attachReadOnly(String user) throws Exception {
    send("/api/v1/attachments", Map.of("userId", user, "scope", user, "mode", "READ_ONLY"))
        .andExpect(status().isOk());
  }

  private void turn(String user, String session, String content) throws Exception {
    send(
            "/api/v1/sessions/" + session + "/messages",
            Map.of("userId", user, "role", "user", "content", content))
        .andExpect(status().isCreated());
  }

  @Test
  void aReadOnlyAttachmentRefusesASessionAppend() throws Exception {
    attachReadOnly("ro-append");
    send(
            "/api/v1/sessions/s1/messages",
            Map.of("userId", "ro-append", "role", "user", "content", "Injected turn."))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error", containsString("read-only")));
    mvc.perform(get("/api/v1/sessions/s1").param("userId", "ro-append"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aReadOnlyAttachmentRefusesClearingASession() throws Exception {
    turn("ro-clear", "s1", "Kept turn.");
    attachReadOnly("ro-clear");
    mvc.perform(delete("/api/v1/sessions/s1").param("userId", "ro-clear"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/sessions/s1").param("userId", "ro-clear"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.messages[0].content", containsString("Kept turn.")));
  }

  @Test
  void aReadOnlyAttachmentRefusesCompactingASession() throws Exception {
    for (int i = 0; i < 6; i++) {
      turn("ro-compact", "s1", "Turn number " + i + " about the release.");
    }
    send("/api/v1/sessions/s1/promote?userId=ro-compact", Map.of()).andExpect(status().isOk());
    attachReadOnly("ro-compact");
    send("/api/v1/sessions/s1/compact?userId=ro-compact", Map.of())
        .andExpect(status().isForbidden());
  }

  @Test
  void aReadOnlyAttachmentRefusesMaintenanceThatWouldRetireMemories() throws Exception {
    // Two different texts the toy embedder places on the same axis: cosine 1.0, so maintenance's
    // deduplication at 0.95 would retire one of them.
    String first = null;
    String second = null;
    for (int i = 0; second == null; i++) {
      var text = "Release note " + i + ".";
      if (first == null) {
        first = text;
      } else if (Math.floorMod(text.hashCode(), 8) == Math.floorMod(first.hashCode(), 8)) {
        second = text;
      }
    }
    for (var text : new String[] {first, second}) {
      send(
              "/api/v1/memories",
              Map.of(
                  "userId",
                  "ro-maint",
                  "memoryType",
                  "semantic",
                  "text",
                  text,
                  "authority",
                  "AGENT"))
          .andExpect(status().isCreated());
    }
    attachReadOnly("ro-maint");

    send("/api/v1/memories/maintenance", Map.of("userId", "ro-maint", "deduplicate", "true"))
        .andExpect(status().isForbidden());

    var found =
        send("/api/v1/memories/search", Map.of("userId", "ro-maint", "query", first, "limit", 10))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(found).contains(first).contains(second);
  }
}
