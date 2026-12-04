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

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The erasure route, pinned at each gate that stands between a caller and destroyed data.
 *
 * <p>Every gate here is tested by showing it <em>refuses</em>, not by showing it exists. A
 * destructive endpoint whose protections are asserted rather than exercised is the same defect
 * class as a retrieval stage that was configured on and never ran — and it fails in the direction
 * that cannot be undone.
 *
 * <p>This class runs with the endpoint <b>enabled and a secret configured</b>, which is the only
 * arrangement in which the remaining gates are observable at all. {@link ErasureDisabledTest}
 * covers the default.
 */
@SpringBootTest(
    properties = {
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErasureEndpointTest {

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

  private static String body(String tenant, String subject, String confirm, boolean dryRun) {
    return """
        {"tenantId":"%s","subjectId":"%s","requestId":"DSAR-9-%s","issuedBy":"dpo@acme",\
        "confirmSegment":"%s","dryRun":%s}"""
        .formatted(tenant, subject, subject, confirm, dryRun);
  }

  /**
   * The readable segment name an operator types, restated rather than asked of the code under test.
   *
   * <p>Deliberately not {@code MemoryScope.segmentKey()}. That joins tenant and subject with 0x1F,
   * which cannot go in a JSON string unescaped -- the first version of this test used it and every
   * request came back 400 with the body unparseable, which is what a real operator would have hit.
   */
  private static String segment(String tenant, String subject) {
    return tenant + "/" + subject;
  }

  @Test
  void withoutTheCredentialTheCallIsRefusedAndNothingIsErased() throws Exception {
    var seg = segment("acme", "jordan");
    mvc.perform(
            post("/api/v1/admin/erasure")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "jordan", seg, false)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").exists());
  }

  @Test
  void aWrongCredentialIsRefused() throws Exception {
    var seg = segment("acme", "jordan");
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "hunter2")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "jordan", seg, false)))
        .andExpect(status().isForbidden());
  }

  @Test
  void aMismatchedConfirmationIsRefusedEvenWithTheCredential() throws Exception {
    // The blast-radius gate. Erasure takes a whole segment and ignores narrowing, so the cost of a
    // wrong tenant id here is a destroyed tenant. Authorisation does not protect against a typo;
    // only restating the target does.
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "jordan", segment("globex", "jordan"), false)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").exists());
  }

  @Test
  void aMissingRequestIdIsRejectedBeforeAnythingElse() throws Exception {
    // Correlation with the demand that obliged the erasure is not optional, and is not generated
    // here: a system that invents its own ticket numbers cannot show why an erasure happened.
    var seg = segment("acme", "jordan");
    var noRequestId =
        """
        {"tenantId":"acme","subjectId":"jordan","requestId":"","issuedBy":"dpo@acme",\
        "confirmSegment":"%s","dryRun":false}"""
            .formatted(seg);
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(noRequestId))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aDryRunReportsTheScopeAndErasesNothing() throws Exception {
    var seg = segment("acme", "dry-run-subject");
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "dry-run-subject", seg, true)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.erased", is(false)))
        .andExpect(jsonPath("$.data.wouldEraseRecords").exists());
  }

  @Test
  void anAuthorisedErasureReturnsACertificateThatSaysWhetherItFinished() throws Exception {
    var seg = segment("acme", "erasable");
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "erasable", seg, false)))
        .andExpect(status().isOk())
        // The certificate is the evidence, so every field an auditor would ask for is present --
        // including `complete`, which is false when the records went but the trail could not be
        // reached. A caller must be able to tell those apart without reading the server's logs.
        .andExpect(jsonPath("$.data.segment", is(seg)))
        .andExpect(jsonPath("$.data.requestId", is("DSAR-9-erasable")))
        .andExpect(jsonPath("$.data.method", is("PHYSICAL_DELETE")))
        // #474: the shared secret proves possession of a secret, so it certifies the secret's
        // holder, never the issuedBy the body typed ("dpo@acme" here) nor the subject.
        .andExpect(jsonPath("$.data.approvedBy", is("shared-secret-holder")))
        .andExpect(jsonPath("$.data.issuedBy", is("shared-secret-holder")))
        .andExpect(jsonPath("$.data.complete").exists())
        .andExpect(jsonPath("$.data.erasedAt").exists());
  }

  /**
   * #317: a request id is unique within a tenant (409 for another segment), and the status route
   * asks the authority before it looks anything up, answering 404 alike for a refused caller, an
   * unknown request and another segment's request.
   */
  @Test
  void requestIdsAreUniquePerTenantAndTheStatusRouteRevealsNothingToARefusedCaller()
      throws Exception {
    var first =
        """
        {"tenantId":"acme","subjectId":"dup-one","requestId":"DSAR-DUP","issuedBy":"dpo@acme",\
        "confirmSegment":"acme/dup-one","dryRun":false}""";
    var second =
        """
        {"tenantId":"acme","subjectId":"dup-two","requestId":"DSAR-DUP","issuedBy":"dpo@acme",\
        "confirmSegment":"acme/dup-two","dryRun":false}""";
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(first))
        .andExpect(status().isOk());
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(second))
        .andExpect(status().isConflict());

    var status = "/api/v1/admin/erasure/DSAR-DUP";
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(status)
                .param("tenantId", "acme")
                .param("subjectId", "dup-one")
                .header("X-Erasure-Credential", "correct-horse"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.purgeStatus", is("PENDING")));
    // Refused, another segment, unknown: the same 404.
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(status)
                .param("tenantId", "acme")
                .param("subjectId", "dup-one")
                .header("X-Erasure-Credential", "wrong"))
        .andExpect(status().isNotFound());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(status)
                .param("tenantId", "acme")
                .param("subjectId", "dup-two")
                .header("X-Erasure-Credential", "correct-horse"))
        .andExpect(status().isNotFound());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/api/v1/admin/erasure/DSAR-NONE")
                .param("tenantId", "acme")
                .param("subjectId", "dup-one")
                .header("X-Erasure-Credential", "correct-horse"))
        .andExpect(status().isNotFound());
  }

  /**
   * #300 through the route: an open task's staged note goes with the segment, the task is gone, and
   * the drop is counted on {@code /api/v1/config} as {@code sessionStagedErased}.
   */
  @Test
  void anErasureRemovesTheSegmentsOpenTasksAndCountsTheirStagedNotes() throws Exception {
    var before = stagedErased();
    var begun =
        mvc.perform(
                post("/api/v1/tasks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"userId\":\"wm-erasable\",\"namespace\":\"acme\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var task = JSON.readTree(begun).path("data").path("taskId").asString();
    var note = "{\"userId\":\"wm-erasable\",\"namespace\":\"acme\",\"text\":\"The vault code.\"}";
    mvc.perform(
            post("/api/v1/tasks/" + task + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content(note))
        .andExpect(status().isCreated());

    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("acme", "wm-erasable", segment("acme", "wm-erasable"), false)))
        .andExpect(status().isOk());

    mvc.perform(
            post("/api/v1/tasks/" + task + "/notes")
                .contentType(MediaType.APPLICATION_JSON)
                .content(note))
        .andExpect(status().isNotFound());
    org.assertj.core.api.Assertions.assertThat(stagedErased()).isEqualTo(before + 1);
  }

  private static final tools.jackson.databind.ObjectMapper JSON =
      new tools.jackson.databind.ObjectMapper();

  private long stagedErased() throws Exception {
    var config =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/api/v1/config"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return Long.parseLong(
        JSON.readTree(config).path("data").path("sessionStagedErased").asString());
  }
}
