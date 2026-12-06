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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import java.util.UUID;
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
 * Secrets are redacted on write over REST (#463; owner decision: redact on write), with no setting:
 * the default is on. A memory created with a pasted key is stored, read, recalled and listed with a
 * typed placeholder in its place; a session turn likewise; {@code /api/v1/config} reports the
 * switch and how many secrets were redacted. {@code SecretRedactionOffHttpTest} switches it off.
 * The secrets are invented and assembled from pieces.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecretRedactionHttpTest {

  static final String AWS_KEY = "AKIA" + "QX4M2N7RT5Y3W8ZB";
  static final String OPENAI_KEY = "sk-" + "proj-" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7";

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

  static String create(MockMvc mvc, String user, String text) throws Exception {
    var body = Map.of("userId", user, "memoryType", "semantic", "text", text, "authority", "HUMAN");
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return new ObjectMapper().readTree(response).path("data").path("id").asString();
  }

  private long redacted() throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    var value = json.readTree(body).path("data").path("credentialsRedacted");
    return value.isMissingNode() ? 0 : Long.parseLong(value.asString());
  }

  @Test
  void aKeyInACreatedMemoryIsNeverReadBackAndConfigCountsIt() throws Exception {
    var user = "secrets-" + UUID.randomUUID();
    var before = redacted();
    var id = create(mvc, user, "The production API key is " + OPENAI_KEY + ", for the sandbox.");

    var read =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
            .andExpect(status().isOk())
            .andExpect(
                jsonPath("$.data.text")
                    .value("The production API key is [REDACTED:openai-key], for the sandbox."))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(read).doesNotContain(OPENAI_KEY);

    var recalled =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("userId", user, "query", "production API key", "limit", 5))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(recalled).contains("[REDACTED:openai-key]").doesNotContain(OPENAI_KEY);

    var records =
        mvc.perform(get("/api/v1/records").param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(records).doesNotContain(OPENAI_KEY);

    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.credentialRedaction").value("on"))
        .andExpect(jsonPath("$.data.credentialsRedacted").value(String.valueOf(before + 1)));
  }

  @Test
  void aKeyInASessionTurnIsNeverReadBack() throws Exception {
    var user = "secrets-" + UUID.randomUUID();
    mvc.perform(
            post("/api/v1/sessions/s-1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", "use " + AWS_KEY))))
        .andExpect(status().isCreated());

    var session =
        mvc.perform(get("/api/v1/sessions/s-1").param("userId", user))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(session).contains("use [REDACTED:aws-key]").doesNotContain(AWS_KEY);
  }

  @Test
  void ordinaryTextIsStoredAsWritten() throws Exception {
    var user = "secrets-" + UUID.randomUUID();
    var before = redacted();
    var text = "Deploy v2.3.1 from commit 4249cc77a1b2c3d4e5f60718293a4b5c6d7e8f90 on Friday.";
    var id = create(mvc, user, text);

    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(jsonPath("$.data.text").value(text));
    assertThat(redacted()).isEqualTo(before);
  }

  /**
   * Review of #591: a key in a structured field (subject, object, topics, entities) was served back
   * verbatim, the subject lowercased. Every caller-supplied string is redacted before it is stored,
   * so no read returns the key in any case.
   */
  @Test
  void aKeyInAStructuredFieldIsNeverReadBack() throws Exception {
    var user = "secrets-" + UUID.randomUUID();
    var body = new java.util.HashMap<String, Object>();
    body.put("userId", user);
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("text", "The CI pipeline signs in to the artifact bucket.");
    body.put("subject", AWS_KEY);
    body.put("predicate", "signs in with");
    body.put("object", "access key " + AWS_KEY);
    body.put("topics", java.util.List.of("ci", AWS_KEY));
    body.put("entities", java.util.List.of(AWS_KEY, "artifact bucket"));
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var id = json.readTree(created).path("data").path("id").asString();

    for (var response :
        java.util.List.of(
            created,
            mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(),
            mvc.perform(get("/api/v1/records").param("userId", user))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString())) {
      assertThat(response.toLowerCase(java.util.Locale.ROOT))
          .doesNotContain(AWS_KEY.toLowerCase(java.util.Locale.ROOT));
    }
  }
}
