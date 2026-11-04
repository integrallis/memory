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

import static org.hamcrest.Matchers.containsString;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #244, option C (owner decision 2026-11-04). A request field the server does not apply is refused
 * or named, never dropped.
 *
 * <ul>
 *   <li>The destructive and admin routes (erasure, verify, forget, events) refuse an unknown field
 *       with a 400 naming it.
 *   <li>Search and store, which the reference harnesses call with fields of their own, keep
 *       accepting them, and name every unknown field and every bound-but-ignored one in a {@code
 *       Memory-Ignored-Fields} header and in the message.
 * </ul>
 */
@SpringBootTest(
    properties = {
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse",
      "memory.server.events.enabled=true",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnknownRequestFieldsHttpTest {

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

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  @Test
  void anErasureWithAFieldItDoesNotKnowIsRefused() throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"default","subjectId":"uf-a","requestId":"DSAR-1",\
                    "issuedBy":"dpo@acme","confirmSegment":"default/uf-a","dryRun":true,\
                    "dry_run":true}"""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("dry_run")));
  }

  @Test
  void aVerificationWithAFieldItDoesNotKnowIsRefused() throws Exception {
    send(
            "/api/v1/audit/verify",
            Map.of(
                "tenantId", "default",
                "subjectId", "uf-v",
                "memoryId", "mem-1",
                "by", "auditor",
                "at", "2026-11-04T00:00:00Z",
                "conferred", "CORROBORATED",
                "confered", "AUTHORITATIVE"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("confered")));
  }

  @Test
  void anEventWithAFieldItDoesNotKnowIsRefused() throws Exception {
    send(
            "/api/v1/events",
            Map.of(
                "userId", "uf-e",
                "source", "hr",
                "subject", "uf-e",
                "predicate", "employer",
                "reason", "SUPERSEDED",
                "authority", "HUMAN",
                "objectPattern", "Acme"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("objectPattern")));
  }

  @Test
  void aSearchNamesTheFieldsItIgnores() throws Exception {
    send(
            "/api/v1/memories/search",
            Map.of(
                "userId",
                "uf-s",
                "query",
                "tea",
                "mode",
                "TEXT",
                "textWeight",
                0.3,
                "enableReranking",
                true,
                "limitt",
                3))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Ignored-Fields", containsString("mode")))
        .andExpect(header().string("Memory-Ignored-Fields", containsString("textWeight")))
        .andExpect(header().string("Memory-Ignored-Fields", containsString("enableReranking")))
        .andExpect(header().string("Memory-Ignored-Fields", containsString("limitt")))
        .andExpect(jsonPath("$.message", containsString("mode")));
  }

  @Test
  void aStoreNamesTheFieldsItIgnoresAndStillStores() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "uf-t",
                "memoryType", "semantic",
                "text", "Uf likes tea.",
                "authority", "HUMAN",
                "tags", List.of("drinks")))
        .andExpect(status().isCreated())
        .andExpect(header().string("Memory-Ignored-Fields", containsString("tags")))
        .andExpect(jsonPath("$.message", containsString("tags")));
  }

  @Test
  void aSearchNamingOnlyFieldsItAppliesCarriesNoHeader() throws Exception {
    send("/api/v1/memories/search", Map.of("userId", "uf-s2", "query", "tea", "limit", 3))
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist("Memory-Ignored-Fields"));
  }
}
