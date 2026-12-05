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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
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

/**
 * #64 over HTTP, for every decision a single-memory store can answer with: the id in the response
 * is the id of a record that holds the posted text, and the {@code Memory-Decision} header names
 * the decision. Each case runs in its own user's segment so no case can turn into another.
 *
 * <p>The core test {@code AdmissionOutcomeConformanceTest} enumerates every decision kind; this one
 * checks the REST mapping of each kind the server can reach in one configuration (POSSIBLE_UPDATE
 * needs the update gate, and has its own context in {@code PossibleUpdateResponseHttpTest}).
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.policy.may-admit=ALL",
      "memory.server.admission.policy.may-supersede=HUMAN",
      "memory.server.admission.policy.scopes=default/locked=HUMAN/HUMAN",
      "memory.server.trust.authoritative=slack:boss",
      // SHA-256 of "test-boss-secret": slack:boss writes only with its credential (#504 review).
      "memory.server.trust.credentials=cc623d3c9ca5ac668cd6c86ef97226bd410c5d0e608fddd7f9e677de432bfd0e:source:*:slack:boss"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionResponseConformanceHttpTest {

  /** One-hot of the text's hash in eight buckets: equal buckets are a cosine-1.0 pair. */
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

  /** What a store answered: status, decision header, the id it named. */
  record Answer(int status, String decision, String id, String message) {}

  static Answer store(MockMvc mvc, ObjectMapper json, Map<String, Object> body) throws Exception {
    return store(mvc, json, body, null);
  }

  /** As {@link #store(MockMvc, ObjectMapper, Map)}, presenting a trust credential when given. */
  static Answer store(MockMvc mvc, ObjectMapper json, Map<String, Object> body, String credential)
      throws Exception {
    var request =
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body));
    if (credential != null) {
      request = request.header("X-Trust-Credential", credential);
    }
    var response = mvc.perform(request).andReturn().getResponse();
    var tree = json.readTree(response.getContentAsString());
    return new Answer(
        response.getStatus(),
        response.getHeader("Memory-Decision"),
        tree.path("data").path("id").asString(null),
        tree.path("message").asString(tree.path("error").asString("")));
  }

  /** The text of the memory under {@code id}, as its owner reads it back; null when absent. */
  static String readBack(MockMvc mvc, ObjectMapper json, String userId, String id)
      throws Exception {
    var response =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", userId))
            .andReturn()
            .getResponse();
    if (response.getStatus() != 200) {
      return null;
    }
    return json.readTree(response.getContentAsString()).path("data").path("text").asString(null);
  }

  /** Asserts the answer names {@code decision} and an id holding {@code text}. */
  static void assertHolds(
      MockMvc mvc, ObjectMapper json, Answer answer, String decision, String userId, String text)
      throws Exception {
    assertThat(answer.status()).as(decision + ": " + answer.message()).isEqualTo(201);
    assertThat(answer.decision()).as("the decision header").isEqualTo(decision);
    assertThat(readBack(mvc, json, userId, answer.id()))
        .as(decision + ": the id the response named (" + answer.id() + ") holds the posted text")
        .isEqualTo(text);
  }

  static Map<String, Object> memory(String userId, String text, String authority) {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", userId);
    body.put("memoryType", "semantic");
    body.put("text", text);
    body.put("authority", authority);
    return body;
  }

  static Map<String, Object> claim(
      String userId, String text, String object, String validFrom, String authority) {
    var body = memory(userId, text, authority);
    body.put("subject", "jordan");
    body.put("predicate", "contact-preference");
    body.put("object", object);
    body.put("validFrom", validFrom);
    return body;
  }

  /** Another text in {@code first}'s bucket: the toy embedder scores the pair at cosine 1.0. */
  static String sameBucket(String first, String stem) {
    for (int i = 0; ; i++) {
      var candidate = stem + " " + i + ".";
      if (Math.floorMod(candidate.hashCode(), 8) == Math.floorMod(first.hashCode(), 8)) {
        return candidate;
      }
    }
  }

  @Test
  void anAdmissionNamesTheRecordItWrote() throws Exception {
    var text = "Jordan keeps a ficus on the desk.";
    assertHolds(
        mvc, json, store(mvc, json, memory("c-admit", text, "HUMAN")), "ADMITTED", "c-admit", text);
  }

  @Test
  void anExactDuplicateNamesTheRecordThatAlreadyHoldsTheBytes() throws Exception {
    var text = "Jordan's badge number is 4471.";
    var first = store(mvc, json, memory("c-exact", text, "HUMAN"));
    var again = store(mvc, json, memory("c-exact", text, "HUMAN"));
    assertHolds(mvc, json, again, "EXACT_DUPLICATE", "c-exact", text);
    assertThat(again.id()).isEqualTo(first.id());
  }

  @Test
  void aNearDuplicateNamesTheRecordItWroteNotItsNeighbour() throws Exception {
    var first = "Jordan keeps the budget spreadsheet in the shared drive.";
    var second = sameBucket(first, "Jordan keeps the budget spreadsheet in the shared drive, rev");
    var neighbour = store(mvc, json, memory("c-near", first, "HUMAN"));
    var near = store(mvc, json, memory("c-near", second, "HUMAN"));
    assertHolds(mvc, json, near, "NEAR_DUPLICATE", "c-near", second);
    assertThat(near.id()).isNotEqualTo(neighbour.id());
    assertThat(near.message()).contains(neighbour.id());
  }

  @Test
  void aContradictionNamesTheSupersedingRecord() throws Exception {
    store(
        mvc,
        json,
        claim("c-contra", "Jordan prefers email.", "email", "2026-01-01T00:00:00Z", "HUMAN"));
    var later = "Jordan prefers phone calls now.";
    assertHolds(
        mvc,
        json,
        store(mvc, json, claim("c-contra", later, "phone", "2026-02-01T00:00:00Z", "HUMAN")),
        "CONTRADICTS",
        "c-contra",
        later);
  }

  @Test
  void anUntrustedContradictionNamesTheRecordItWroteBesideTheIncumbent() throws Exception {
    var incumbent =
        claim("c-untrusted", "Jordan prefers email.", "email", "2026-01-01T00:00:00Z", "HUMAN");
    incumbent.put("source", "slack:boss");
    store(mvc, json, incumbent, "test-boss-secret");
    var text = "Jordan prefers carrier pigeons.";
    var reported = claim("c-untrusted", text, "pigeons", "2026-02-01T00:00:00Z", "HUMAN");
    reported.put("source", "slack:raj");
    assertHolds(
        mvc, json, store(mvc, json, reported), "CONTRADICTS_UNTRUSTED", "c-untrusted", text);
  }

  @Test
  void aDeniedSupersessionNamesTheRecordItWroteBesideTheIncumbent() throws Exception {
    store(
        mvc,
        json,
        claim("c-denied", "Jordan prefers email.", "email", "2026-01-01T00:00:00Z", "HUMAN"));
    var text = "Jordan prefers instant messages.";
    assertHolds(
        mvc,
        json,
        store(mvc, json, claim("c-denied", text, "im", "2026-02-01T00:00:00Z", "AGENT")),
        "SUPERSESSION_DENIED",
        "c-denied",
        text);
  }

  @Test
  void aRefusalNamesNoRecordAndStoresNothing() throws Exception {
    var refused = store(mvc, json, memory("locked", "A note the policy refuses.", "AGENT"));
    assertThat(refused.status()).isEqualTo(403);
    assertThat(refused.id()).as("a refusal hands back no id").isNull();
    var search =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                "locked",
                                "query",
                                "note the policy refuses",
                                "limit",
                                5))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(json.readTree(search).path("data").size()).as("nothing was stored").isZero();
  }

  /**
   * #125: exact dedup matches only a reading that still holds the candidate. A verbatim reassertion
   * of a retracted fact is admitted as a new reading under a new id, not swallowed as a duplicate
   * of the closed one; the retracted record keeps its history.
   */
  @Test
  void aVerbatimReassertionOfARetractedFactIsAdmittedAsANewReading() throws Exception {
    var text = "Jordan's desk is on the fourth floor.";
    var first = store(mvc, json, memory("c-reassert", text, "HUMAN"));
    assertHolds(mvc, json, first, "ADMITTED", "c-reassert", text);
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/api/v1/memories/semantic/" + first.id())
                .param("userId", "c-reassert"))
        .andExpect(status().isOk());
    var again = store(mvc, json, memory("c-reassert", text, "HUMAN"));
    // Written, under a new id. Semantic near-duplicate detection still compares against the closed
    // reading (cosine 1.0 here), so the decision may name it as a near duplicate; that only labels
    // a write, and the response still names the record that was written.
    assertThat(again.decision())
        .as("not swallowed as an exact duplicate")
        .isNotEqualTo("EXACT_DUPLICATE");
    assertHolds(mvc, json, again, again.decision(), "c-reassert", text);
    assertThat(again.id()).as("a new reading, not the retracted one").isNotEqualTo(first.id());
  }
}
