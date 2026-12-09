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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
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
 * With {@code memory.facts.fail-on-error}, an extraction call that fails part way through a
 * promotion keeps what the turns before it yielded (#72 review M2): those turns are consumed and
 * their claims staged, the failing turn and those after it stay unconsumed, and the retry asks the
 * model only about them. The failure still fails the promotion, as a failed document extraction
 * fails its store.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
      "memory.facts.fail-on-error=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SessionClaimPathTest.Scripted.class)
class SessionClaimPartialFailureTest {

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  @AfterEach
  void reset() {
    SessionClaimPathTest.failOnMarker = false;
  }

  private void turn(String user, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private long callsAbout(String text) {
    return SessionClaimPathTest.CALLS.stream().filter(call -> call[1].equals(text)).count();
  }

  @Test
  void aFailedCallKeepsTheTurnsBeforeItAndTheRetryRedoesOnlyTheRest() throws Exception {
    SessionClaimPathTest.CALLS.clear();
    var user = "partial-ada";
    var failing = "FAIL Ada works at Globex.";
    turn(user, SessionClaimPathTest.FIRST);
    turn(user, failing);
    SessionClaimPathTest.failOnMarker = true;

    assertThatThrownBy(() -> mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user)))
        .hasRootCauseMessage("scripted model failure");
    var session =
        memory
            .sessions()
            .get(MemoryScope.of("default", user).withSession("s1"), java.time.Instant.now())
            .orElseThrow();
    assertThat(session.messages())
        .extracting(m -> m.content(), m -> m.isPersisted())
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(SessionClaimPathTest.FIRST, true),
            org.assertj.core.groups.Tuple.tuple(failing, false));
    assertThat(session.staged())
        .as("the first turn's claim is kept for the next promotion")
        .extracting(r -> r.metadata().get("object"))
        .containsExactly("Initech");

    SessionClaimPathTest.failOnMarker = false;
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isOk());
    assertThat(callsAbout(SessionClaimPathTest.FIRST))
        .as("the turn already extracted is not asked about again")
        .isEqualTo(1);
    assertThat(callsAbout(failing)).isEqualTo(2);
    assertThat(
            memory.engine().records(MemoryScope.of("default", user)).stream()
                .filter(r -> r.metadata().containsKey("predicate"))
                .map(r -> r.metadata().get("object"))
                .toList())
        .containsExactlyInAnyOrder("Initech", "Globex");
  }
}
