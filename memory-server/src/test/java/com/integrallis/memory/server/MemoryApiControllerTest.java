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
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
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
 * The REST surface under the contract the MemoryAgentBench adapter actually exercises ({@code
 * methods/*_memory_server.py}): store returns 201 with {@code data.id}, search returns 200 with a
 * {@code data} list whose entries carry {@code text}, unknown payload fields bind without error,
 * and {@code GET /types} answers the health check.
 *
 * <p>Runs on a deterministic toy embedder (test profile) — hybrid retrieval's BM25 channel does the
 * finding, exactly as in the facade's own assembly tests. What the real models add is measured on
 * the benchmark harness, not asserted here.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MemoryApiControllerTest {

  /** What the test's extractor returns for the next store — set per scenario. */
  private static final java.util.concurrent.atomic.AtomicReference<
          List<com.integrallis.memory.api.inference.FactExtractor.Fact>>
      FACTS = new java.util.concurrent.atomic.AtomicReference<>(List.of());

  /**
   * #64: the id in a store response is the id that was written. The toy embedder maps text to a
   * one-hot of its hash, so two different texts in the same bucket are a cosine-1.0 near duplicate;
   * the store writes the second under its own id and must say so, not hand back the neighbour's.
   */
  /** #77: a hit carries the event time it was stored with, distinct from when it was recorded. */
  @Test
  void aStoredOccurredAtComesBackOnTheHitSoAReaderCanOrderByEventTime() throws Exception {
    var id =
        store(
            Map.of(
                "userId", "jordan",
                "memoryType", "semantic",
                "text", "The Rodez office opened in March.",
                "occurredAt", "2001-02-03T04:05:06Z"));
    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.occurredAt").value("2001-02-03T04:05:06Z"))
        .andExpect(jsonPath("$.data.createdAt").exists());
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of("userId", "jordan", "query", "Rodez office", "limit", 3)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].occurredAt").value("2001-02-03T04:05:06Z"));
  }

  @Test
  void aNearDuplicateReturnsTheIdThatWasWrittenAndNamesItsNeighbour() throws Exception {
    var first = "Jordan keeps the budget spreadsheet in the shared drive.";
    String second = null;
    for (int i = 0; second == null; i++) {
      var candidate =
          "Jordan keeps the budget spreadsheet in the shared drive, revision " + i + ".";
      if (Math.floorMod(candidate.hashCode(), 8) == Math.floorMod(first.hashCode(), 8)) {
        second = candidate;
      }
    }
    var firstId = store(Map.of("userId", "jordan", "memoryType", "semantic", "text", first));
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of(
                                    "userId",
                                    "jordan",
                                    "memoryType",
                                    "semantic",
                                    "text",
                                    second)))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.id", not(firstId)))
            .andExpect(jsonPath("$.data.text").value(second))
            .andExpect(jsonPath("$.message", containsString("near duplicate of " + firstId)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var secondId = json.readTree(response).path("data").path("id").asString();
    // both records exist and each is addressable by the id its caller was given
    mvc.perform(get("/api/v1/memories/semantic/" + firstId).param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(first));
    mvc.perform(get("/api/v1/memories/semantic/" + secondId).param("userId", "jordan"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(second));
  }

  /** #64: an exact duplicate writes nothing; the response holds the existing record and says so. */
  @Test
  void anExactDuplicateAnswersWithTheExistingRecordAndSaysNothingWasWritten() throws Exception {
    var text = "Jordan's badge number is 4471.";
    var id = store(Map.of("userId", "jordan", "memoryType", "semantic", "text", text));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of("userId", "jordan", "memoryType", "semantic", "text", text)))))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.id").value(id))
        .andExpect(jsonPath("$.message", containsString("already stored as " + id)));
  }

  /** #65: a text longer than the embedder's window is stored and found, never refused with 400. */
  @Test
  void aTextLongerThanTheEmbeddersWindowIsStoredNotRefused() throws Exception {
    var sentence = "the quarterly budget review moved to thursday afternoon because of travel ";
    var text = sentence.repeat(45) + "and the tail mentions the zanzibar logistics contract";
    assertThat(text.length()).isGreaterThan(2048);
    var id = store(Map.of("userId", "jordan", "memoryType", "semantic", "text", text));
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "userId",
                                "jordan",
                                "query",
                                "zanzibar logistics contract",
                                "limit",
                                5)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[*].id", hasItem(id)));
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.longTextPolicy").value("split-and-pool"))
        .andExpect(jsonPath("$.data.longTextsSplit").value(not("0")));
  }

  @TestConfiguration
  static class ToyEmbedder {

    @Bean
    @org.springframework.context.annotation.Primary
    com.integrallis.memory.api.inference.FactExtractor scriptedFactExtractor() {
      return text -> FACTS.get();
    }

    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          // Refuses over 2,048 characters the way the in-process models refuse over their token
          // window (#65): the server must store such a text, not relay the refusal as a 400.
          if (text.length() > 2048) {
            throw new IllegalArgumentException(
                "sequence of "
                    + text.length()
                    + " tokens exceeds the model's context length of 2048");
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
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String store(Map<String, Object> body) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Authored.body(body))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.id", startsWith("mem-")))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  @Test
  void storeAnswersWithTheEnvelopeAndIdTheHarnessAdapterReads() throws Exception {
    store(
        Map.of(
            "text", "[2026-03-01 10:00:00] Alice moved to Lisbon.",
            "memoryType", "semantic",
            "userId", "benchmark_context_0_musique",
            "topics", java.util.List.of("benchmark", "musique")));
  }

  @Test
  void searchFindsWhatWasStoredAndAcceptsEveryFieldTheAdapterSends() throws Exception {
    store(
        Map.of(
            "text", "The capital of Rodez discussion happened on Tuesday.",
            "memoryType", "semantic",
            "userId", "user-search",
            "namespace", "bench"));

    // The payload the MemoryAgentBench adapter sends (memory-bench/harness/run_memory_bench.py,
    // search()). It stopped sending enableMacroAttention, which no DTO declared and which is now
    // refused as an unknown field (#471).
    var payload =
        json.writeValueAsString(
            Authored.body(
                Map.ofEntries(
                    Map.entry("query", "capital of Rodez"),
                    Map.entry("userId", "user-search"),
                    Map.entry("namespace", "bench"),
                    Map.entry("limit", 10),
                    Map.entry("mode", "HYBRID"),
                    Map.entry("textWeight", 0.7),
                    Map.entry("vectorWeight", 0.3),
                    Map.entry("includeHierarchicalContext", false),
                    Map.entry("includeRaptorLeaves", true),
                    Map.entry("includeRaptorSummaries", true),
                    Map.entry("raptorWeight", 0.4),
                    Map.entry("globalContextMode", false),
                    Map.entry("globalContextMaxLeaves", 30),
                    Map.entry("enableReranking", false))));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].text", containsString("Rodez")));
  }

  @Test
  void searchIsScopedToTheRequestingUser() throws Exception {
    store(
        Map.of(
            "text", "Bob's private note about volcanoes.",
            "memoryType", "semantic",
            "userId", "bob"));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("query", "volcanoes", "userId", "someone-else")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
  }

  @Test
  void typesEndpointAnswersTheHealthCheckWithTheSevenBuiltIns() throws Exception {
    mvc.perform(get("/api/v1/memories/types"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data", hasSize(greaterThanOrEqualTo(7))))
        .andExpect(jsonPath("$.data[*].id", org.hamcrest.Matchers.hasItem("semantic")));
  }

  @Test
  void factLevelStorageLetsALaterClaimSupersedeAnEarlierOne() throws Exception {
    // The conflict-resolution mechanic, end to end: two assertions about the same
    // (subject, predicate) pair, the later one current. Whole-text storage cannot express this —
    // both sentences would be retrieved together with nothing to say which holds.
    var facts = new java.util.ArrayList<com.integrallis.memory.api.inference.FactExtractor.Fact>();
    FACTS.set(
        List.of(
            com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                "roy-rogers", "spouse", "Dale Evans", "Roy Rogers is married to Dale Evans.")));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Roy Rogers is married to Dale Evans.",
                                "memoryType", "semantic",
                                "userId", "cr")))))
        .andExpect(status().isCreated());

    FACTS.set(
        List.of(
            com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                "roy-rogers", "spouse", "John McVie", "Roy Rogers is married to John McVie.")));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Roy Rogers is married to John McVie.",
                                "memoryType", "semantic",
                                "userId", "cr")))))
        .andExpect(status().isCreated());

    FACTS.set(List.of());
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("query", "Roy Rogers married", "userId", "cr")))))
        .andExpect(status().isOk())
        // Only the current claim surfaces; the superseded one is retired, not deleted.
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].text", containsString("John McVie")));
    assertThat(facts).isEmpty(); // guard against an unused-variable warning becoming a lie
  }

  @Test
  void theWalkEndpointChainsClaimsWithoutAModelInTheLoop() throws Exception {
    FACTS.set(
        List.of(
            com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.")));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Igor of Kiev is married to Olga.",
                                "memoryType", "semantic",
                                "userId", "walk")))))
        .andExpect(status().isCreated());
    FACTS.set(
        List.of(
            com.integrallis.memory.api.inference.FactExtractor.Fact.single(
                "olga-of-kiev", "death-place", "Rodez", "Olga of Kiev died in Rodez.")));
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "text", "Olga of Kiev died in Rodez.",
                                "memoryType", "semantic",
                                "userId", "walk")))))
        .andExpect(status().isCreated());
    FACTS.set(List.of());

    mvc.perform(
            post("/api/v1/memories/walk")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of(
                                "userId", "walk",
                                "query",
                                    "In which location did the spouse of Igor of Kiev pass away?",
                                "maxHops", 2)))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.seeds", hasSize(greaterThanOrEqualTo(1))))
        // The chain reaches the answer, and carries the claims that justify it.
        .andExpect(jsonPath("$.data.paths[?(@.hops == 2)].end").value(hasItem("Rodez")));
  }

  @Test
  void maintenanceRunsLifecyclesAndCurationAndSaysWhatItDid() throws Exception {
    store(
        Map.of(
            "text", "Jordan prefers window seats.", "memoryType", "semantic", "userId", "maint"));
    store(
        Map.of(
            "text", "Jordan prefers window seats.  ",
            "memoryType", "semantic",
            "userId", "maint"));

    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Authored.body(Map.of("userId", "maint")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data.lifecycle").exists())
        // #294: the pass also removes expired sessions and says how many staged memories went.
        .andExpect(jsonPath("$.data.sessions.expired").value(0))
        .andExpect(jsonPath("$.data.sessions.stagedDiscarded").value(0))
        .andExpect(jsonPath("$.data.deduplication.examined").exists());
  }

  @Test
  void consolidationWithoutASummarizerSaysSoRatherThanReportingNothing() throws Exception {
    store(Map.of("text", "An old episode.", "memoryType", "episodic", "userId", "maint2"));

    // "Nothing to fold" and "this server cannot fold" are different answers; conflating them
    // would let an operator believe curation ran when it never could.
    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "maint2", "consolidateType", "episodic")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.consolidation.skipped").value("no summarizer configured"));
  }

  /**
   * #277: consolidation folds episodic memories only. Another type is a 400 naming why, before the
   * pass runs anything, summariser or not.
   */
  @Test
  void consolidatingATypeOtherThanEpisodicIsA400() throws Exception {
    store(
        Map.of(
            "text",
            "Jordan is allergic to peanuts.",
            "memoryType",
            "semantic",
            "userId",
            "maint3"));

    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "maint3", "consolidateType", "semantic")))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error", containsString("episodic")));
  }

  /** #511 review: a consolidateType that is not a string is a 400, never a ClassCastException. */
  @Test
  void aConsolidateTypeThatIsNotAStringIsA400() throws Exception {
    mvc.perform(
            post("/api/v1/memories/maintenance")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("userId", "maint4", "consolidateType", 7)))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error", containsString("consolidateType")));
  }

  @Test
  void unknownMemoryTypeIsA400NotA500() throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(
                            Map.of("text", "x", "memoryType", "nonsense", "userId", "u")))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error", containsString("Unknown memory type")));
  }

  @Test
  void deleteRetiresFromSearchButHistoryStaysAnswerable() throws Exception {
    var id =
        store(
            Map.of(
                "text", "Ephemeral fact about quasars.",
                "memoryType", "semantic",
                "userId", "carol"));

    mvc.perform(delete("/api/v1/memories/semantic/" + id).param("userId", "carol"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.message", containsString("history retained")));

    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("query", "quasars", "userId", "carol")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));

    // Divergence from the reference, on purpose: retired is not gone.
    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "carol"))
        .andExpect(status().isOk());
  }

  @Test
  void updateSupersedesTheOldRecordUnderANewId() throws Exception {
    var id =
        store(
            Map.of(
                "text", "Dana works at Initech.",
                "memoryType", "semantic",
                "userId", "dana"));

    var updated =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/v1/memories/semantic/" + id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of(
                                    "text", "Dana works at Initrode now.",
                                    "memoryType", "semantic",
                                    "userId", "dana")))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.message", containsString("superseded " + id)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var newId = json.readTree(updated).path("data").path("id").asString();

    // Search surfaces only the successor.
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Authored.body(Map.of("query", "Dana works", "userId", "dana")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id").value(newId))
        .andExpect(jsonPath("$.data[0].text", containsString("Initrode")));
  }
}
