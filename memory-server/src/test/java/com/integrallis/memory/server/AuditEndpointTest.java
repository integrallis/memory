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

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The audit surface, reachable over HTTP rather than only from Java.
 *
 * <p>{@code history}, {@code since} and {@code verify} all existed in the engine and nowhere else.
 * Each looked like a small follow-up on its own; together they were most of the audit story being
 * unreachable by anyone not writing Java against the facade.
 */
// The verifier credential (#504 review): SHA-256 of "test-verifier-secret", an AUTHORITATIVE
// verifier.
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.trust.authoritative=auditor",
      "memory.server.trust.credentials=dd8ef00728e3b455c7b18e84f518c5195af752963391c5e62d89cc6007712675:verifier:*:auditor"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditEndpointTest {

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

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private static MemoryRecord claim(String id, String value, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of(
            "subject", "jordan", "predicate", "city", "cardinality", "one", "authority", "HUMAN"),
        at);
  }

  @BeforeEach
  void seed() {
    var who = Principal.user("jordan", "acme");
    memory.remember(who, claim("v1", "jordan lives in berlin", MON));
    memory.remember(who, claim("v2", "jordan lives in lisbon", TUE));
  }

  @Test
  @DisplayName("history returns every version, superseded ones included")
  void historyReturnsEveryVersion() throws Exception {
    // The point of the endpoint: recall answers where jordan lives, this answers where we have
    // ever said jordan lives. A history filtered to what is currently true would be a view of the
    // present wearing the word history.
    mvc.perform(
            get("/api/v1/audit/history")
                .param("tenantId", "acme")
                .param("subjectId", "jordan")
                .param("subject", "jordan")
                .param("predicate", "city"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(greaterThanOrEqualTo(2))))
        .andExpect(jsonPath("$.data[0].validFrom").exists())
        .andExpect(jsonPath("$.data[0].recordedAt").exists());
  }

  @Test
  @DisplayName("since reports what moved, and rejects a malformed instant rather than guessing")
  void sinceReportsChangesAndValidatesItsInput() throws Exception {
    mvc.perform(
            get("/api/v1/audit/since")
                .param("tenantId", "acme")
                .param("subjectId", "jordan")
                .param("at", "2026-03-01T00:00:00Z"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(greaterThanOrEqualTo(2))));

    // "last tuesday" is not an instant. Guessing at it would answer a question nobody asked.
    mvc.perform(
            get("/api/v1/audit/since")
                .param("tenantId", "acme")
                .param("subjectId", "jordan")
                .param("at", "last tuesday"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("verify records who checked a memory and when")
  void verifyRecordsTheEvent() throws Exception {
    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"acme","subjectId":"jordan","memoryId":"v2","by":"payroll",\
                    "at":"2026-03-04T00:00:00Z","conferred":"AUTHORITATIVE"}"""))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.trust", is("AUTHORITATIVE")))
        .andExpect(jsonPath("$.data.verifications", hasSize(1)))
        // The verifier is the credential's principal, never the body's "by" (#474's class, #504
        // review): "payroll" in the body is ignored.
        .andExpect(jsonPath("$.data.verifications[0].by", is("auditor")));
  }

  @Test
  @DisplayName("a verification that predates the memory is refused as a client error")
  void verifyRejectsATimeTraveller() throws Exception {
    // The store's own consistency rule (not OKF's, #367), surfaced at the edge: nobody checked a
    // fact before the system had
    // it, and this is the ordinary clock-and-backfill mistake rather than a server fault.
    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"acme","subjectId":"jordan","memoryId":"v2","by":"payroll",\
                    "at":"2020-01-01T00:00:00Z","conferred":"AUTHORITATIVE"}"""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").exists());
  }

  @Test
  @DisplayName("verifying a memory that does not exist is a 404, not an invented record")
  void verifyingAnAbsentMemoryIsNotFound() throws Exception {
    mvc.perform(
            post("/api/v1/audit/verify")
                .header("X-Trust-Credential", "test-verifier-secret")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"acme","subjectId":"jordan","memoryId":"nope","by":"payroll",\
                    "at":"2026-03-04T00:00:00Z","conferred":"REPORTED"}"""))
        .andExpect(status().isNotFound());
  }
}
