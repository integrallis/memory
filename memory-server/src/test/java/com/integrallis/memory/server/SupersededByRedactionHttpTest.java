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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * #493 over HTTP: with agent memories private, a record another agent may read must not name, in
 * {@code supersededBy} or any other metadata naming a record, a record that agent may not read; nor
 * may the journal or the projection. The user's claim U is superseded by the planner's private P;
 * the coder, with no grant, reads U on every read route and must never see P's id. An unreadable
 * record is indistinguishable from a missing one (#469), and its id is part of that.
 */
@SpringBootTest(
    properties = {
      "memory.server.isolation.agent-private=true",
      "memory.server.audit.journal=build/superseded-by-redaction-test.ndjson"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupersededByRedactionHttpTest {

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

  private String body(MockHttpServletRequestBuilder request) throws Exception {
    return mvc.perform(request).andReturn().getResponse().getContentAsString();
  }

  private String remember(String user, String agent, String text) throws Exception {
    var request = new LinkedHashMap<String, Object>();
    request.put("userId", user);
    if (agent != null) {
      request.put("agentId", agent);
    }
    request.put("memoryType", "semantic");
    request.put("authority", agent == null ? "HUMAN" : "AGENT");
    request.put("text", text);
    request.put("subject", "release train");
    request.put("predicate", "departs on");
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(request)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(created).path("data").path("id").asString();
  }

  @Test
  void anotherAgentReadingTheUsersClaimNeverSeesThePrivateRecordThatSupersededIt()
      throws Exception {
    var user = "sb-dana";
    var u = remember(user, null, "The release train departs on Tuesday.");
    var p = remember(user, "planner", "The release train departs on Thursday.");

    // The user, and the planner that owns P, see the link.
    assertThat(body(get("/api/v1/memories/semantic/" + u).param("userId", user)))
        .as("the user reads U's link to P")
        .contains(p);

    var reads = new LinkedHashMap<String, String>();
    reads.put(
        "GET memory",
        body(
            get("/api/v1/memories/semantic/" + u).param("userId", user).param("agentId", "coder")));
    reads.put(
        "GET record",
        body(get("/api/v1/records/" + u).param("userId", user).param("agentId", "coder")));
    reads.put(
        "GET versions",
        body(
            get("/api/v1/records/" + u + "/versions")
                .param("userId", user)
                .param("agentId", "coder")));
    reads.put(
        "GET records",
        body(get("/api/v1/records").param("userId", user).param("agentId", "coder")));
    reads.put(
        "GET journal",
        body(get("/api/v1/journal").param("userId", user).param("agentId", "coder")));
    var files =
        json.readTree(
                body(get("/api/v1/projection").param("userId", user).param("agentId", "coder")))
            .path("data");
    for (var file : files) {
      var path = file.path("path").asString();
      reads.put(
          "projection " + path,
          body(get("/api/v1/projection/" + path).param("userId", user).param("agentId", "coder")));
    }

    assertThat(reads.get("GET memory")).as("the coder may read U").contains(u);
    assertThat(reads.get("GET journal")).as("the journal is kept and readable").contains(u);
    assertThat(reads.keySet())
        .as("the projection was read")
        .anyMatch(k -> k.startsWith("projection "));
    var leaks = new java.util.TreeSet<String>();
    reads.forEach(
        (route, text) -> {
          if (text.contains(p)) {
            leaks.add(route);
          }
        });
    assertThat(leaks).as("read routes naming the planner's private record %s", p).isEmpty();
  }

  /**
   * The reverse link: the user's current claim U2 supersedes the planner's private P1, so U2 names
   * P1 under {@code supersedes}. The coder reads U2 (search and GET) without P1's id, and an update
   * conditional on the hash it was shown still matches, though that hash is of the record as shown.
   */
  @Test
  void aCurrentRecordNamingAPrivateOneIsShownWithoutItAndItsShownHashStillMatches()
      throws Exception {
    var user = "sb-kim";
    var p1 = remember(user, "planner", "The release train departs on Friday.");
    var u2 = remember(user, null, "The release train departs on Monday.");
    assertThat(body(get("/api/v1/memories/semantic/" + u2).param("userId", user)))
        .as("the user reads U2's link to P1")
        .contains(p1);

    var search = new LinkedHashMap<String, Object>();
    search.put("userId", user);
    search.put("agentId", "coder");
    search.put("query", "When does the release train depart?");
    search.put("limit", 10);
    var found =
        body(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(search)));
    assertThat(found).contains(u2).doesNotContain(p1);
    var read =
        body(
            get("/api/v1/memories/semantic/" + u2).param("userId", user).param("agentId", "coder"));
    assertThat(read).contains(u2).doesNotContain(p1);

    var shown = json.readTree(read).path("data").path("contentHash").asString();
    mvc.perform(
            put("/api/v1/memories/semantic/" + u2)
                .header("If-Match", "\"" + shown + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", user,
                            "agentId", "coder",
                            "memoryType", "semantic",
                            "authority", "AGENT",
                            "text", "The release train departs on Monday at nine."))))
        .andExpect(status().isOk());
  }
}
