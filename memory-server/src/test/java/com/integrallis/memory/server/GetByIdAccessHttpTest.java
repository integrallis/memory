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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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

/**
 * #175: {@code GET|PUT|DELETE /api/v1/memories/{type}/{id}} act as the principal the request names
 * and read only that principal's segment. They used to look the id up in every segment the server
 * had seen and act as the record's own owner, so any caller that knew an id could read, supersede
 * or retire another tenant's private memory.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GetByIdAccessHttpTest {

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

  private static final String TENANT = "acl-t1";
  private static final String OTHER_TENANT = "acl-t2";
  private static final String OWNER = "acl-alice";
  private static final String STRANGER = "acl-bob";
  private static final String REPLACEMENT = "Alice's door code is 0000.";

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private String path;
  private String secret;

  /** An ordinary store over REST, so the server has seen the segment as it would in use. */
  private void storeOver(String user, String namespace, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", user,
                            "namespace", namespace,
                            "memoryType", "semantic",
                            "text", text,
                            "authority", "HUMAN"))))
        .andExpect(status().isCreated());
  }

  /** A PRIVATE record owned by the owner, in a segment the server has seen. */
  @BeforeEach
  void seed() throws Exception {
    var id = "acl-" + UUID.randomUUID();
    // Distinct per test: identical content in one segment is an exact duplicate, and the second
    // seed would then not be written under its own id.
    secret = "Alice's door code for " + id + " is 4471.";
    path = "/api/v1/memories/semantic/" + id;
    var record =
        MemoryRecord.create(
                id,
                MemoryScope.of(TENANT, OWNER),
                "semantic",
                secret,
                Map.of("authority", "HUMAN"),
                Instant.now())
            .withAccess(AccessPolicy.ownedBy(OWNER));
    memory.remember(Principal.user(OWNER, TENANT), record);
    // Every segment involved holds something, stored the ordinary way. The REST surface once
    // resolved an id by searching every segment it had seen, so these are what made the private
    // record reachable from the others.
    storeOver(OWNER, TENANT, "Alice likes tea, " + id + ".");
    storeOver(STRANGER, TENANT, "Bob likes coffee, " + id + ".");
    storeOver(OWNER, OTHER_TENANT, "Another Alice likes water, " + id + ".");
  }

  private String updateBody(String user, String namespace) throws Exception {
    var body = new HashMap<String, Object>();
    body.put("userId", user);
    body.put("namespace", namespace);
    body.put("memoryType", "semantic");
    body.put("text", REPLACEMENT);
    body.put("authority", "HUMAN");
    return json.writeValueAsString(body);
  }

  private void ownerStillReadsTheOriginal() throws Exception {
    mvc.perform(get(path).param("userId", OWNER).param("namespace", TENANT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(secret));
  }

  @Test
  void theOwnerReadsItsOwnPrivateRecord() throws Exception {
    ownerStillReadsTheOriginal();
  }

  @Test
  void anotherUserCannotReadIt() throws Exception {
    mvc.perform(get(path).param("userId", STRANGER).param("namespace", TENANT))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test
  void aRequestNamingNoUserIsRefused() throws Exception {
    mvc.perform(get(path).param("namespace", TENANT))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("userId is required"))
        .andExpect(jsonPath("$.data").doesNotExist());
    mvc.perform(get(path))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test
  void theSameUserIdInAnotherTenantCannotReadIt() throws Exception {
    mvc.perform(get(path).param("userId", OWNER).param("namespace", OTHER_TENANT))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.data").doesNotExist());
    // No namespace is the default tenant, which is not the record's either.
    mvc.perform(get(path).param("userId", OWNER)).andExpect(status().isNotFound());
  }

  @Test
  void anotherUserCannotSupersedeIt() throws Exception {
    mvc.perform(
            put(path).contentType(MediaType.APPLICATION_JSON).content(updateBody(STRANGER, TENANT)))
        .andExpect(status().isNotFound());
    mvc.perform(
            put(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(updateBody(OWNER, OTHER_TENANT)))
        .andExpect(status().isNotFound());
    ownerStillReadsTheOriginal();
  }

  @Test
  void anotherUserCannotRetireIt() throws Exception {
    mvc.perform(delete(path).param("userId", STRANGER).param("namespace", TENANT))
        .andExpect(status().isNotFound());
    mvc.perform(delete(path).param("userId", OWNER).param("namespace", OTHER_TENANT))
        .andExpect(status().isNotFound());
    mvc.perform(delete(path)).andExpect(status().isBadRequest());
    ownerStillReadsTheOriginal();
    mvc.perform(delete(path).param("userId", OWNER).param("namespace", TENANT))
        .andExpect(status().isOk());
  }

  @Test
  void theOwnerCanSupersedeIt() throws Exception {
    mvc.perform(
            put(path).contentType(MediaType.APPLICATION_JSON).content(updateBody(OWNER, TENANT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(REPLACEMENT));
  }
}
