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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.facade.Memory;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * A type's {@code extractClaims} policy means the same on the session path as on the document path
 * (#72): it is read off the type of the text being atomised. A session turn is that text, kept
 * under {@link TurnExtractor#TYPE_ID} when it is not atomised, exactly as a stored document is kept
 * under its own type. With that type's policy off, neither path produces a claim-keyed record.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SessionClaimPathTest.Scripted.class)
class SessionClaimPathTypePolicyTest {

  /** The built-in registry with the turn type declining atomisation. */
  @TestConfiguration
  static class TurnsDeclineClaims {
    @Bean
    @Primary
    TypeRegistry turnsDeclineClaims() {
      return TypeRegistry.discover()
          .override(
              TurnExtractor.TYPE_ID,
              spec ->
                  new MemoryTypeSpec(
                      spec.typeId(),
                      spec.displayName(),
                      spec.ttl(),
                      spec.forgetting(),
                      spec.policy().withExtractClaims(false)));
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private long claimKeyed(String user) {
    return memory.engine().records(MemoryScope.of("default", user)).stream()
        .filter(r -> r.metadata().containsKey("predicate"))
        .count();
  }

  private long stored(String user) {
    return memory.engine().records(MemoryScope.of("default", user)).size();
  }

  @Test
  void aTypeThatDeclinesClaimsGetsNoneOnTheSessionPathOrTheDocumentPath() throws Exception {
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "session-ada",
                            "role",
                            "user",
                            "content",
                            SessionClaimPathTest.FIRST))))
        .andExpect(status().isCreated());
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", "session-ada"))
        .andExpect(status().isOk());

    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "document-ada",
                            "memoryType",
                            TurnExtractor.TYPE_ID,
                            "text",
                            SessionClaimPathTest.FIRST,
                            "authority",
                            "AGENT"))))
        .andExpect(status().isCreated());

    assertThat(stored("session-ada")).as("the turn was promoted").isEqualTo(1);
    assertThat(claimKeyed("session-ada")).as("session path, policy off").isZero();
    assertThat(stored("document-ada")).as("the document was stored whole").isEqualTo(1);
    assertThat(claimKeyed("document-ada")).as("document path, policy off").isZero();
  }
}
