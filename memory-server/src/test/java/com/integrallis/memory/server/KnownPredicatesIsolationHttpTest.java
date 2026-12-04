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
import com.integrallis.memory.api.inference.FactExtractor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * The relations handed to fact extraction are the caller's to read. With agent memories private, an
 * agent's extraction is offered the predicates of records it may read, never the predicate names of
 * another agent's private memories. Before, {@code createMemory} read {@code
 * MemoryStore.knownPredicates} over the whole segment, so a private record's relation (here {@code
 * diagnosed-with}) reached another agent's extraction and could shape the claims it stored.
 */
@SpringBootTest(properties = {"memory.server.isolation.agent-private=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class KnownPredicatesIsolationHttpTest {

  /** The known relations each write was offered, by the text it extracted from. */
  static final Map<String, List<String>> OFFERED = new ConcurrentHashMap<>();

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

    /** Records what it was offered; reads one claim per text, keyed on a marker word. */
    @Bean
    @Primary
    FactExtractor recordingExtractor() {
      return new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return extract(text, List.of());
        }

        @Override
        public List<Fact> extract(String text, List<String> knownPredicates) {
          OFFERED.put(text, List.copyOf(knownPredicates));
          var predicate =
              text.contains("diagnosed")
                  ? "diagnosed-with"
                  : text.contains("likes") ? "likes" : "noted";
          return List.of(new Fact("ola", predicate, "x", text, false));
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private void remember(String agentId, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "ola",
                            "agentId", agentId,
                            "memoryType", "semantic",
                            "authority", "AGENT",
                            "text", text))))
        .andExpect(status().isCreated());
  }

  @Test
  void anAgentsExtractionIsNeverOfferedAnotherAgentsPrivatePredicates() throws Exception {
    remember("clinic", "Ola was diagnosed with asthma.");
    remember("clinic", "Ola likes the morning slot.");

    remember("shopper", "Ola wants the blue scarf.");
    assertThat(OFFERED.get("Ola wants the blue scarf."))
        .as("the shopper agent may not read the clinic agent's private claims")
        .doesNotContain("diagnosed-with", "likes");

    // The control: the agent that owns those claims is offered its own relations.
    remember("clinic", "Ola noted the inhaler refill.");
    assertThat(OFFERED.get("Ola noted the inhaler refill.")).contains("diagnosed-with", "likes");
  }
}
