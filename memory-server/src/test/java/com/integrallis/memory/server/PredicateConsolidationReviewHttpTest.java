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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #53's object-domain signal and #54's review path over REST: the dry run under {@code
 * signal=domain-agreement}, the plan queued as a {@code PREDICATE_CONSOLIDATION} review item,
 * applied only when the item is accepted, refused when stale, and reverted on request. With no
 * signal the plan is the installed equivalence's, as before.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PredicateConsolidationReviewHttpTest {

  /** A readable journal, so a test can read back what applying a plan wrote (#53). */
  @DynamicPropertySource
  static void journal(DynamicPropertyRegistry registry) throws IOException {
    var file = Files.createTempDirectory("consolidation-review-").resolve("journal.ndjson");
    file.toFile().deleteOnExit();
    file.getParent().toFile().deleteOnExit();
    registry.add("memory.server.audit.journal", file::toString);
  }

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

  private static final Instant T0 = Instant.parse("2026-03-02T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private void claim(String user, String id, String subject, String predicate, String object) {
    memory.remember(
        Principal.user(user, "default"),
        MemoryRecord.create(
            id,
            MemoryScope.of("default", user),
            MemoryType.SEMANTIC,
            subject + " " + predicate + " " + object,
            Map.of(
                "subject", subject, "predicate", predicate, "object", object, "authority", "HUMAN"),
            T0));
  }

  private String queue(String user) throws Exception {
    var result =
        mvc.perform(
                post("/api/v1/memories/predicates/consolidation/review")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"userId\":\""
                            + user
                            + "\",\"signal\":\"domain-agreement\",\"threshold\":\"0.5\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.item.kind").value("PREDICATE_CONSOLIDATION"))
            .andReturn();
    return result.getResponse().getContentAsString();
  }

  private void resolve(String user, String item, String action, int expected) throws Exception {
    mvc.perform(
            post("/api/v1/review/" + item + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\""
                        + user
                        + "\",\"action\":\""
                        + action
                        + "\",\"authority\":\"HUMAN\",\"reason\":\"test\"}"))
        .andExpect(status().is(expected));
  }

  private long current(String user, String predicate) {
    return memory
        .since(Principal.user(user, "default"), MemoryScope.of("default", user), Instant.MIN)
        .stream()
        .filter(r -> r.validity().isValidAt(Instant.now()))
        .filter(r -> predicate.equals(r.metadata().get("predicate")))
        .count();
  }

  @Test
  void domainAgreementMergesSharedObjectDomainsAndNotLookAlikeNames() throws Exception {
    claim("da-ann", "p1", "porto", "location", "Portugal");
    claim("da-ann", "b1", "braga", "located-in", "Portugal");
    claim("da-ann", "f1", "acme", "founded-by", "Ada");
    claim("da-ann", "f2", "acme", "founded-in", "1998");

    mvc.perform(get("/api/v1/memories/predicates/consolidation").param("userId", "da-ann"))
        .andExpect(jsonPath("$.data.empty").value(true));
    mvc.perform(
            get("/api/v1/memories/predicates/consolidation")
                .param("userId", "da-ann")
                .param("signal", "domain-agreement")
                .param("threshold", "0.5"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.merges", hasSize(1)))
        .andExpect(jsonPath("$.data.moves", hasSize(1)))
        .andExpect(jsonPath("$.data.totals.predicatesAfter").value(3));
    mvc.perform(
            get("/api/v1/memories/predicates/consolidation")
                .param("userId", "da-ann")
                .param("signal", "domain-agreement"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aQueuedPlanAppliesOnlyWhenAcceptedAndRevertsOnRequest() throws Exception {
    claim("da-bea", "p1", "porto", "location", "Portugal");
    claim("da-bea", "b1", "braga", "located-in", "Portugal");

    var body = queue("da-bea");
    String item = JsonPath.read(body, "$.data.item.id");
    String plan = JsonPath.read(body, "$.data.plan.id");
    assertThat(current("da-bea", "location")).isEqualTo(1);

    resolve("da-bea", item, "KEEP_BOTH", 400);
    // Equal weight, so the target is the first spelling alphabetically: located-in.
    resolve("da-bea", item, "ACCEPT_CANDIDATE", 200);
    assertThat(current("da-bea", "location")).isZero();
    assertThat(current("da-bea", "located-in")).isEqualTo(2);

    mvc.perform(
            post("/api/v1/memories/predicates/consolidation/" + plan + "/revert")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"da-bea\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.planId").value(plan));
    assertThat(current("da-bea", "location")).isEqualTo(1);
    assertThat(current("da-bea", "located-in")).isEqualTo(1);
  }

  @Test
  void aStalePlanIsRefusedAndStaysOpenUntilDismissed() throws Exception {
    claim("da-cal", "p1", "porto", "location", "Portugal");
    claim("da-cal", "b1", "braga", "located-in", "Portugal");
    String item = JsonPath.read(queue("da-cal"), "$.data.item.id");
    claim("da-cal", "x1", "faro", "located-in", "Portugal");

    resolve("da-cal", item, "ACCEPT_CANDIDATE", 409);
    mvc.perform(get("/api/v1/review").param("userId", "da-cal"))
        .andExpect(jsonPath("$.data", hasSize(1)));
    resolve("da-cal", item, "DISMISS", 200);
    assertThat(current("da-cal", "located-in")).isEqualTo(2);
    mvc.perform(get("/api/v1/review").param("userId", "da-cal"))
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  /**
   * Owner decision 2026-12-06: only a user (or an operator) accepts or reverts a plan; an agent may
   * queue one. Applying re-keys the whole segment, so an agent's acceptance is refused even with
   * agent privacy off (this test's default), and the authority recorded is the principal's, never
   * the body's.
   */
  @Test
  void anAgentMayQueueAPlanButNotAcceptOrRevertIt() throws Exception {
    claim("da-eli", "p1", "porto", "location", "Portugal");
    claim("da-eli", "b1", "braga", "located-in", "Portugal");
    var queued =
        mvc.perform(
                post("/api/v1/memories/predicates/consolidation/review")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"userId\":\"da-eli\",\"agentId\":\"bot\","
                            + "\"signal\":\"domain-agreement\",\"threshold\":\"0.5\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String item = JsonPath.read(queued, "$.data.item.id");
    String plan = JsonPath.read(queued, "$.data.plan.id");

    mvc.perform(
            post("/api/v1/review/" + item + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"da-eli\",\"agentId\":\"bot\",\"action\":\"ACCEPT_CANDIDATE\","
                        + "\"authority\":\"HUMAN\",\"reason\":\"bot says so\"}"))
        .andExpect(status().isForbidden());
    assertThat(current("da-eli", "location")).isEqualTo(1);
    mvc.perform(get("/api/v1/review").param("userId", "da-eli"))
        .andExpect(jsonPath("$.data", hasSize(1)));

    // The authority is the principal's: a user is HUMAN, and a body naming another is refused.
    mvc.perform(
            post("/api/v1/review/" + item + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"da-eli\",\"action\":\"ACCEPT_CANDIDATE\","
                        + "\"authority\":\"VERIFIER\",\"reason\":\"claims more\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/review/" + item + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"da-eli\",\"action\":\"ACCEPT_CANDIDATE\","
                        + "\"authority\":\"HUMAN\",\"reason\":\"one relation\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.resolution.by").value("da-eli"))
        .andExpect(jsonPath("$.data.resolution.authority").value("HUMAN"));
    assertThat(current("da-eli", "location")).isZero();

    mvc.perform(
            post("/api/v1/memories/predicates/consolidation/" + plan + "/revert")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"da-eli\",\"agentId\":\"bot\"}"))
        .andExpect(status().isForbidden());
    assertThat(current("da-eli", "location")).isZero();
  }

  @Test
  void revertingAPlanNoRecordCarriesIsA404() throws Exception {
    claim("da-fay", "p1", "porto", "location", "Portugal");
    mvc.perform(
            post("/api/v1/memories/predicates/consolidation/pc-0000000000000000/revert")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"da-fay\"}"))
        .andExpect(status().isNotFound());
  }

  @Test
  void anEmptyPlanIsNothingToReview() throws Exception {
    claim("da-dov", "p1", "porto", "location", "Portugal");
    mvc.perform(
            post("/api/v1/memories/predicates/consolidation/review")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"da-dov\"}"))
        .andExpect(status().isBadRequest());
  }

  /**
   * #53 over REST: a domain-agreement plan accepted through its review item journals, on every line
   * the application writes, the gate that decided the merge and the evidence it decided on, and the
   * journal route returns those lines to the user.
   */
  @Test
  void acceptingADomainAgreementPlanJournalsTheGateAndItsEvidence() throws Exception {
    claim("da-gil", "p1", "porto", "location", "Portugal");
    claim("da-gil", "b1", "braga", "located-in", "Portugal");
    String item = JsonPath.read(queue("da-gil"), "$.data.item.id");

    resolve("da-gil", item, "ACCEPT_CANDIDATE", 200);

    var body =
        mvc.perform(get("/api/v1/journal").param("userId", "da-gil"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    List<String> lines = JsonPath.read(body, "$.data");
    var applied =
        lines.stream()
            .map(AdmissionJournal.Entry::parse)
            .filter(e -> e.detail().startsWith("re-keyed by predicate consolidation"))
            .toList();
    assertThat(applied).isNotEmpty();
    assertThat(applied)
        .allSatisfy(
            e ->
                assertThat(e.detail())
                    .contains("signal domain-agreement threshold=0.5")
                    .contains("objects located-in ~ location 1/1 shared (Jaccard 1.000)"));
  }
}
