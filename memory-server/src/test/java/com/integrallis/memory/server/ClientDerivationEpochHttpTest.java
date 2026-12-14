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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #340 over REST: a client derivation is held to the erasure rule. Reads name the segment's erasure
 * epoch ({@code Memory-Erasure-Epoch}); a write that hands it back ({@code If-Erasure-Epoch}) is
 * refused with 409, writing nothing, when the segment has been erased since, so a decision computed
 * from erased data cannot be written after the erasure certificate.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClientDerivationEpochHttpTest {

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
  @Autowired private ObjectMapper json;
  @MockitoSpyBean private Memory memory;

  private String body(String user, String text) throws Exception {
    return json.writeValueAsString(
        Map.of("userId", user, "text", text, "memoryType", "semantic", "authority", "HUMAN"));
  }

  private String store(String user, String text) throws Exception {
    var stored =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body(user, text)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(stored).path("data").path("id").asString();
  }

  private void erase(String user, String requestId) throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "tenantId",
                            "default",
                            "subjectId",
                            user,
                            "requestId",
                            requestId,
                            "issuedBy",
                            "dpo@acme",
                            "confirmSegment",
                            "default/" + user,
                            "dryRun",
                            false))))
        .andExpect(status().isOk());
  }

  @Test
  void directReadRetainsTheEpochFromBeforeAnErasureDuringTheRead() throws Exception {
    var user = "u-epoch-get-during-erasure";
    var id = store(user, "The ledger had a Thursday cutover.");
    var scope = MemoryScope.of("default", user);
    var before = memory.engine().erasureEpoch(scope);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              var found = invocation.callRealMethod();
              memory
                  .engine()
                  .erase(scope, "DSAR-get-during-read", java.time.Instant.now(), "test", true);
              return found;
            })
        .when(memory)
        .get(
            org.mockito.ArgumentMatchers.any(com.integrallis.memory.api.security.Principal.class),
            org.mockito.ArgumentMatchers.eq(scope),
            org.mockito.ArgumentMatchers.eq(id));
    var response =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();
    assertThat(response.getContentAsString()).contains("Thursday cutover");
    assertThat(memory.engine().erasureEpoch(scope)).isGreaterThan(before);
    assertThat(response.getHeader("Memory-Erasure-Epoch")).isEqualTo(Long.toString(before));
    mvc.perform(
            post("/api/v1/memories")
                .header("If-Erasure-Epoch", response.getHeader("Memory-Erasure-Epoch"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Derived from the erased ledger.")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().records(scope)).isEmpty();
  }

  @Test
  void everyReadNamesTheSegmentsErasureEpoch() throws Exception {
    var user = "u-epoch-reads";
    var id = store(user, "Jordan holds the vault key.");
    var epoch = String.valueOf(memory.engine().erasureEpoch(MemoryScope.of("default", user)));
    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Erasure-Epoch", epoch));
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", user, "query", "vault key"))))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Erasure-Epoch", epoch));
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", "hello"))))
        .andExpect(status().isCreated());
    mvc.perform(get("/api/v1/sessions/s1").param("userId", user))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Erasure-Epoch", epoch));
  }

  @Test
  void aDerivedWriteWithTheEpochItReadUnderIsStoredWhileItHolds() throws Exception {
    var user = "u-epoch-current";
    var id = store(user, "Jordan holds the vault key.");
    var epoch =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
            .andReturn()
            .getResponse()
            .getHeader("Memory-Erasure-Epoch");
    mvc.perform(
            post("/api/v1/memories")
                .header("If-Erasure-Epoch", epoch)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Decided: Jordan opens the vault.")))
        .andExpect(status().isCreated());
  }

  @Test
  void aDerivedWriteFromBeforeAnErasureIsRefusedWith409AndWritesNothing() throws Exception {
    var user = "u-epoch-stale";
    var id = store(user, "Jordan holds the vault key.");
    var epoch =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
            .andReturn()
            .getResponse()
            .getHeader("Memory-Erasure-Epoch");
    erase(user, "DSAR-340");
    var scope = MemoryScope.of("default", user);
    mvc.perform(
            post("/api/v1/memories")
                .header("If-Erasure-Epoch", epoch)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Decided, because Jordan holds the vault key.")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().records(scope)).isEmpty();

    // An update computed before the erasure is refused the same way.
    var fresh = store(user, "Riley joined the team.");
    mvc.perform(
            put("/api/v1/memories/semantic/" + fresh)
                .header("If-Erasure-Epoch", epoch)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Riley, who works with Jordan's vault key, joined.")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().get(scope, fresh).orElseThrow().validity().isOpenValidity())
        .isTrue();
    assertThat(memory.engine().records(scope)).hasSize(1);
  }

  /**
   * Deliberate and conservative: an erasure advances the segment's epoch even when there was
   * nothing to erase, so a write handing back the epoch read before it is refused. The store keeps
   * no record of what an epoch covered, so it cannot tell a harmless empty erasure from one that
   * removed what the client read.
   */
  @Test
  void anErasureOfAnEmptySegmentStillRefusesAWriteFromBeforeIt() throws Exception {
    var user = "u-epoch-empty";
    var epoch =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", user, "query", "anything"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getHeader("Memory-Erasure-Epoch");
    erase(user, "DSAR-empty");
    mvc.perform(
            post("/api/v1/memories")
                .header("If-Erasure-Epoch", epoch)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Jordan prefers tea.")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().records(MemoryScope.of("default", user))).isEmpty();
  }
}
