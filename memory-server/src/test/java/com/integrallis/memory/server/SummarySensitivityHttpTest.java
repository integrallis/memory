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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * Review of #477: a summary restates its sources, so it takes the highest sensitivity among them.
 * Built at the default, a summary of a CONFIDENTIAL record (here raised by a phone number) was
 * readable by every agent. The summarizer's output names no PII, so only inheritance can raise it.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SummarySensitivityHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "DIGEST of " + texts.size() + " notes";
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  private String search(Map<String, Object> body) throws Exception {
    return send("/api/v1/memories/search", body)
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void aSummaryOfAConfidentialRecordIsConfidential() throws Exception {
    // Both records carry a phone number, so both are CONFIDENTIAL and share one access group: the
    // tier condenses only records of one access policy (#630), and a plain record beside them
    // would be summarised on its own, readable at the default clearance as it should be.
    for (var text :
        new String[] {"Page the on-call at 415-555-0192.", "The rota desk is 415-555-0144."}) {
      send(
              "/api/v1/memories",
              Map.of("userId", "ss", "memoryType", "semantic", "text", text, "authority", "HUMAN"))
          .andExpect(status().isCreated());
    }
    send("/api/v1/memories/consolidate", Map.of("userId", "ss")).andExpect(status().isOk());

    assertThat(search(Map.of("userId", "ss", "query", "DIGEST notes", "limit", 20)))
        .as("the subject reads the summary")
        .contains("DIGEST of");
    assertThat(
            search(Map.of("userId", "ss", "agentId", "bot", "query", "DIGEST notes", "limit", 20)))
        .as("an agent at the default clearance does not")
        .doesNotContain("DIGEST of");
  }
}
