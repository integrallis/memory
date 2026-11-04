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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.facade.Memory;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #29 on a running server: a proposal is listed, rendered as a diff, accepted as a compare-and-set
 * against its basis (409 with the current state hash when the segment moved, nothing applied), and
 * rejected without a trace. The dream is a stub bean: it invalidates the oldest open record and
 * adds a consolidated note citing it.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProposalReviewHttpTest {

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

    @Bean
    Dream dream() {
      var runs = new AtomicInteger();
      var stage =
          new DreamStage() {
            @Override
            public String name() {
              return "stub-consolidation";
            }

            @Override
            public List<Change> propose(Generation generation, List<Transcript> transcripts) {
              var open =
                  generation.records().stream()
                      .filter(r -> r.validity().isOpenValidity())
                      .filter(r -> !r.id().startsWith("consolidated-"))
                      .toList();
              if (open.isEmpty()) {
                return List.of();
              }
              var target = open.getFirst();
              var why =
                  Deliberation.of(
                      name(),
                      List.of(new Citation.RecordInput(target.id(), target.contentHash())),
                      "folded into a consolidated note");
              var note =
                  MemoryRecord.create(
                      "consolidated-" + runs.incrementAndGet(),
                      generation.scope(),
                      MemoryType.SEMANTIC.id(),
                      "Consolidated: " + target.content(),
                      Map.of(WriteAuthority.KEY, "CONSOLIDATION"),
                      target.validity().recordedAt());
              return List.of(Change.add(note, why), Change.invalidate(target.id(), why));
            }
          };
      return Dream.staged(Clock.systemUTC(), List.of(stage));
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private Memory memory;

  @Test
  void aProposalIsListedRenderedAsADiffAndAcceptedThroughTheWritePaths() throws Exception {
    var user = "u-accept";
    store(user, "Jordan prefers email.");
    var id = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();

    var listed = read(get("/api/v1/dreaming/proposals").param("userId", user));
    assertThat(ids(listed)).contains(id);

    var diff = read(get("/api/v1/dreaming/proposals/" + id + "/diff").param("userId", user));
    assertThat(diff.path("current").asBoolean()).isTrue();
    var entries = diff.path("entries");
    assertThat(entries.get(0).path("op").asString()).isEqualTo("ADD");
    assertThat(entries.get(0).path("after").path("content").asString())
        .isEqualTo("Consolidated: Jordan prefers email.");
    assertThat(entries.get(1).path("op").asString()).isEqualTo("INVALIDATE");
    assertThat(entries.get(1).path("before").path("content").asString())
        .isEqualTo("Jordan prefers email.");
    assertThat(entries.get(1).path("rationale").asString())
        .isEqualTo("folded into a consolidated note");
    var target = entries.get(1).path("target").asString();

    var accepted = read(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user));
    assertThat(accepted.path("applied").get(1).path("outcome").asString()).isEqualTo("invalidated");
    var scope = MemoryScope.of("default", user);
    assertThat(accepted.path("state").asString())
        .isEqualTo(Generation.of(memory.engine(), scope).stateHash());
    assertThat(memory.engine().get(scope, target).orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(
            memory.engine().get(scope, accepted.path("applied").get(0).path("record").asString()))
        .isPresent();
    mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user))
        .andExpect(status().isNotFound());
  }

  @Test
  void aSegmentThatMovedIsA409WithTheCurrentStateAndNothingIsApplied() throws Exception {
    var user = "u-stale";
    store(user, "Jordan works at Initech.");
    var id = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();
    store(user, "Jordan moved to Lisbon.");
    var scope = MemoryScope.of("default", user);
    var before = Generation.of(memory.engine(), scope);

    var body =
        mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user))
            .andExpect(status().isConflict())
            .andExpect(header().string("ETag", "\"" + before.stateHash() + "\""))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(json.readTree(body).path("error").asString())
        .contains("is stale")
        .contains("records 1 -> 2")
        .contains("Nothing was applied");
    assertThat(Generation.of(memory.engine(), scope).stateHash()).isEqualTo(before.stateHash());
    assertThat(memory.engine().records(scope)).allMatch(r -> r.validity().isOpenValidity());
    var diff = read(get("/api/v1/dreaming/proposals/" + id + "/diff").param("userId", user));
    assertThat(diff.path("current").asBoolean()).isFalse();
  }

  @Test
  void aRejectedProposalLeavesTheSegmentUnchangedAndIsGone() throws Exception {
    var user = "u-reject";
    store(user, "Jordan likes tea.");
    var id = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();
    var scope = MemoryScope.of("default", user);
    var before = Generation.of(memory.engine(), scope).contentHash();

    // Another user cannot see it, let alone reject it.
    mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/reject").param("userId", "someone"))
        .andExpect(status().isNotFound());
    var rejected = read(post("/api/v1/dreaming/proposals/" + id + "/reject").param("userId", user));

    assertThat(rejected.path("rejected").asBoolean()).isTrue();
    assertThat(Generation.of(memory.engine(), scope).contentHash()).isEqualTo(before);
    mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/reject").param("userId", user))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/dreaming/proposals/" + id + "/diff").param("userId", user))
        .andExpect(status().isNotFound());
  }

  // ------------------------------------------------------------------ one queue (#84)

  @Test
  void aProposalIsAReviewItemAndAcceptingTheItemAppliesIt() throws Exception {
    var user = "u-queue-accept";
    store(user, "Jordan prefers tea.");
    var id = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();

    var item = proposalItem(read(get("/api/v1/review").param("userId", user)), id);
    assertThat(item.path("kind").asString()).isEqualTo("PROPOSAL");
    assertThat(item.path("status").asString()).isEqualTo("OPEN");

    var resolved = read(resolve(item.path("id").asString(), user, "ACCEPT_CANDIDATE"));
    assertThat(resolved.path("status").asString()).isEqualTo("RESOLVED");
    assertThat(resolved.path("resolution").path("action").asString()).isEqualTo("ACCEPT_CANDIDATE");
    var scope = MemoryScope.of("default", user);
    assertThat(memory.engine().records(scope))
        .anyMatch(r -> r.content().equals("Consolidated: Jordan prefers tea."));
    // The proposal path agrees: it is no longer held.
    mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user))
        .andExpect(status().isNotFound());
    assertThat(read(get("/api/v1/review").param("userId", user))).isEmpty();
  }

  @Test
  void aStaleProposalResolvedThroughTheQueueIsA409AndTheItemStaysOpen() throws Exception {
    var user = "u-queue-stale";
    store(user, "Jordan works at Initech.");
    var id = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();
    var itemId = proposalItem(read(get("/api/v1/review").param("userId", user)), id).path("id");
    store(user, "Jordan moved to Lisbon.");
    var scope = MemoryScope.of("default", user);
    var state = Generation.of(memory.engine(), scope).stateHash();

    mvc.perform(resolve(itemId.asString(), user, "ACCEPT_CANDIDATE"))
        .andExpect(status().isConflict())
        .andExpect(header().string("ETag", "\"" + state + "\""));

    assertThat(Generation.of(memory.engine(), scope).stateHash()).isEqualTo(state);
    assertThat(proposalItem(read(get("/api/v1/review").param("userId", user)), id).path("id"))
        .isEqualTo(itemId);
    mvc.perform(resolve(itemId.asString(), user, "KEEP_BOTH")).andExpect(status().isBadRequest());
  }

  @Test
  void decidingOnTheDreamingPathsClosesTheItem() throws Exception {
    var user = "u-queue-close";
    store(user, "Jordan likes coffee.");
    var accepted = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();
    mvc.perform(post("/api/v1/dreaming/proposals/" + accepted + "/accept").param("userId", user))
        .andExpect(status().isOk());
    // The stub dream folds the oldest open record: give the second run one to fold.
    store(user, "Jordan likes tea too.");
    var rejected = read(post("/api/v1/dreaming/run").param("userId", user)).path("id").asString();
    mvc.perform(post("/api/v1/dreaming/proposals/" + rejected + "/reject").param("userId", user))
        .andExpect(status().isOk());

    assertThat(read(get("/api/v1/review").param("userId", user))).isEmpty();
    var closed = read(get("/api/v1/review").param("userId", user).param("status", "RESOLVED"));
    assertThat(proposalItem(closed, accepted).path("resolution").path("action").asString())
        .isEqualTo("ACCEPT_CANDIDATE");
    assertThat(proposalItem(closed, rejected).path("resolution").path("action").asString())
        .isEqualTo("DISMISS");
  }

  private org.springframework.test.web.servlet.RequestBuilder resolve(
      String itemId, String user, String action) throws Exception {
    return post("/api/v1/review/" + itemId + "/resolve")
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            json.writeValueAsString(
                Map.of("userId", user, "action", action, "authority", "HUMAN")));
  }

  private static JsonNode proposalItem(JsonNode items, String proposalId) {
    for (var item : items) {
      if (item.path("candidateId").asString().equals(proposalId)) {
        return item;
      }
    }
    throw new AssertionError("no review item for proposal " + proposalId + " in " + items);
  }

  private void store(String user, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            user,
                            "text",
                            text,
                            "memoryType",
                            "semantic",
                            "authority",
                            "AGENT"))))
        .andExpect(status().is2xxSuccessful());
  }

  private JsonNode read(org.springframework.test.web.servlet.RequestBuilder request)
      throws Exception {
    var body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data");
  }

  private static List<String> ids(JsonNode array) {
    var out = new ArrayList<String>();
    array.forEach(node -> out.add(node.path("id").asString()));
    return out;
  }
}
