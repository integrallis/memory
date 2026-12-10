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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.util.LinkedHashMap;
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
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #687, the document path's counterpart of #676: a second document that restates a fact already
 * held was dropped as an exact duplicate and its citation lost, so the fact cited only the first
 * document and forgetting that one retired a fact the second still states. The held fact now cites
 * both documents, as a session claim restated by another turn names both turns, under the same
 * trust rule: a restatement less trusted than the fact adds no support, and a more trusted one
 * raises the fact to its trust. Under {@code retire-exclusive}, forgetting one document flags the
 * fact and leaves it current, and forgetting both retires it.
 *
 * <p>Digest: SHA-256 of "e2e-crm-secret", a source credential at AUTHORITATIVE trust.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.source-layer=true",
      "memory.server.derived.on-source-retired=retire-exclusive",
      "memory.server.trust.authoritative=crm-export",
      "memory.server.trust.credentials="
          + "0ce768ded7437e984cabe3079e40e0e81936f479421bf26670cb40fc1a8d5627:source:*:crm-export"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DocumentRestatementCitationHttpTest {

  private static final String FACT = "Jordan's employer is Acme";

  @TestConfiguration
  static class Scripted {
    /** Every document states the same one fact, so a second document restates the first's. */
    @Bean
    @org.springframework.context.annotation.Primary
    com.integrallis.memory.api.inference.FactExtractor scriptedFactExtractor() {
      return text ->
          List.of(
              com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                  "jordan", "employer", "Acme", FACT));
    }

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
  @Autowired private ObjectMapper json;
  @Autowired private Memory memory;

  @Test
  void aFactTwoDocumentsStateCitesBothAndOutlivesForgettingOne() throws Exception {
    var user = "restate-both";
    var factId = storeDocument(user, "Jordan joined Acme in 2024.", null);
    storeDocument(user, "The payroll export lists Jordan at Acme.", null);
    var first = sourceOf(user, "Jordan joined Acme in 2024.");
    var second = sourceOf(user, "The payroll export lists Jordan at Acme.");

    var fact = fact(user, factId);
    assertThat(Derivation.sourceIdsOf(fact.metadata().get(SourceLayer.SOURCE_ID_KEY)))
        .as("the fact cites both documents")
        .containsExactly(first, second);
    assertThat(Derivation.sourceIdsOf(fact))
        .as("and derives from both, so neither is exclusive")
        .containsExactly(first, second);

    forget(user, first);
    fact = fact(user, factId);
    assertThat(current(fact)).as("the second document still states it").isTrue();
    assertThat(fact.metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, first);

    forget(user, second);
    assertThat(current(fact(user, factId))).as("no document states it any more").isFalse();
  }

  @Test
  void aLessTrustedRestatementAddsNoSupport() throws Exception {
    var user = "restate-lower";
    var factId = storeDocument(user, "Payroll: Jordan, Acme.", "e2e-crm-secret");
    storeDocument(user, "Someone said Jordan works at Acme.", null);
    var trusted = sourceOf(user, "Payroll: Jordan, Acme.");

    var fact = fact(user, factId);
    assertThat(fact.metadata())
        .as("the reported restatement adds no citation to an authoritative fact")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, trusted)
        .containsEntry(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, "AUTHORITATIVE");
    assertThat(Derivation.sourceIdsOf(fact)).containsExactly(trusted);

    forget(user, trusted);
    assertThat(current(fact(user, factId)))
        .as("the only document at the fact's trust is forgotten")
        .isFalse();
  }

  @Test
  void aMoreTrustedRestatementAddsSupportAndRaisesTheFactToItsTrust() throws Exception {
    var user = "restate-higher";
    var factId = storeDocument(user, "Someone said Jordan works at Acme.", null);
    storeDocument(user, "Payroll: Jordan, Acme.", "e2e-crm-secret");
    var reported = sourceOf(user, "Someone said Jordan works at Acme.");
    var trusted = sourceOf(user, "Payroll: Jordan, Acme.");

    var fact = fact(user, factId);
    assertThat(Derivation.sourceIdsOf(fact)).containsExactly(reported, trusted);
    // Absorbing the restatement never loses the trust it was stated at (owner decision, #721).
    assertThat(com.integrallis.memory.api.provenance.Trust.of(fact.metadata()))
        .isEqualTo(com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE);
    assertThat(fact.metadata())
        .as("with what raised it")
        .containsKey(com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY);
  }

  /** Stores {@code text} as a document; the id of the fact it was atomised into. */
  private String storeDocument(String user, String text, String credential) throws Exception {
    var request =
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                json.writeValueAsString(
                    Map.of(
                        "text",
                        text,
                        "memoryType",
                        "semantic",
                        "userId",
                        user,
                        "authority",
                        "HUMAN")));
    if (credential != null) {
      request = request.header("X-Trust-Credential", credential);
    }
    var response =
        mvc.perform(request)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private MemoryRecord fact(String user, String id) {
    return memory
        .get(Principal.user(user, "default"), MemoryScope.of("default", user), id)
        .orElseThrow();
  }

  /** The id of the source record holding {@code text}. */
  private String sourceOf(String user, String text) throws Exception {
    var preview = preview(user);
    for (var id : preview.path("data").path("ids")) {
      if (fact(user, id.asString()).content().equals(text)) {
        return id.asString();
      }
    }
    throw new AssertionError("no source holds '" + text + "': " + preview);
  }

  private tools.jackson.databind.JsonNode preview(String user) throws Exception {
    return json.readTree(
        mvc.perform(
                post("/api/v1/memories/forget/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", user, "type", "source"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  /** Forgets the source record {@code sourceId} through the forget routes. */
  private void forget(String user, String sourceId) throws Exception {
    var previewId = preview(user).path("data").path("previewId").asString();
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("previewId", previewId);
    body.put("authority", "HUMAN");
    body.put("ids", List.of(sourceId));
    mvc.perform(
            post("/api/v1/memories/forget/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isOk());
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }
}
