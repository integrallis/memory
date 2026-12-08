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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ChatModel;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * One claim path (#72, owner decision 2026-12-08): session promotion runs the document path's
 * {@code FactExtractor}, so a promoted session fact carries the same claim key (subject, predicate)
 * and meets the same admission and contradiction handling as a fact extracted from a stored
 * document.
 *
 * <p>Through the server, with the real local extractor parsing a scripted model's answer, the real
 * predicate resolver and the real store: only the model's text is scripted.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SessionClaimPathTest {

  static final String FIRST = "Ada works at Initech.";
  static final String SECOND = "Ada left Initech and works at Globex now.";

  @TestConfiguration
  static class Scripted {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };
    }

    /** A chat model that states Ada's employer as the text it is given says it. */
    @Bean
    @Primary
    LocalModels scriptedLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured) {
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              if (user.contains("Globex")) {
                return "Ada | employer | one | Globex | Ada works at Globex.";
              }
              if (user.contains("Initech")) {
                return "Ada | employer | one | Initech | Ada works at Initech.";
              }
              return "";
            }
          };
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  /** One claim-keyed record as admission left it: its value and whether it holds now. */
  record Claim(String subject, String predicate, String object, boolean holds) {}

  private List<Claim> claims(String user) {
    var now = Instant.now();
    return memory.engine().records(MemoryScope.of("default", user)).stream()
        .filter(r -> r.metadata().containsKey("predicate"))
        .map(
            (MemoryRecord r) ->
                new Claim(
                    r.metadata().get("subject"),
                    r.metadata().get("predicate"),
                    r.metadata().get("object"),
                    r.holdsAt(now, now)))
        .sorted(Comparator.comparing(Claim::object))
        .toList();
  }

  private void turn(String session, String user, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private void document(String user, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            user,
                            "memoryType",
                            "semantic",
                            "text",
                            text,
                            "authority",
                            "AGENT"))))
        .andExpect(status().isCreated());
  }

  @Test
  void aContradictedSessionFactIsSupersededExactlyAsOnTheDocumentPath() throws Exception {
    // The session path: both turns in one session, one promotion.
    turn("s1", "session-ada", FIRST);
    turn("s1", "session-ada", SECOND);
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", "session-ada"))
        .andExpect(status().isOk());

    // The document path: the same two statements stored in order.
    document("document-ada", FIRST);
    document("document-ada", SECOND);

    var session = claims("session-ada");
    assertThat(session)
        .as("promoted session facts carry the document path's claim keys")
        .extracting(Claim::predicate)
        .containsOnly("employer")
        .hasSize(2);
    assertThat(session)
        .as("the later statement supersedes the earlier one")
        .containsExactly(
            new Claim(session.get(0).subject(), "employer", "Globex", true),
            new Claim(session.get(0).subject(), "employer", "Initech", false));
    assertThat(session)
        .as("the session path decides as the document path does")
        .isEqualTo(claims("document-ada"));
  }
}
