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

import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/** Requests the #282 order tests share: a dated write, the current sections, a /config field. */
abstract class ConsolidationOrderHttpBase {
  @Autowired MockMvc mvc;

  static final String LATE = "2026-03-10T00:00:00Z";
  static final String EARLY = "2026-03-01T00:00:00Z";

  final ObjectMapper json = new ObjectMapper();

  String remember(String user, String text, String occurredAt) throws Exception {
    return remember(user, text, occurredAt, null);
  }

  /** As above, in a session when {@code sessionId} is given (the REST request's own field). */
  String remember(String user, String text, String occurredAt, String sessionId) throws Exception {
    var body =
        new java.util.LinkedHashMap<String, Object>(
            Map.of(
                "userId", user,
                "memoryType", "episodic",
                "authority", "HUMAN",
                "text", text,
                "occurredAt", occurredAt));
    if (sessionId != null) {
      body.put("sessionId", sessionId);
    }
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asText();
  }

  /** Each current section's derivedFrom, as the records route returns it. */
  java.util.List<String> sections(String user) throws Exception {
    var body =
        mvc.perform(get("/api/v1/records").param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new java.util.ArrayList<String>();
    for (var record : json.readTree(body).path("data")) {
      if (record.path("typeId").asText().equals("summary.section")
          || record.path("memoryType").asText().equals("summary.section")) {
        out.add(record.path("metadata").path("derivedFrom").asText());
      }
    }
    return out;
  }

  String config(String key) throws Exception {
    var body =
        mvc.perform(get("/api/v1/config"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path(key).asText();
  }
}
