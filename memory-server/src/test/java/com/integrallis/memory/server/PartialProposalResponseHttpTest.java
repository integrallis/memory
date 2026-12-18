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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.TrustPolicy;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.access.CallerBinding;
import com.integrallis.memory.server.access.TrustCredentials;
import com.integrallis.memory.server.api.DreamingController;
import com.integrallis.memory.server.api.ReviewController;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/** A real second-write failure leaves the first change stored; both REST routes must report it. */
class PartialProposalResponseHttpTest {
  private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("default", "jordan");
  private static final Principal SELF = Principal.user("jordan", "default");

  @ParameterizedTest
  @CsvSource({"false,0", "false,1", "true,0", "true,1"})
  void anIncompleteAcceptanceReportsCompletedChangesAndClosesTheProposal(
      boolean viaQueue, int completed) throws Exception {
    var docs = spy(new InMemoryDocumentStore());
    var failingId = "derived-" + completed;
    doAnswer(
            call -> {
              String key = call.getArgument(0);
              if (key.endsWith(failingId)) {
                throw new IllegalStateException("simulated storage failure");
              }
              return call.callRealMethod();
            })
        .when(docs)
        .put(anyString(), anyString());
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "partial-response-fixture";
          }

          @Override
          public List<Change> propose(Generation generation, List<Transcript> transcripts) {
            var source = generation.records().getFirst();
            var why =
                Deliberation.of(
                    name(),
                    List.of(new Citation.RecordInput(source.id(), source.contentHash())),
                    "derived note");
            return List.of(
                Change.add(note("derived-0", "First derived note."), why),
                Change.add(note("derived-1", "Second derived note."), why));
          }
        };
    var clock = Clock.fixed(NOW, ZoneOffset.UTC);
    try (var memory =
        Memory.builder()
            .documentStore(docs)
            .clock(clock)
            .embedder(
                new Embedder() {
                  @Override
                  public float[] embed(String text) {
                    return switch (text) {
                      case "First derived note." -> new float[] {0, 1, 0};
                      case "Second derived note." -> new float[] {0, 0, 1};
                      default -> new float[] {1, 0, 0};
                    };
                  }

                  @Override
                  public int dimension() {
                    return 3;
                  }
                })
            .dream(Dream.staged(clock, List.of(stage)))
            .build()) {
      memory.remember(SELF, note("source", "The source note."));
      var proposal = memory.dream(SELF, SCOPE);
      var item = memory.reviewItems(SELF, SCOPE, ReviewItem.Status.OPEN).getFirst();
      var mvc =
          MockMvcBuilders.standaloneSetup(
                  new DreamingController(memory),
                  new ReviewController(memory, TrustPolicy.uniform(), TrustCredentials.none()))
              .build();
      var request =
          viaQueue
              ? post("/api/v1/review/" + item.id() + "/resolve")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"userId\":\"jordan\",\"action\":\"ACCEPT_CANDIDATE\",\"authority\":\"HUMAN\"}")
              : post("/api/v1/dreaming/proposals/" + proposal.id() + "/accept")
                  .param("userId", "jordan");
      var body =
          mvc.perform(request.requestAttr(CallerBinding.ATTRIBUTE, CallerBinding.ASSERTED))
              .andExpect(status().isConflict())
              .andReturn()
              .getResponse()
              .getContentAsString();
      var response = JsonMapper.builder().build().readTree(body);
      assertThat(response.path("success").asBoolean()).isFalse();
      assertThat(response.path("error").asString()).contains("simulated storage failure");
      assertThat(memory.engine().get(SCOPE, "derived-0").isPresent()).isEqualTo(completed == 1);
      assertThat(memory.engine().get(SCOPE, "derived-1")).isEmpty();
      assertThat(memory.proposal(SELF, SCOPE, proposal.id())).isEmpty();
      assertThat(memory.reviewItems(SELF, SCOPE, ReviewItem.Status.OPEN)).isEmpty();
      assertThat(response.path("data").path("status").asString()).isEqualTo("incomplete");
      var applied = response.path("data").path("applied");
      assertThat(applied.isArray()).isTrue();
      assertThat(applied.size()).isEqualTo(completed);
      if (completed == 1) {
        assertThat(applied.get(0).path("index").asInt()).isZero();
        assertThat(applied.get(0).path("op").asString()).isEqualTo("ADD");
        assertThat(applied.get(0).path("record").asString()).isEqualTo("derived-0");
        assertThat(applied.get(0).path("outcome").asString()).isEqualTo("Admitted");
        assertThat(applied.get(0).has("target")).isFalse();
      }
    }
  }

  private static MemoryRecord note(String id, String text) {
    return MemoryRecord.create(
        id, SCOPE, "semantic", text, Map.of(WriteAuthority.KEY, "AGENT"), NOW.minusSeconds(1));
  }
}
