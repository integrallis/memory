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
import com.integrallis.memory.api.inference.Summarizer;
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

/** OKF re-imports reach the request's deferred consolidation observer (#656). */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfConsolidationHttpTest {
  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[32];
          for (var word : text.split("\\W+")) {
            vector[Math.floorMod(word.hashCode(), vector.length)] += 1;
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> String.join("\n", texts);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  private String request(String route, Map<String, ?> body) throws Exception {
    return mvc.perform(
            post(route)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private void importAndFlush(String text) throws Exception {
    var report =
        request(
            "/api/v1/okf/import",
            Map.of(
                "scope",
                "importer",
                "namespace",
                "okf-tiers",
                "files",
                Map.of("release.md", "---\ntype: Note\ntitle: Release\n---\n" + text + "\n")));
    var counts = json.readTree(report).path("data").path("counts");
    assertThat(counts.path("FAILED").asInt(-1)).isZero();
    assertThat(counts.path("REFUSED").asInt(-1)).isZero();
    assertThat(counts.path("ADMITTED").asInt(-1) + counts.path("SUPERSEDED").asInt(-1))
        .isEqualTo(1);
    request("/api/v1/memories/consolidate", Map.of("scope", "importer", "namespace", "okf-tiers"));
  }

  private String sections() throws Exception {
    return request(
        "/api/v1/memories/search",
        Map.of(
            "scope",
            "importer",
            "namespace",
            "okf-tiers",
            "query",
            "release",
            "memoryType",
            "summary.section",
            "limit",
            10));
  }

  @Test
  void aChangedImportedConceptNoLongerAppearsInTheServedSummary() throws Exception {
    importAndFlush("Friday release.");
    assertThat(sections()).contains("Friday release.");

    importAndFlush("Monday release.");

    assertThat(sections()).contains("Monday release.").doesNotContain("Friday release.");
  }
}
