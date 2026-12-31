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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.extraction.ExtractionSalience;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.extraction.LocalFactExtractor;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * The admission settings the server used to leave at their library defaults, each now a property
 * (#448 WP2): the near-duplicate similarity, near-duplicate rejection (#389), the update gate (#70)
 * and the extraction policy's salience and attribution (#269). Each is observed in behaviour on the
 * served {@link Memory} and reported in {@code /api/v1/config}; {@code DefaultConfigUnchangedTest}
 * pins the defaults, which no property here changes.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.near-duplicate-similarity=0.95",
      "memory.server.admission.near-duplicate-rejection.enabled=true",
      "memory.server.admission.near-duplicate-rejection.cosine=0.9",
      "memory.server.admission.near-duplicate-rejection.jaccard=0.5",
      "memory.server.admission.update-gate=0.85",
      "memory.server.facts.enabled=true",
      "memory.server.facts.salience=worth_remembering",
      "memory.server.facts.attribution=record"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(LocalByDefaultTest.LocalStubs.class)
class AdmissionSwitchesHttpTest {

  /**
   * {@code angle:N <text>} embeds at N degrees in the first plane, so a test sets the cosine
   * between two records exactly; anything else embeds on an axis chosen by its hash.
   */
  @TestConfiguration
  static class Angles {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          if (text.startsWith("angle:")) {
            var degrees = Math.toRadians(Integer.parseInt(text.substring(6, text.indexOf(' '))));
            vector[0] = (float) Math.cos(degrees);
            vector[1] = (float) Math.sin(degrees);
          } else {
            vector[2 + Math.floorMod(text.hashCode(), 6)] = 1;
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  @Autowired private FactExtractor factExtractor;
  @Autowired private PredicateResolver predicates;
  private final ObjectMapper json = new ObjectMapper();

  private static MemoryScope scope() {
    return MemoryScope.of("default", "switches-" + UUID.randomUUID());
  }

  private static Principal who(MemoryScope scope) {
    return Principal.user(scope.scopeId(), scope.tenantId());
  }

  private static MemoryRecord note(
      MemoryScope scope, String id, String text, Map<String, String> m) {
    var metadata = new java.util.HashMap<>(m);
    metadata.put("authority", "HUMAN");
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, metadata, MON);
  }

  @Test
  void theNearDuplicateSimilarityIsTheConfiguredOne() {
    // cos(20 degrees) = 0.94: a near duplicate under the library's 0.90, not under 0.95.
    var scope = scope();
    memory.remember(who(scope), note(scope, "a", "angle:0 jordan likes green tea", Map.of()));

    var second =
        memory.remember(who(scope), note(scope, "b", "angle:20 sam drinks black coffee", Map.of()));

    assertThat(second).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void aSameTypeNearDuplicateThatAlsoOverlapsInTextIsRefused() {
    var scope = scope();
    memory.remember(who(scope), note(scope, "a", "angle:0 jordan likes tea", Map.of()));

    var second =
        memory.remember(who(scope), note(scope, "b", "angle:0 Jordan likes tea.", Map.of()));

    assertThat(second)
        .isInstanceOfSatisfying(
            AdmissionDecision.Refused.class,
            refused -> assertThat(refused.reason()).startsWith("semantic near-duplicate of a"));
  }

  @Test
  void eachNearDuplicateCutGatesOnItsOwnScale() {
    // #389: the words overlap by 3/5 = 0.6 ("angle" is a word to the Jaccard tokenizer), above
    // the 0.5 overlap cut. At cosine 1.0 the claim is refused; at cos(30 degrees) = 0.87, below
    // the 0.9 cosine cut, the same overlap is admitted. One shared cut could not do both.
    var scope = scope();
    memory.remember(who(scope), note(scope, "a", "angle:0 Jordan prefers email", Map.of()));

    assertThat(
            memory.remember(who(scope), note(scope, "b", "angle:0 Jordan prefers phone", Map.of())))
        .isInstanceOfSatisfying(
            AdmissionDecision.Refused.class,
            refused -> assertThat(refused.reason()).startsWith("semantic near-duplicate of a"));
    assertThat(
            memory.remember(who(scope), note(scope, "c", "angle:30 Jordan prefers post", Map.of())))
        .isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void anUnsignalledCompetingClaimIsAPossibleUpdateUnderTheUpdateGate() {
    var scope = scope();
    var claim = Map.of("subject", "jordan", "predicate", "city");
    memory.remember(who(scope), note(scope, "v1", "angle:0 jordan lives in berlin", claim));

    var second =
        memory.remember(
            who(scope),
            MemoryRecord.create(
                "v2",
                scope,
                MemoryType.SEMANTIC,
                "angle:90 jordan lives in lisbon",
                Map.of("subject", "jordan", "predicate", "city", "authority", "HUMAN"),
                TUE));

    // Without the gate this supersedes (SupersessionToggleTest's default arm is Contradicts).
    assertThat(second).isInstanceOf(AdmissionDecision.PossibleUpdate.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"AGENT", "HUMAN"})
  void factsCarryTheirAttributionAndTheExtractorRunsTheSalientInstruction(String authority)
      throws Exception {
    var user = "switches-" + UUID.randomUUID();
    var created =
        json.readTree(
            mvc.perform(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "userId",
                                    user,
                                    "memoryType",
                                    "semantic",
                                    "text",
                                    "Ada works at Initech.",
                                    "authority",
                                    authority))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.metadata.assertedBy").value("document"))
                .andReturn()
                .getResponse()
                .getContentAsString());
    var id = created.path("data").path("id").asString();
    var scope = MemoryScope.of("default", user);
    assertThat(memory.get(who(scope), scope, id).orElseThrow().metadata())
        .containsEntry("assertedBy", "document");

    // Duplicate extraction still returns the existing stored fact, including its engine stamp.
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            user,
                            "memoryType",
                            "semantic",
                            "text",
                            "Ada works at Initech.",
                            "authority",
                            authority))))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.id").value(id))
        .andExpect(jsonPath("$.data.metadata.assertedBy").value("document"));

    var stub =
        LocalByDefaultTest.stubLocalModels().chat("stub", LocalModels.CHAT_MAX_CONTEXT_LENGTH);
    assertThat(factExtractor.promptHashes())
        .isEqualTo(
            new LocalFactExtractor(stub, predicates, 0, false, ExtractionSalience.WORTH_REMEMBERING)
                .promptHashes())
        .isNotEqualTo(
            new LocalFactExtractor(stub, predicates, 0, false, ExtractionSalience.ALL)
                .promptHashes());
  }

  @Test
  void everySwitchIsReportedOnConfig() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.admission", containsString("semanticDedup=true@0.95")))
        .andExpect(jsonPath("$.data.admission", containsString("rejectND=cosine@0.9,jaccard@0.5")))
        .andExpect(jsonPath("$.data.nearDuplicateRejection").value("on cosine@0.9,jaccard@0.5"))
        .andExpect(jsonPath("$.data.admission", containsString("updateGate@0.85")))
        .andExpect(
            jsonPath(
                "$.data.admission",
                containsString("extraction=salience=worth_remembering attribution=record")));
  }
}
