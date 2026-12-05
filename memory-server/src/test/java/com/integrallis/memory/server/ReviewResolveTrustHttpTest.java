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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.review.ReviewItem;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #518 over HTTP: a resolution takes its resolver and authority from the body, so accepting a
 * challenge over an incumbent the trust gate protected needs a reviewer credential whose own trust
 * reaches the incumbent's. A plain writer, a source credential and a reviewer credentialed lower are
 * refused; the item stays open and the incumbent current. The digests are SHA-256 of {@code
 * rq-reviewer-secret} (verifier, AUTHORITATIVE) and {@code rq-junior-secret} (verifier,
 * CORROBORATED).
 */
@SpringBootTest(
    properties = {
      "memory.server.review.enabled=true",
      "memory.server.trust.authoritative=rq-reviewer",
      "memory.server.trust.corroborated=rq-junior",
      "memory.server.trust.credentials="
          + "b12c027a0ccc7079d611bcdb5be319280e5733208ce4504a63893887acb141cc:verifier:*:rq-reviewer,"
          + "428414decb7522e53c81b3889628402241184b6f049cf2f8ee978b34f775e0b6:verifier:*:rq-junior"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReviewResolveTrustHttpTest {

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

  private void claimFor(String user, String id, String text, String trust, String at) {
    memory.remember(
        Principal.user(user, "default"),
        MemoryRecord.create(
            id,
            MemoryScope.of("default", user),
            "semantic",
            text,
            Map.of("subject", user, "predicate", "employer", "trust", trust, "authority", "AGENT"),
            Instant.parse(at)));
  }

  /** An AUTHORITATIVE incumbent and an UNTRUSTED challenger the gate queued: the item id. */
  private String conflictFor(String user) {
    claimFor(user, user + "-old", "Works at Acme.", "authoritative", "2026-03-01T00:00:00Z");
    claimFor(user, user + "-new", "Works at Globex.", "untrusted", "2026-04-01T00:00:00Z");
    return memory
        .reviewItems(
            Principal.user(user, "default"),
            MemoryScope.of("default", user),
            ReviewItem.Status.OPEN)
        .getFirst()
        .id();
  }

  private ResultActions resolve(String itemId, String credential, Map<String, String> body)
      throws Exception {
    var request =
        post("/api/v1/review/" + itemId + "/resolve")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body));
    if (credential != null) {
      request.header("X-Trust-Credential", credential);
    }
    return mvc.perform(request);
  }

  private void incumbentStaysCurrentAndItemOpen(String user) throws Exception {
    var incumbent =
        memory
            .get(Principal.user(user, "default"), MemoryScope.of("default", user), user + "-old")
            .orElseThrow();
    assertThat(incumbent.validity().isOpenValidity()).isTrue();
    assertThat(incumbent.metadata()).doesNotContainKey("supersededBy");
    mvc.perform(get("/api/v1/review").param("userId", user))
        .andExpect(jsonPath("$.data", hasSize(1)));
  }

  @Test
  void aPlainWriterCannotAcceptItsChallengeOverAnAuthoritativeClaimUnderAnyBodyAuthority()
      throws Exception {
    var itemId = conflictFor("rt-plain");

    for (var authority : new String[] {"HUMAN", "VERIFIER", "AGENT"}) {
      resolve(
              itemId,
              null,
              Map.of(
                  "userId", "rt-plain", "action", "ACCEPT_CANDIDATE", "authority", authority))
          .andExpect(status().isForbidden());
    }
    incumbentStaysCurrentAndItemOpen("rt-plain");
  }

  @Test
  void aReviewerCredentialedBelowTheIncumbentIsRefused() throws Exception {
    var itemId = conflictFor("rt-junior");

    resolve(
            itemId,
            "rq-junior-secret",
            Map.of("userId", "rt-junior", "action", "ACCEPT_CANDIDATE", "authority", "HUMAN"))
        .andExpect(status().isForbidden());
    incumbentStaysCurrentAndItemOpen("rt-junior");
  }

  @Test
  void anUnrecognisedCredentialIsRefused() throws Exception {
    var itemId = conflictFor("rt-forged");

    resolve(
            itemId,
            "not-a-credential",
            Map.of("userId", "rt-forged", "action", "ACCEPT_CANDIDATE", "authority", "HUMAN"))
        .andExpect(status().isForbidden());
    incumbentStaysCurrentAndItemOpen("rt-forged");
  }

  @Test
  void aReviewerCredentialedAtTheIncumbentsTrustAcceptsAndIsNamedAsTheResolver()
      throws Exception {
    var itemId = conflictFor("rt-head");

    resolve(
            itemId,
            "rq-reviewer-secret",
            Map.of(
                "userId",
                "rt-head",
                "action",
                "ACCEPT_CANDIDATE",
                "authority",
                "HUMAN",
                "reason",
                "confirmed"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status", is("RESOLVED")))
        .andExpect(jsonPath("$.data.resolution.by", is("rq-reviewer")));

    var incumbent =
        memory
            .get(
                Principal.user("rt-head", "default"),
                MemoryScope.of("default", "rt-head"),
                "rt-head-old")
            .orElseThrow();
    assertThat(incumbent.validity().isOpenValidity()).isFalse();
  }

  @Test
  void aPlainWriterMayStillKeepTheIncumbent() throws Exception {
    var itemId = conflictFor("rt-keep");

    resolve(
            itemId,
            null,
            Map.of("userId", "rt-keep", "action", "KEEP_INCUMBENT", "authority", "HUMAN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.resolution.by", is("rt-keep")));
  }
}
