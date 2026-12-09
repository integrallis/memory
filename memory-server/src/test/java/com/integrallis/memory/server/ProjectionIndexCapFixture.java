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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * The fixture both capped-index HTTP tests share (#135): {@code n} memories in one scope, each a
 * sentence of about 150 characters recorded a second after the one before, written through the
 * facade the server serves (the write is not what is tested; the projection and search are read
 * over HTTP). Each text embeds to its own random direction, so none is a near duplicate of another.
 */
final class ProjectionIndexCapFixture {

  static final String NO_FACTS = "memory.server.facts.enabled=false";
  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private ProjectionIndexCapFixture() {}

  static Embedder embedder() {
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        var random = new java.util.Random(text.hashCode());
        var vector = new float[64];
        for (var i = 0; i < vector.length; i++) {
          vector[i] = (float) random.nextGaussian();
        }
        return vector;
      }

      @Override
      public int dimension() {
        return 64;
      }
    };
  }

  static String text(int i) {
    return String.format(
        "Note %05d: the quarterly planning review for project %05d moved to the north meeting room,"
            + " and the follow-up owner is team %05d.",
        i, i * 7, i * 13);
  }

  /** Writes {@code n} memories for {@code user}; memory {@code i} is recorded at T0 + i seconds. */
  static void remember(Memory memory, String user, int n) {
    var scope = MemoryScope.of("default", user);
    var who = Principal.user(scope.scopeId(), scope.tenantId());
    for (var i = 0; i < n; i++) {
      memory.remember(
          who,
          MemoryRecord.create(
              "n-" + i,
              scope,
              MemoryType.SEMANTIC,
              text(i),
              Map.of("authority", "HUMAN"),
              T0.plusSeconds(i)));
    }
  }

  static String file(MockMvc mvc, String user, String path) throws Exception {
    return mvc.perform(get("/api/v1/projection/" + path).param("userId", user))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
  }

  static List<String> search(MockMvc mvc, ObjectMapper json, String user, String query)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("query", query);
    body.put("userId", user);
    body.put("limit", 3);
    body.put("touch", false);
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var ids = new ArrayList<String>();
    json.readTree(response).path("data").forEach(hit -> ids.add(hit.path("id").asString()));
    return ids;
  }

  static long lines(String text) {
    return text.chars().filter(c -> c == '\n').count();
  }

  static int bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
