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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The server states its own configuration, so a benchmark arm can verify rather than assume.
 *
 * <p>Written after an arm spent about five hours and two thousand model calls measuring a stage
 * that was not in the deployed jar. The property was set; the artifact had never heard of it.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.retrieval.graph-hops=3",
      "memory.server.facts.canonical-predicates=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConfigEndpointTest {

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

  @Test
  void theServerReportsEverySwitchThatChangesWhatAMeasurementMeans() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        // The switches that were invisible when this went wrong: whether the precision stage runs,
        // whether claims are stored as facts, how far a walk may go, and which build is serving.
        .andExpect(jsonPath("$.data.rerank", is("false")))
        .andExpect(jsonPath("$.data.facts", is("false")))
        .andExpect(jsonPath("$.data.graphHops", is("3")))
        .andExpect(jsonPath("$.data.consolidation", is("false")))
        .andExpect(jsonPath("$.data.derivedOnSourceRetired", is("off")))
        // #554: under off the cascade description says so, and names no reaction it would have
        .andExpect(
            jsonPath(
                "$.data.derivedCascade",
                org.hamcrest.Matchers.allOf(
                    org.hamcrest.Matchers.startsWith("policy=off"),
                    org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("turnForgotten")))))
        .andExpect(
            jsonPath(
                "$.data.compaction",
                is(
                    "authority=CONSOLIDATION policy=may-supersede(consolidate:+may-admit)"
                        + " trust=admission-gate pins=kept refusals=journalled"
                        + " consolidate=episodic-only")))
        // the dreaming job contract (#27): which proposal format this build reads and writes
        .andExpect(jsonPath("$.data.dreamContract", is("1")))
        // dreaming triggers (#30): every one off by default, nothing fired, no run yet
        .andExpect(jsonPath("$.data['dreaming.triggers']", is("none")))
        .andExpect(jsonPath("$.data['dreaming.trigger.every-turns']", is("off")))
        .andExpect(jsonPath("$.data['dreaming.trigger.every-admissions']", is("off")))
        .andExpect(jsonPath("$.data['dreaming.trigger.on-session-end']", is("false")))
        .andExpect(jsonPath("$.data['dreaming.trigger.schedule']", is("off")))
        .andExpect(jsonPath("$.data['dreaming.dream']", is("identity (default)")))
        // dreaming stages (#28): every built-in stage off, so the job is the identity stage
        .andExpect(jsonPath("$.data['dreaming.stages']", is("identity")))
        .andExpect(jsonPath("$.data['dreaming.stage.duplicate-merge']", is("false")))
        .andExpect(jsonPath("$.data['dreaming.stage.stale-invalidation']", is("false")))
        .andExpect(jsonPath("$.data['dreaming.stage.verification-backfill']", is("false")))
        .andExpect(jsonPath("$.data['dreaming.stage.pattern-notes']", is("false")))
        .andExpect(
            jsonPath(
                "$.data['dreaming.stagesEvidence']",
                is("proposal applicability measured; reader quality unmeasured")))
        .andExpect(jsonPath("$.data['dreaming.fired.turns']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.fired.admissions']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.fired.session-end']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.fired.schedule']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.fired.manual']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.runs']", is("0")))
        .andExpect(jsonPath("$.data['dreaming.lastProposal']", is("")))
        .andExpect(jsonPath("$.data.canonicalPredicates", is("false")))
        .andExpect(jsonPath("$.data.retrieval").exists())
        // working-memory sessions (W1.5): the budget, the window, the switch and the counters
        .andExpect(jsonPath("$.data.sessionMaxTokens", is("8000")))
        .andExpect(jsonPath("$.data.sessionKeepRecent", is("4")))
        .andExpect(jsonPath("$.data.sessionAutoCompact", is("false")))
        .andExpect(jsonPath("$.data.sessionCompactions", is("0")))
        // hosted-call counters (W1.8): empty while the stage is off, a count once it has run
        .andExpect(jsonPath("$.data.factsCalls", is("")))
        .andExpect(jsonPath("$.data.rerankCalls", is("")))
        .andExpect(jsonPath("$.data.summarizerCalls", is("")))
        .andExpect(jsonPath("$.data.longTextPolicy", is("split-and-pool")))
        .andExpect(jsonPath("$.data.longTextsSplit", is("0")))
        // validation on read (#25): none unless configured
        .andExpect(jsonPath("$.data.validator", is("none")))
        // the deployment profile (#36): adhoc when no profile file is given
        .andExpect(jsonPath("$.data.profile", is("adhoc")))
        // per-type TTL and forgetting (#37): printed for every registered type
        .andExpect(jsonPath("$.data['type.semantic.ttl']").exists())
        // E119 shipped the episodic and workflow decay off (#85): no built-in decays by default
        .andExpect(jsonPath("$.data['type.episodic.ttl']", is("none")))
        .andExpect(jsonPath("$.data['type.episodic.forgetting']", is("off")))
        .andExpect(jsonPath("$.data['type.workflow.ttl']", is("none")))
        .andExpect(jsonPath("$.data['type.workflow.forgetting']", is("off")))
        .andExpect(jsonPath("$.data.build").exists());
  }

  @org.junit.jupiter.api.Test
  void everySeamTheStoreExposesIsActuallyInstalled(
      @Autowired com.integrallis.memory.facade.Memory memory) {
    // Written after an audit found PredicateEquivalence tested, documented, and never installed:
    // the store's field stayed none() in every deployment, so a declared vocabulary bought
    // cardinality and no cross-name correction. A seam that is wired nowhere is indistinguishable
    // from one that does not work, and neither the unit tests nor /config could tell the
    // difference. Asserting on the engine's own report, not on the wiring code.
    assertThat(memory.engine().describeSeams())
        .as("a seam left at its default is a feature nobody can reach")
        .doesNotContain("equivalence=none");
  }

  @Test
  void requestingAStageThatCannotRunStopsTheServerInsteadOfRunningWithoutIt() {
    // Both hosted stages behave this way, which is what makes /config trustworthy: a running
    // server reporting rerank=true or consolidation=true must really have them.
    // The other half of the defence, and the one that makes the endpoint trustworthy: a server
    // that is up and reports rerank=true must really have a reranker, because asking for one it
    // cannot build refuses to construct rather than quietly degrading. Silent degradation is what
    // turned five hours of benchmark into a comparison of a baseline against itself.
    // An environment without credentials, given explicitly: the test JVM holds a dummy key (#680).
    org.assertj.core.api.Assertions.assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(
            () ->
                new com.integrallis.memory.server.rerank.OpenAiReranker(
                    "gpt-4o-mini-2024-07-18", java.util.Map.of()))
        .withMessageContaining("OPENAI_API_KEY");
    org.assertj.core.api.Assertions.assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(
            () ->
                new com.integrallis.memory.server.consolidation.OpenAiSummarizer(
                    "gpt-4o-mini-2024-07-18", java.util.Map.of()))
        .withMessageContaining("OPENAI_API_KEY");
  }

  @Test
  void aHostedStageNamedByAliasRefusesToConstructWhateverTheEnvironmentHolds() {
    // Independent of credentials on purpose: an alias is wrong configuration, not a missing key,
    // and the message names the setting and the rule. The vendor moves an alias without notice;
    // the campaign's frozen build moved three points in seven weeks under one (E110).
    org.assertj.core.api.Assertions.assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(() -> new com.integrallis.memory.server.rerank.OpenAiReranker("gpt-4o-mini"))
        .withMessageContaining("memory.server.rerank.model")
        .withMessageContaining("dated model snapshot");
    org.assertj.core.api.Assertions.assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () -> new com.integrallis.memory.server.consolidation.OpenAiSummarizer("gpt-4o-mini"))
        .withMessageContaining("memory.server.summarizer.model")
        .withMessageContaining("dated model snapshot");
  }

  @Test
  void aStageThatIsOffSaysItIsOffBesideTheModelItWouldRun() throws Exception {
    // facts is off here. Since #201 the model a stage would run is reported anyway, because
    // whether switching it on calls a vendor is exactly what an operator needs to know first; the
    // switch and the "(off)" on the route keep it from reading as a running stage.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.facts", is("false")))
        .andExpect(jsonPath("$.data.factsModel", is(StageModels.DEFAULT_FACTS)))
        .andExpect(jsonPath("$.data.factsRoute", is("modeljars (off)")))
        // The response-reported ids and counters exist as keys even when the stage is off, so a
        // harness asserting on them against an older build fails on "no such setting" rather than
        // on a value -- and they are empty, because nothing has been served.
        .andExpect(jsonPath("$.data.factsModelResolved", is("")))
        .andExpect(jsonPath("$.data.factsResponseMismatches", is("")))
        .andExpect(jsonPath("$.data.factsCallFailures", is("")))
        .andExpect(jsonPath("$.data.rerankModelResolved", is("")))
        .andExpect(jsonPath("$.data.summarizerModel", is(StageModels.DEFAULT_SUMMARIZER)))
        .andExpect(jsonPath("$.data.summarizerRoute", is("modeljars (off)")))
        .andExpect(jsonPath("$.data.summarizerModelResolved", is("")));
  }
}
