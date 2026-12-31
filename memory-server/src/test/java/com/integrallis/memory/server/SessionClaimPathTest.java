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

  /** Every call the scripted model answered, as (system, user), in order. */
  static final List<String[]> CALLS = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** When set, the scripted model fails on any text containing {@code FAIL}. */
  static volatile boolean failOnMarker;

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
        public ChatModel chat(String configured, int maxContextLength) {
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              CALLS.add(new String[] {system, user});
              if (failOnMarker && user.contains("FAIL")) {
                throw new IllegalStateException("scripted model failure");
              }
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
                            "episodic",
                            "text",
                            text,
                            "authority",
                            "AGENT"))))
        .andExpect(status().isCreated());
  }

  void turn(String session, String user, String role, String content, String occurredAt)
      throws Exception {
    var body = new java.util.HashMap<String, String>();
    body.put("userId", user);
    body.put("role", role);
    body.put("content", content);
    if (occurredAt != null) {
      body.put("occurredAt", occurredAt);
    }
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  void promote(String session, String user) throws Exception {
    mvc.perform(post("/api/v1/sessions/" + session + "/promote").param("userId", user))
        .andExpect(status().isOk());
  }

  List<MemoryRecord> claimRecords(String user) {
    return memory.engine().records(MemoryScope.of("default", user)).stream()
        .filter(r -> r.metadata().containsKey("predicate"))
        .toList();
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
    // Stored under the type of the text they were extracted from, as the document path stores a
    // document's facts under the document's type (M1).
    assertThat(claimRecords("session-ada"))
        .extracting(MemoryRecord::typeId)
        .containsOnly("episodic")
        .containsExactlyInAnyOrderElementsOf(
            claimRecords("document-ada").stream().map(MemoryRecord::typeId).toList());
  }

  /** B2: a claim takes its turn's time, as a stored fact takes the request's occurredAt. */
  @Test
  void aClaimIsDatedByItsTurnAsADocumentFactIsByItsOccurredAt() throws Exception {
    var at = "2020-03-04T05:06:07Z";
    turn("dated", "dated-session", "user", FIRST, at);
    promote("dated", "dated-session");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "dated-document",
                            "memoryType", "episodic",
                            "text", FIRST,
                            "occurredAt", at,
                            "authority", "AGENT"))))
        .andExpect(status().isCreated());

    var session = claimRecords("dated-session");
    var document = claimRecords("dated-document");
    assertThat(session).hasSize(1);
    assertThat(document).hasSize(1);
    assertThat(session.getFirst().createdAt()).isEqualTo(Instant.parse(at));
    assertThat(session.getFirst().validity().validFrom())
        .isEqualTo(document.getFirst().validity().validFrom());
    assertThat(session.getFirst().metadata().get("eventDate"))
        .isEqualTo(document.getFirst().metadata().get("eventDate"));
  }

  /** M5: system and tool turns are not offered to the extractor, as TurnExtractor keeps neither. */
  @Test
  void systemAndToolTurnsAreNotOfferedToTheExtractor() throws Exception {
    turn("roles", "roles-ada", "system", "SYSTEM Ada works at Initech.", null);
    turn("roles", "roles-ada", "tool", "TOOL Ada works at Initech.", null);
    turn("roles", "roles-ada", "user", "Hello there.", null);
    promote("roles", "roles-ada");
    assertThat(CALLS)
        .extracting(call -> call[1])
        .noneMatch(text -> text.startsWith("SYSTEM") || text.startsWith("TOOL"));
    assertThat(claimRecords("roles-ada")).isEmpty();
  }

  /** M6: a turn is offered the relations the caller's memory already uses, as a document is. */
  @Test
  void aTurnIsOfferedTheKnownRelations() throws Exception {
    document("known-ada", FIRST);
    turn("known", "known-ada", "user", "Bob works at Initech too.", null);
    promote("known", "known-ada");
    assertThat(CALLS)
        .filteredOn(call -> call[1].equals("Bob works at Initech too."))
        .extracting(call -> call[0])
        .singleElement()
        .asString()
        .contains("already uses these relation names: employer");
  }
}
