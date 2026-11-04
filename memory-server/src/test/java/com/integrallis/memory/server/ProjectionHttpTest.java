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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.net.URI;
import java.util.LinkedHashMap;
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
 * #193: the projection over REST. {@code GET /api/v1/projection} lists the files of the caller's
 * projection (path, description, content type, whether the caller may write the scope) and {@code
 * GET /api/v1/projection/{path}} answers one file's text under its own content type. Both render
 * through {@code Memory.projection(who, scope)} as the principal the request names, reusing
 * memory-mcp's {@code MemoryResources}, so what one caller is shown is what the MCP resources show
 * it. A path that climbs out of the projection or is absolute is refused before anything renders.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProjectionHttpTest {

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

  private String remember(String user, String text) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", text);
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

  @Test
  void theListingNamesEveryFileWithItsContentTypeAndAWriteAppearsInIt() throws Exception {
    var id = remember("pj-jordan", "Jordan's standing desk is in room 4B.");

    mvc.perform(get("/api/v1/projection").param("userId", "pj-jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].path", hasItem("MEMORY.md")))
        .andExpect(jsonPath("$.data[*].path", hasItem("index.md")))
        .andExpect(jsonPath("$.data[*].path", hasItem(id + ".md")))
        .andExpect(jsonPath("$.data[0].contentType", containsString("text/markdown")))
        .andExpect(jsonPath("$.data[0].writable").value(true));

    mvc.perform(get("/api/v1/projection/MEMORY.md").param("userId", "pj-jordan"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", containsString("text/markdown")))
        .andExpect(content().string(containsString(id)));
    mvc.perform(get("/api/v1/projection/" + id + ".md").param("userId", "pj-jordan"))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Jordan's standing desk is in room 4B.")));
  }

  @Test
  void aFileTheProjectionDoesNotHaveIsNotFound() throws Exception {
    remember("pj-missing", "Something to render.");
    mvc.perform(get("/api/v1/projection/nope.md").param("userId", "pj-missing"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/projection/history/nope.md").param("userId", "pj-missing"))
        .andExpect(status().isNotFound());
  }

  @Test
  void aPathThatClimbsOutOrIsAbsoluteIsRefused() throws Exception {
    remember("pj-climb", "Something to render.");
    for (var raw :
        new String[] {
          "/api/v1/projection/../MEMORY.md",
          "/api/v1/projection/history/../../MEMORY.md",
          "/api/v1/projection/%2E%2E/MEMORY.md",
          "/api/v1/projection/..%2FMEMORY.md",
          "/api/v1/projection//etc/passwd",
          "/api/v1/projection/%2Fetc%2Fpasswd",
          "/api/v1/projection/..%5CMEMORY.md",
          "/api/v1/projection/C:%5Cwindows"
        }) {
      var response =
          mvc.perform(get(URI.create(raw + "?userId=pj-climb"))).andReturn().getResponse();
      assertThat(response.getStatus()).as(raw).isEqualTo(400);
      assertThat(response.getContentAsString()).as(raw).doesNotContain("Something to render");
    }
  }

  @Test
  void anotherUserOrTenantSeesNoneOfIt() throws Exception {
    var id = remember("pj-owner", "The owner's locker code is 2291.");

    mvc.perform(get("/api/v1/projection").param("userId", "pj-mallory"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].path", not(hasItem(id + ".md"))))
        .andExpect(content().string(not(containsString("2291"))));
    mvc.perform(get("/api/v1/projection/MEMORY.md").param("userId", "pj-mallory"))
        .andExpect(status().isOk())
        .andExpect(content().string(not(containsString(id))));
    mvc.perform(get("/api/v1/projection/" + id + ".md").param("userId", "pj-mallory"))
        .andExpect(status().isNotFound());
    mvc.perform(
            get("/api/v1/projection/" + id + ".md")
                .param("userId", "pj-owner")
                .param("namespace", "globex"))
        .andExpect(status().isNotFound());
  }

  @Test
  void namingNoUserIsABadRequest() throws Exception {
    mvc.perform(get("/api/v1/projection")).andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/projection/MEMORY.md")).andExpect(status().isBadRequest());
  }
}
