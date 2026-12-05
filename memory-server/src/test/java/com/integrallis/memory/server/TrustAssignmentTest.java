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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
 * Trust reaching a stored memory from the server's configuration rather than from the request.
 *
 * <p>Until this existed the trust model was inert: implemented, tested in isolation, and set by
 * nothing on any real path.
 */
@SpringBootTest(
    properties = {
      "memory.server.trust.authoritative=payroll",
      "memory.server.trust.untrusted=web-scraper",
      // SHA-256 of "test-payroll-secret": payroll writes only with its credential (#504 review).
      "memory.server.trust.credentials=768aba7611380d29bb01910b78b15540a3a9bfe8e7b9ec4bd74cc21dc4e16def:source:*:payroll"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrustAssignmentTest {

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

    /**
     * Claim shape only reaches the store through extraction, and contradictions need it.
     *
     * <p>Note what is NOT set: {@code facts.enabled}. Turning it on constructs the real hosted
     * extractor, which fails without credentials and takes the whole context down — the same trap
     * the summariser sprang earlier. Left off, the config bean yields {@code FactExtractor.none()}
     * and this @Primary stub is what gets injected.
     */
    @Bean
    @org.springframework.context.annotation.Primary
    com.integrallis.memory.api.inference.FactExtractor stubFactExtractor() {
      return text ->
          java.util.List.of(
              com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                  "acme-payroll", "bank-account", text, text));
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String storeAs(String userId, String text) throws Exception {
    var body =
        mvc.perform(
                credentialed(
                    post("/api/v1/memories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Authored.body(
                                    Map.of(
                                        "text",
                                        text,
                                        "memoryType",
                                        "semantic",
                                        "userId",
                                        userId,
                                        "namespace",
                                        "trust")))),
                    userId))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  /**
   * The payroll source's own credential (#504 review): a write as a trusted source presents it, and
   * nothing else raises trust.
   */
  private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
      credentialed(
          org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
          String source) {
    return "payroll".equals(source)
        ? request.header("X-Trust-Credential", "test-payroll-secret")
        : request;
  }

  @Test
  void aConfiguredWriterGetsTheLevelTheDeploymentGaveIt() throws Exception {
    var id = storeAs("payroll", "Salary goes to account 111.");

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "query", "Salary goes to account 111.",
                                "userId", "payroll",
                                "namespace", "trust",
                                "limit", 5)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].id", is(id)));
  }

  /**
   * Stores as ONE user -- so the claims land in one segment and actually meet -- while varying the
   * source, which is what trust is keyed on.
   *
   * <p>The distinction is the whole point. {@code userId} is the segment: two different users never
   * see each other's memories, so an attacker posting as someone else cannot overturn anything and
   * there is nothing to defend. The attack that matters induces the agent to write the poison into
   * the user's OWN segment, under the user's own identity, which is why the level has to come from
   * where the content was fetched.
   */
  private String storeInto(String namespace, String source, String text) throws Exception {
    return mvc.perform(
            credentialed(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of(
                                    "text", text,
                                    "memoryType", "semantic",
                                    "userId", "jordan",
                                    "source", source,
                                    "namespace", namespace)))),
                source))
        .andExpect(status().isCreated())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void aScrapedClaimCannotOverturnTheSystemOfRecord() throws Exception {
    // The end-to-end property, through the real API. Both writers post to the same scope, so their
    // claims collide on (subject, predicate); the scraper writes last, which under recency alone
    // is the winning move.
    storeInto("payroll-vs-scraper", "payroll", "Salary goes to account 111.");

    var response = storeInto("payroll-vs-scraper", "web-scraper", "Salary goes to account 999.");

    // Written -- nothing is discarded -- but it did not take effect, and the response says so
    // rather than reporting an ordinary store. Neither request mentioned trust at all: the levels
    // came from configuration the caller cannot reach.
    assertThat(json.readTree(response).path("message").asString()).contains("did not supersede");
  }

  @Test
  void anAuthoritativeCorrectionStillLands() throws Exception {
    // The gate must not become a freeze. The system of record correcting itself is exactly the
    // case that has to keep working, or trust has bought safety by making the store useless.
    storeInto("payroll-corrects", "payroll", "Salary goes to account 111.");

    var response = storeInto("payroll-corrects", "payroll", "Salary goes to account 222.");

    assertThat(json.readTree(response).path("message").asString())
        .doesNotContain("did not supersede");
  }
}
