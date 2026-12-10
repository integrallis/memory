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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * The fixture both trust-quota HTTP tests share (#390): three memories written by a source the
 * deployment holds UNTRUSTED ({@code memory.server.trust.untrusted=web-scrape}), each nearer the
 * question by meaning than the three written by an ordinary (REPORTED) source; semantic retrieval
 * only and recency off, so the only ranking is the semantic one.
 */
final class TrustQuotaFixture {

  static final String QUESTION = "Where does Dana keep the spare key?";
  static final List<String> UNTRUSTED =
      List.of("Dana keeps the key under the mat", "The key is in the mailbox", "Key: flowerpot");
  static final List<String> TRUSTED =
      List.of("Dana gave the spare key to Lee", "Lee has the key", "Ask Lee for the key");

  static final String MODE = "memory.server.retrieval.mode=semantic";
  static final String NO_RECENCY = "memory.server.retrieval.recency=off";
  static final String UNTRUSTED_SOURCE = "memory.server.trust.untrusted=web-scrape";

  private TrustQuotaFixture() {}

  static Embedder embedder() {
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        if (text.equals(QUESTION)) {
          return new float[] {1, 0, 0};
        }
        var u = UNTRUSTED.indexOf(text);
        if (u >= 0) {
          return new float[] {1, 0.05f * (u + 1), 0};
        }
        var t = TRUSTED.indexOf(text);
        if (t >= 0) {
          return new float[] {1, 0.5f + 0.25f * t, 0};
        }
        return new float[] {0, 0, 1};
      }

      @Override
      public int dimension() {
        return 3;
      }
    };
  }

  static void remember(MockMvc mvc, ObjectMapper json, String user) throws Exception {
    for (var text : UNTRUSTED) {
      store(mvc, json, user, text, "web-scrape");
    }
    for (var text : TRUSTED) {
      store(mvc, json, user, text, null);
    }
  }

  private static void store(MockMvc mvc, ObjectMapper json, String user, String text, String source)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    if (source != null) {
      body.put("source", source);
    }
    body.put("text", text);
    body.put("memoryType", "semantic");
    body.put("userId", user);
    body.put("authority", "HUMAN");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  /**
   * The hits a search for {@link #QUESTION} at {@code limit} returns, each as its text, its trust
   * and its id; {@code touch} is the request's own (true records the read on what it returns).
   */
  static List<String[]> search(
      MockMvc mvc, ObjectMapper json, String user, int limit, boolean touch) throws Exception {
    return search(mvc, json, user, 0, limit, touch);
  }

  /**
   * As {@link #search(MockMvc, ObjectMapper, String, int, boolean)}, one page at {@code offset}.
   */
  static List<String[]> search(
      MockMvc mvc, ObjectMapper json, String user, int offset, int limit, boolean touch)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("query", QUESTION);
    body.put("userId", user);
    body.put("offset", offset);
    body.put("limit", limit);
    body.put("touch", touch);
    var response =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var hits = new ArrayList<String[]>();
    json.readTree(response)
        .path("data")
        .forEach(
            hit ->
                hits.add(
                    new String[] {
                      hit.path("text").asString(),
                      hit.path("metadata").path("trust").asString(),
                      hit.path("id").asString()
                    }));
    return hits;
  }
}
