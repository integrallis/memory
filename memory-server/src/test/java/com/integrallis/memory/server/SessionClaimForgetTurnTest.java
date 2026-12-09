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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Forgetting a session turn reaches the claims promoted from it (#72 review B1, M4).
 *
 * <p>A claim names the turn it was extracted from and nothing else, so forgetting a turn that
 * stated no claim leaves it alone, and forgetting the turn that stated it retires it. A claim two
 * turns state is one record (exact dedup at admission), and it carries both turns: forgetting one
 * leaves it supported by the other, and only forgetting both retires it. Under {@code
 * retire-exclusive}, the policy that retires a memory with no supporting turn left.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
      "memory.server.derived.on-source-retired=retire-exclusive"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SessionClaimPathTest.Scripted.class)
class SessionClaimForgetTurnTest {

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private JsonNode data(org.springframework.test.web.servlet.RequestBuilder request)
      throws Exception {
    return json.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString())
        .path("data");
  }

  private void turn(String user, String role, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/s1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", role, "content", content))))
        .andExpect(status().isCreated());
  }

  private void promote(String user) throws Exception {
    mvc.perform(post("/api/v1/sessions/s1/promote").param("userId", user))
        .andExpect(status().isOk());
  }

  private List<String> turnIds(String user) throws Exception {
    var out = new ArrayList<String>();
    data(get("/api/v1/sessions/s1").param("userId", user))
        .path("messages")
        .forEach(m -> out.add(m.path("id").asString()));
    return out;
  }

  private JsonNode forget(String user, String turnId) throws Exception {
    return data(delete("/api/v1/sessions/s1/messages/" + turnId).param("userId", user));
  }

  private MemoryRecord onlyClaim(String user) {
    var claims =
        memory.engine().records(MemoryScope.of("default", user)).stream()
            .filter(r -> r.metadata().containsKey("predicate"))
            .toList();
    assertThat(claims).as("claim-keyed records of %s", user).hasSize(1);
    return claims.getFirst();
  }

  private boolean current(String user, String id) {
    var now = Instant.now();
    return memory
        .engine()
        .get(MemoryScope.of("default", user).segment(), id)
        .orElseThrow()
        .holdsAt(now, now);
  }

  @Test
  void aSingleSourceClaimIsReachedOnlyByTheTurnThatStatedIt() throws Exception {
    var user = "forget-single";
    turn(user, "user", SessionClaimPathTest.FIRST);
    turn(user, "user", "The weather is nice today.");
    promote(user);
    var claim = onlyClaim(user).id();
    var turns = turnIds(user);

    var other = forget(user, turns.get(1));
    assertThat(other.path("retired").toString()).as("%s", other).doesNotContain(claim);
    assertThat(other.path("flagged").toString()).as("%s", other).doesNotContain(claim);
    assertThat(current(user, claim)).isTrue();

    var stating = forget(user, turns.get(0));
    assertThat(stating.path("retired").toString()).as("%s", stating).contains(claim);
    assertThat(current(user, claim)).isFalse();
  }

  @Test
  void aClaimTwoTurnsStateInOnePassIsRetiredOnlyWhenBothAreForgotten() throws Exception {
    var user = "forget-two";
    turn(user, "user", SessionClaimPathTest.FIRST);
    turn(user, "assistant", "Noted: " + SessionClaimPathTest.FIRST);
    promote(user);
    var claim = onlyClaim(user).id();
    var turns = turnIds(user);

    var first = forget(user, turns.get(0));
    assertThat(first.path("retired").toString()).as("%s", first).doesNotContain(claim);
    // Reached, and left current because the other turn still states it: flagged, not retired.
    assertThat(first.path("flagged").toString()).as("%s", first).contains(claim);
    assertThat(current(user, claim)).as("still supported by the assistant turn").isTrue();

    var second = forget(user, turns.get(1));
    assertThat(second.path("retired").toString()).as("%s", second).contains(claim);
    assertThat(current(user, claim)).isFalse();
  }

  @Test
  void aClaimRestatedInALaterPassIsRetiredOnlyWhenBothTurnsAreForgotten() throws Exception {
    var user = "forget-later";
    turn(user, "user", SessionClaimPathTest.FIRST);
    promote(user);
    turn(user, "user", "Still true: " + SessionClaimPathTest.FIRST);
    promote(user);
    var claim = onlyClaim(user).id();
    var turns = turnIds(user);

    var first = forget(user, turns.get(0));
    assertThat(first.path("retired").toString()).as("%s", first).doesNotContain(claim);
    // Reached, and left current because the other turn still states it: flagged, not retired.
    assertThat(first.path("flagged").toString()).as("%s", first).contains(claim);
    assertThat(current(user, claim)).as("still supported by the later turn").isTrue();

    var second = forget(user, turns.get(1));
    assertThat(second.path("retired").toString()).as("%s", second).contains(claim);
    assertThat(current(user, claim)).isFalse();
  }
}
