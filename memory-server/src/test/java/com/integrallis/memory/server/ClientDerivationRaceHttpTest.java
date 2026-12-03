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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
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
 * #340, the race: an erasure that lands after a derived write's epoch was checked and before it is
 * written. The toy embedder erases the segment when it embeds the derived text, which every write
 * path does after the request's own checks and before the store writes. A write that checked its
 * epoch only up front would store the derived text after the erasure; checked under the store's
 * lock at write time, it is a 409 and nothing is written. Covers PUT and a POST split into
 * extracted facts (the single-record POST is checked under the lock already).
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClientDerivationRaceHttpTest {

  /** When the embedder sees text containing this, it runs {@link #ERASE} once. */
  static final String MARKER = "derived-from-the-vault";

  static final AtomicReference<Runnable> ERASE = new AtomicReference<>();
  static final AtomicReference<List<FactExtractor.Fact>> FACTS = new AtomicReference<>(List.of());

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          if (text.contains(MARKER)) {
            var erase = ERASE.getAndSet(null);
            if (erase != null) {
              erase.run();
            }
          }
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

    @Bean
    @Primary
    FactExtractor scriptedFactExtractor() {
      return text -> FACTS.get();
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private Memory memory;

  @AfterEach
  void reset() {
    ERASE.set(null);
    FACTS.set(List.of());
  }

  private String body(String user, String text) throws Exception {
    return json.writeValueAsString(
        Map.of("userId", user, "text", text, "memoryType", "semantic", "authority", "HUMAN"));
  }

  private String store(String user, String text) throws Exception {
    var stored =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body(user, text)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(stored).path("data").path("id").asString();
  }

  private void eraseOnEmbed(String user) {
    var scope = MemoryScope.of("default", user);
    ERASE.set(() -> memory.erase(Principal.user(user, "default"), scope, "DSAR-race-" + user));
  }

  @Test
  void anUpdateRacingAnErasureIsRefusedAndWritesNothing() throws Exception {
    var user = "u-race-put";
    var id = store(user, "Jordan holds the vault key.");
    var scope = MemoryScope.of("default", user);
    var epoch = memory.engine().erasureEpoch(scope);
    eraseOnEmbed(user);
    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .header("If-Erasure-Epoch", String.valueOf(epoch))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Jordan opens the vault, " + MARKER + ".")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().records(scope)).as("records after the race").isEmpty();
  }

  @Test
  void aStoreSplitIntoFactsRacingAnErasureIsRefusedAndWritesNothing() throws Exception {
    var user = "u-race-facts";
    store(user, "Jordan holds the vault key.");
    var scope = MemoryScope.of("default", user);
    var epoch = memory.engine().erasureEpoch(scope);
    FACTS.set(
        List.of(
            FactExtractor.Fact.single(
                "jordan", "opens", "vault", "Jordan opens the vault, " + MARKER + "."),
            FactExtractor.Fact.single("jordan", "day", "friday", "Jordan goes on Friday.")));
    eraseOnEmbed(user);
    mvc.perform(
            post("/api/v1/memories")
                .header("If-Erasure-Epoch", String.valueOf(epoch))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(user, "Jordan will open the vault on Friday.")))
        .andExpect(status().isConflict());
    assertThat(memory.engine().records(scope)).as("records after the race").isEmpty();
  }
}
