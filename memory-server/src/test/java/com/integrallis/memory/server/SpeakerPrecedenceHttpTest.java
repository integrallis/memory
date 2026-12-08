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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #269 {@code memory.server.facts.attribution}, through the server's session path (#72's claim
 * path, the real local extractor parsing a scripted model's answer, the real store, the review
 * queue on). A session's turns are promoted in order; each claim carries {@code assertedBy} from
 * its turn's role, and:
 *
 * <ul>
 *   <li>under {@code speaker-precedence}, a user claim followed by a contradicting assistant claim
 *       leaves the user claim current and queues a review item;
 *   <li>under {@code record} and {@code off}, the same pair supersedes as it always has;
 *   <li>an assistant claim followed by a contradicting user claim is superseded by the user claim
 *       in every mode.
 * </ul>
 *
 * One Spring context per mode, so each nested class is its own server.
 */
class SpeakerPrecedenceHttpTest {

  abstract static class Mode {
    @Autowired MockMvc mvc;
    @Autowired Memory memory;
    final ObjectMapper json = new ObjectMapper();

    void turn(String session, String user, String role, String content) throws Exception {
      mvc.perform(
              post("/api/v1/sessions/" + session + "/messages")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of("userId", user, "role", role, "content", content))))
          .andExpect(status().isCreated());
    }

    void promote(String session, String user) throws Exception {
      mvc.perform(post("/api/v1/sessions/" + session + "/promote").param("userId", user))
          .andExpect(status().isOk());
    }

    /** Each employer claim's object, mapped to its speaker and whether it holds now. */
    Map<String, String> employers(String user) {
      var now = Instant.now();
      return memory.engine().records(MemoryScope.of("default", user)).stream()
          .filter(r -> "employer".equals(r.metadata().get("predicate")))
          .collect(
              Collectors.toMap(
                  r -> r.metadata().get("object"),
                  r ->
                      r.metadata().get("assertedBy")
                          + (r.holdsAt(now, now) ? " current" : " superseded")));
    }

    int openReviews(String user) throws Exception {
      var body =
          json.readTree(
              mvc.perform(get("/api/v1/review").param("userId", user))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      return body.path("data").size();
    }

    /**
     * A user claim, then an assistant's contradicting claim, in one session: the review of #676's
     * probe, word for word.
     */
    String userThenAssistant() throws Exception {
      var user = "user-first-" + UUID.randomUUID();
      turn("s", user, "user", "Ada works at Initech.");
      turn("s", user, "assistant", "I think Ada works at Globex.");
      promote("s", user);
      return user;
    }

    @Test
    void anAssistantClaimThenAContradictingUserClaimIsSupersededByTheUser() throws Exception {
      var user = "assistant-first-" + UUID.randomUUID();
      turn("s", user, "assistant", SessionClaimPathTest.FIRST);
      turn("s", user, "user", SessionClaimPathTest.SECOND);
      promote("s", user);

      assertThat(employers(user))
          .containsEntry("Globex", speaker("user") + " current")
          .containsEntry("Initech", speaker("assistant") + " superseded");
      assertThat(openReviews(user)).isZero();
    }

    /**
     * One claim stated by the user and echoed by the assistant in one session, in either order: #72
     * merges the two turns into one memory ({@code MemoryStore.addSessionSupport}), and the merged
     * memory is the user's, never the assistant's.
     */
    @Test
    void aClaimTheUserAndTheAssistantBothStateIsTheUsersInEitherOrder() throws Exception {
      for (var order : new String[][] {{"user", "assistant"}, {"assistant", "user"}}) {
        var user = "echo-" + order[0] + "-first-" + UUID.randomUUID();
        turn("s", user, order[0], "Ada works at Initech.");
        turn("s", user, order[1], "Ada works at Initech.");
        promote("s", user);

        assertThat(employers(user))
            .as("%s then %s", order[0], order[1])
            .containsExactly(Map.entry("Initech", speaker("user") + " current"));
      }
    }

    /** The speaker as this mode records it: nothing when attribution is off. */
    abstract String speaker(String role);
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=true",
        "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
        "memory.server.facts.attribution=speaker-precedence",
        "memory.server.review.enabled=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(SessionClaimPathTest.Scripted.class)
  class SpeakerPrecedence extends Mode {
    @Override
    String speaker(String role) {
      return role;
    }

    @Test
    void aUserClaimThenAContradictingAssistantClaimLeavesTheUserClaimAndQueuesReview()
        throws Exception {
      var user = userThenAssistant();

      assertThat(employers(user))
          .containsEntry("Initech", "user current")
          .containsEntry("Globex", "assistant current");
      assertThat(openReviews(user)).isEqualTo(1);
    }

    @Test
    void configReportsTheSetting() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.data.admission", containsString("attribution=speaker-precedence")));
    }
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=true",
        "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
        "memory.server.facts.attribution=record",
        "memory.server.review.enabled=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(SessionClaimPathTest.Scripted.class)
  class Record extends Mode {
    @Override
    String speaker(String role) {
      return role;
    }

    @Test
    void aUserClaimThenAContradictingAssistantClaimSupersedesAsBefore() throws Exception {
      var user = userThenAssistant();

      assertThat(employers(user))
          .containsEntry("Initech", "user superseded")
          .containsEntry("Globex", "assistant current");
      assertThat(openReviews(user)).isZero();
    }
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=true",
        "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
        "memory.server.facts.attribution=off",
        "memory.server.review.enabled=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(SessionClaimPathTest.Scripted.class)
  class Off extends Mode {
    @Override
    String speaker(String role) {
      return "null";
    }

    @Test
    void aUserClaimThenAContradictingAssistantClaimSupersedesAndRecordsNoSpeaker()
        throws Exception {
      var user = userThenAssistant();

      assertThat(employers(user))
          .containsEntry("Initech", "null superseded")
          .containsEntry("Globex", "null current");
      assertThat(openReviews(user)).isZero();
    }
  }
}
