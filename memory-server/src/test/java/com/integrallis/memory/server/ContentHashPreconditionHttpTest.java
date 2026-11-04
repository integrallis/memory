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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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

/**
 * #24 over HTTP: a memory's content hash is its ETag; an update or delete may name it in If-Match,
 * and a stale one is a 412 carrying the current hash, with nothing written.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ContentHashPreconditionHttpTest {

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

  private String store(String user, String text) throws Exception {
    var body = Map.of("userId", user, "memoryType", "semantic", "text", text, "authority", "AGENT");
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

  private String etagOf(String user, String id) throws Exception {
    return mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(header().exists("ETag"))
        .andReturn()
        .getResponse()
        .getHeader("ETag");
  }

  private String updateBody(String user, String text) throws Exception {
    return json.writeValueAsString(
        Map.of("userId", user, "memoryType", "semantic", "text", text, "authority", "HUMAN"));
  }

  @Test
  void aStaleIfMatchIs412WithTheCurrentHashAndChangesNothing() throws Exception {
    var id = store("cas-a", "Jordan prefers email.");
    var etag = etagOf("cas-a", id);

    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .header("If-Match", "\"not-the-hash\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(updateBody("cas-a", "Jordan prefers phone.")))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("ETag", etag))
        .andExpect(jsonPath("$.error", containsString("not at the expected content hash")));

    assertThat(etagOf("cas-a", id)).as("nothing was written").isEqualTo(etag);
  }

  @Test
  void aMatchingIfMatchUpdatesAndTheOldHashIsThenStale() throws Exception {
    var id = store("cas-b", "Jordan prefers email.");
    var etag = etagOf("cas-b", id);

    var replaced =
        mvc.perform(
                put("/api/v1/memories/semantic/" + id)
                    .header("If-Match", etag)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(updateBody("cas-b", "Jordan prefers phone.")))
            .andExpect(status().isOk())
            .andExpect(header().exists("ETag"))
            .andReturn()
            .getResponse();
    var winnerEtag = replaced.getHeader("ETag");

    // A second writer that read the same version is told about the winner, not allowed to overwrite
    // it.
    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .content(updateBody("cas-b", "Jordan prefers post.")))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("ETag", winnerEtag));
  }

  @Test
  void aStaleIfMatchOnDeleteIs412AndTheMemoryStaysCurrent() throws Exception {
    var id = store("cas-c", "Jordan prefers email.");
    var etag = etagOf("cas-c", id);

    mvc.perform(
            delete("/api/v1/memories/semantic/" + id)
                .param("userId", "cas-c")
                .header("If-Match", "\"stale\""))
        .andExpect(status().isPreconditionFailed());
    mvc.perform(
            delete("/api/v1/memories/semantic/" + id)
                .param("userId", "cas-c")
                .header("If-Match", etag))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success", is(true)));
  }
}
