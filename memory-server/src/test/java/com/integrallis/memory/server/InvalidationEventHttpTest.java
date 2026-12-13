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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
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
import tools.jackson.databind.ObjectMapper;

/** #26 over HTTP, events on. */
@SpringBootTest(properties = "memory.server.events.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InvalidationEventHttpTest {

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
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private static final MemoryScope SCOPE = MemoryScope.of("default", "events-on");
  private static final Principal WHO = Principal.user("events-on", "default");

  private void claim(String id, String predicate, String text) {
    memory.remember(
        WHO,
        MemoryRecord.create(
            id,
            SCOPE,
            "semantic",
            text,
            Map.of("subject", "issue-17", "predicate", predicate, "authority", "AGENT"),
            Instant.parse("2026-03-01T00:00:00Z")));
  }

  private org.springframework.test.web.servlet.ResultActions fire(String predicate)
      throws Exception {
    var body =
        Map.of(
            "userId",
            "events-on",
            "source",
            "ci",
            "subject",
            "issue-17",
            "predicate",
            predicate,
            "reason",
            "corrected",
            "authority",
            "PIPELINE",
            "reference",
            "PR #412 merged");
    return mvc.perform(
        post("/api/v1/events")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  @Test
  void anEventRefreshesHostSummariesWithoutDeletingSourceHistory() throws Exception {
    var scope = MemoryScope.of("default", "event-summary");
    var owner = Principal.user("event-summary", "default");
    var tier =
        memory.consolidation(owner, scope, (texts, instruction) -> String.join("\n", texts), 2, 2);
    var now = Instant.now();
    for (var id : java.util.List.of("obsolete", "retained")) {
      var decision =
          memory.remember(
              owner,
              MemoryRecord.create(
                  id,
                  scope,
                  "semantic",
                  "Deployment " + id + " information.",
                  Map.of("subject", "service", "predicate", id, "authority", "AGENT"),
                  now.minusSeconds(60)));
      tier.onAdmission(decision, now);
    }
    tier.flush(now);
    assertThat(memory.engine().records(scope))
        .anyMatch(r -> r.typeId().startsWith("summary.") && r.content().contains("obsolete"));

    mvc.perform(
            post("/api/v1/events")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            "event-summary",
                            "source",
                            "ci",
                            "subject",
                            "service",
                            "predicate",
                            "obsolete",
                            "reason",
                            "corrected",
                            "authority",
                            "PIPELINE"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", contains("obsolete")));
    tier.flush(Instant.now());

    assertThat(
            memory.engine().records(scope).stream()
                .filter(r -> r.typeId().startsWith("summary."))
                .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord()))
        .noneMatch(r -> r.content().contains("obsolete"));
    assertThat(memory.get(owner, scope, "obsolete").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(memory.get(owner, scope, "retained").orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  @Test
  void multiPartitionEventsRefuseAssertedIdentityEvenWhenSingleEventsAreEnabled() throws Exception {
    for (var route : java.util.List.of("preview", "apply")) {
      mvc.perform(
              post("/api/v1/events/" + route).contentType(MediaType.APPLICATION_JSON).content("{}"))
          .andExpect(status().isForbidden());
    }
  }

  @Test
  void aMergeEventClosesTheMatchingClaimOverHttp() throws Exception {
    claim("ev-open", "status.open", "Issue 17 is open: the cache key collides.");
    claim("ev-owner", "owner", "Riley owns issue 17.");

    fire("status.*").andExpect(status().isOk()).andExpect(jsonPath("$.data", contains("ev-open")));

    assertThat(memory.get(WHO, SCOPE, "ev-open").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(memory.get(WHO, SCOPE, "ev-owner").orElseThrow().validity().isOpenValidity())
        .isTrue();
    mvc.perform(get("/api/v1/config")).andExpect(jsonPath("$.data.eventsEnabled", is("true")));
  }

  @Test
  void anAgentAttachedReadOnlyIsRefusedAndTheClaimStaysOpen() throws Exception {
    // Own subjects in these two tests: the Spring context, and so the store, is shared, and the
    // merge test's status.* must not see their claims.
    memory.remember(
        WHO,
        MemoryRecord.create(
            "ev-ro",
            SCOPE,
            "semantic",
            "Issue 21 is open on the read-only path.",
            Map.of("subject", "issue-ro", "predicate", "status.open", "authority", "AGENT"),
            Instant.parse("2026-03-01T00:00:00Z")));
    memory.attach(
        Principal.agent("ro-bot", "default", "events-on"),
        SCOPE,
        com.integrallis.memory.api.security.AccessMode.READ_ONLY);
    var body =
        Map.of(
            "userId", "events-on",
            "agentId", "ro-bot",
            "source", "ci",
            "subject", "issue-ro",
            "predicate", "status.*",
            "reason", "corrected",
            "authority", "PIPELINE");

    mvc.perform(
            post("/api/v1/events")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isForbidden());

    assertThat(memory.get(WHO, SCOPE, "ev-ro").orElseThrow().validity().isOpenValidity()).isTrue();
  }

  @Test
  void anEventThatWouldCloseAnotherOwnersPrivateClaimIsForbiddenAndClosesNothing()
      throws Exception {
    // Written through the engine: the private claim belongs to riley, so no caller here could
    // write it through the secured face either, which is the point.
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                    "ev-private",
                    SCOPE,
                    "semantic",
                    "Riley's private note: issue 17 workaround.",
                    Map.of(
                        "subject",
                        "issue-private",
                        "predicate",
                        "status.open",
                        "authority",
                        "AGENT"),
                    Instant.parse("2026-03-01T00:00:00Z"))
                .withAccess(com.integrallis.memory.api.security.AccessPolicy.ownedBy("riley")),
            new float[] {1, 0, 0, 0, 0, 0, 0, 0});
    var body =
        Map.of(
            "userId", "events-on",
            "agentId", "ci-bot",
            "source", "ci",
            "subject", "issue-private",
            "predicate", "status.*",
            "reason", "corrected",
            "authority", "PIPELINE");

    mvc.perform(
            post("/api/v1/events")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isForbidden());

    assertThat(memory.engine().get(SCOPE, "ev-private").orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  @Test
  void anEventThatMatchesNothingAnswersWithNoIds() throws Exception {
    fire("never.*")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.message", is("no open claim matched")));
  }
}
