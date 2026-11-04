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
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.ClaimSubject;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #193: a caller states a claim on {@code POST /api/v1/memories} with {@code subject} and {@code
 * predicate} (and optionally {@code object}). The keys are normalised as the fact extractor's are
 * (the subject trimmed, lowercased and hyphenated; the predicate through the server's {@link
 * PredicateResolver}), and the write runs the ordinary admission path, so supersession, the write
 * policy and segment isolation apply to it exactly as to an extracted fact. A request without them
 * behaves as it did before.
 *
 * <p>The scope's write policy lets only HUMAN supersede, so an AGENT claim that contradicts is
 * written beside the incumbent rather than replacing it (#22).
 */
@SpringBootTest(properties = "memory.server.admission.policy.may-supersede=HUMAN")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClaimsOnCreateHttpTest {

  /** What the scripted extractor returns, and how often it was asked. */
  private static final AtomicReference<List<FactExtractor.Fact>> FACTS =
      new AtomicReference<>(List.of());

  private static final AtomicInteger EXTRACTIONS = new AtomicInteger();

  @TestConfiguration
  static class Toys {
    @Bean
    @Primary
    FactExtractor scriptedFactExtractor() {
      return text -> {
        EXTRACTIONS.incrementAndGet();
        return FACTS.get();
      };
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
  @Autowired private Memory memory;
  @Autowired private PredicateResolver predicates;
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void noExtraction() {
    FACTS.set(List.of());
    EXTRACTIONS.set(0);
  }

  private ResultActions remember(Map<String, Object> fields) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.putAll(fields);
    return mvc.perform(
        post("/api/v1/memories")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)));
  }

  private String idOf(ResultActions result) throws Exception {
    return json.readTree(result.andReturn().getResponse().getContentAsString())
        .path("data")
        .path("id")
        .asString();
  }

  private ResultActions read(String user, String id) throws Exception {
    return mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user));
  }

  @Test
  void aStatedClaimSupersedesAnEarlierClaimOnTheSameKey() throws Exception {
    var old =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-jordan",
                        "text", "Jordan works at Acme.",
                        "subject", "Jordan",
                        "predicate", "employer",
                        "object", "Acme",
                        "occurredAt", "2026-01-01T00:00:00Z"))
                .andExpect(status().isCreated()));
    var current =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-jordan",
                        "text", "Jordan now works at Globex.",
                        "subject", "jordan",
                        "predicate", "employer",
                        "object", "Globex",
                        "occurredAt", "2026-06-01T00:00:00Z"))
                .andExpect(status().isCreated()));

    read("cl-jordan", old)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata.supersededBy", is(current)));
    read("cl-jordan", current)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata.supersedes", is(old)))
        .andExpect(jsonPath("$.data.metadata.object", is("Globex")));
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", "cl-jordan", "query", "Jordan works", "limit", 10))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(1)))
        .andExpect(jsonPath("$.data[0].id", is(current)));
  }

  @Test
  void theKeysAreNormalisedAsTheExtractorNormalisesThem() throws Exception {
    var id =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-norm",
                        "text", "Roy Rogers is married to Dale Evans.",
                        "subject", "  Roy   Rogers ",
                        "predicate", "Is Married To"))
                .andExpect(status().isCreated()));

    read("cl-norm", id)
        .andExpect(jsonPath("$.data.metadata.subject", is("roy-rogers")))
        .andExpect(jsonPath("$.data.metadata.predicate", is(predicates.resolve("Is Married To"))));
  }

  @Test
  void aStatedAndAnExtractedClaimOnOneFactShareAKeyAndSupersedeEachOther() throws Exception {
    // The extracted fact is keyed as LlmFactExtractor keys a model's line: the subject by
    // ClaimSubject.key, the predicate by the server's PredicateResolver bean.
    FACTS.set(
        List.of(
            new FactExtractor.Fact(
                ClaimSubject.key("Roy Rogers"),
                predicates.resolve("married to"),
                "Dale Evans",
                "Roy Rogers is married to Dale Evans.",
                true)));
    var extracted =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-mixed",
                        "text", "Roy Rogers is married to Dale Evans.",
                        "occurredAt", "2026-01-01T00:00:00Z"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message", containsString("Stored 1 facts"))));
    FACTS.set(List.of());

    // The same fact stated by a client, spelled as a person would.
    var stated =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-mixed",
                        "text", "Roy Rogers is married to John McVie.",
                        "subject", "Roy Rogers",
                        "predicate", "Married To",
                        "object", "John McVie",
                        "occurredAt", "2026-06-01T00:00:00Z"))
                .andExpect(status().isCreated()));

    read("cl-mixed", extracted).andExpect(jsonPath("$.data.metadata.supersededBy", is(stated)));
    read("cl-mixed", stated)
        .andExpect(jsonPath("$.data.metadata.subject", is(ClaimSubject.key("Roy Rogers"))))
        .andExpect(jsonPath("$.data.metadata.predicate", is(predicates.resolve("married to"))));

    // And the other way round: an extracted correction supersedes a stated claim.
    var statedFirst =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-mixed2",
                        "text", "The Lisbon office is on Rua Augusta.",
                        "subject", "Lisbon Office",
                        "predicate", "Located In",
                        "occurredAt", "2026-01-01T00:00:00Z"))
                .andExpect(status().isCreated()));
    FACTS.set(
        List.of(
            new FactExtractor.Fact(
                ClaimSubject.key("lisbon office"),
                predicates.resolve("located in"),
                "Avenida da Liberdade",
                "The Lisbon office is on Avenida da Liberdade.",
                true)));
    var extractedLater =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-mixed2",
                        "text", "The Lisbon office moved to Avenida da Liberdade.",
                        "occurredAt", "2026-06-01T00:00:00Z"))
                .andExpect(status().isCreated()));
    read("cl-mixed2", statedFirst)
        .andExpect(jsonPath("$.data.metadata.supersededBy", is(extractedLater)));
  }

  @Test
  void aClaimIsWrittenWholeAndIsNotSplitByTheExtractor() throws Exception {
    FACTS.set(
        List.of(
            FactExtractor.Fact.single("someone", "other", "x", "Something the model made up.")));

    var id =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-whole",
                        "text", "Avery's manager is Sam.",
                        "subject", "avery",
                        "predicate", "manager"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.text", is("Avery's manager is Sam."))));

    assertThat(EXTRACTIONS.get()).isZero();
    read("cl-whole", id).andExpect(jsonPath("$.data.metadata.subject", is("avery")));
  }

  @Test
  void withoutClaimFieldsAWriteBehavesExactlyAsBefore() throws Exception {
    var first =
        idOf(
            remember(Map.of("userId", "cl-plain", "text", "The office is on the third floor."))
                .andExpect(status().isCreated()));
    var second =
        idOf(
            remember(Map.of("userId", "cl-plain", "text", "The office is on the fifth floor."))
                .andExpect(status().isCreated()));

    // No keys written, nothing superseded, and extraction asked exactly as it was before.
    read("cl-plain", first)
        .andExpect(jsonPath("$.data.metadata.subject").doesNotExist())
        .andExpect(jsonPath("$.data.metadata.predicate").doesNotExist())
        .andExpect(jsonPath("$.data.metadata.object").doesNotExist())
        .andExpect(jsonPath("$.data.metadata.supersededBy").doesNotExist());
    read("cl-plain", second).andExpect(jsonPath("$.data.metadata.supersedes").doesNotExist());
    assertThat(EXTRACTIONS.get()).isEqualTo(2);

    // ... and extracted facts still carry the extractor's keys when no claim is stated.
    FACTS.set(
        List.of(FactExtractor.Fact.single("office", "floor", "5", "The office is on floor 5.")));
    remember(Map.of("userId", "cl-plain", "text", "Office on 5."))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.message", containsString("Stored 1 facts")))
        .andExpect(jsonPath("$.data.metadata.subject", is("office")));
  }

  @Test
  void aClaimNeedsBothKeysAndNeitherMayBeBlank() throws Exception {
    remember(Map.of("userId", "cl-bad", "text", "Half a claim.", "subject", "jordan"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("subject and predicate")));
    remember(Map.of("userId", "cl-bad", "text", "Half a claim.", "predicate", "employer"))
        .andExpect(status().isBadRequest());
    remember(
            Map.of("userId", "cl-bad", "text", "Blank subject.", "subject", "  ", "predicate", "x"))
        .andExpect(status().isBadRequest());
    remember(
            Map.of(
                "userId", "cl-bad", "text", "Blank predicate.", "subject", "j", "predicate", " "))
        .andExpect(status().isBadRequest());
    remember(Map.of("userId", "cl-bad", "text", "An object alone.", "object", "Acme"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("object")));
    // Refused before anything ran: nothing was written and the extractor was never asked.
    assertThat(
            memory.since(
                Principal.user("cl-bad", "default"),
                MemoryScope.of("default", "cl-bad"),
                Instant.MIN))
        .isEmpty();
    assertThat(EXTRACTIONS.get()).isZero();
  }

  @Test
  void cardinalityIsTheVocabularysAndAPerClaimFlagIsRefused() throws Exception {
    // Admission reads cardinality only from the declared vocabulary (MemoryStore#isMultiValued);
    // a request flag would be accepted and ignored, which is worse than refused.
    remember(
            Map.of(
                "userId", "cl-card",
                "text", "Jordan speaks French.",
                "subject", "jordan",
                "predicate", "language",
                "singleValued", false))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("vocabulary")));
  }

  @Test
  void theWritePolicyJudgesAClaimAsItJudgesAnyWrite() throws Exception {
    var incumbent =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-policy",
                        "text", "The release train leaves on Thursdays.",
                        "subject", "release-train",
                        "predicate", "day"))
                .andExpect(status().isCreated()));

    // AGENT may admit here but not supersede: written beside the incumbent, which stays open.
    remember(
            Map.of(
                "userId", "cl-policy",
                "authority", "AGENT",
                "text", "The release train leaves on Tuesdays.",
                "subject", "release-train",
                "predicate", "day"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.message", containsString("did not supersede " + incumbent)));
    read("cl-policy", incumbent).andExpect(jsonPath("$.data.metadata.supersededBy").doesNotExist());

    // And a claim with no authority is refused before anything runs, as every write is.
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("userId", "cl-policy");
    body.put("text", "No authority.");
    body.put("subject", "release-train");
    body.put("predicate", "day");
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aClaimNeverReachesIntoAnotherUsersOrTenantsSegment() throws Exception {
    var alices =
        idOf(
            remember(
                    Map.of(
                        "userId", "cl-alice",
                        "text", "Alice's desk is by the window.",
                        "subject", "desk",
                        "predicate", "location"))
                .andExpect(status().isCreated()));
    remember(
            Map.of(
                "userId", "cl-bob",
                "text", "The desk is by the door.",
                "subject", "desk",
                "predicate", "location"))
        .andExpect(status().isCreated());
    remember(
            Map.of(
                "userId", "cl-alice",
                "namespace", "globex",
                "text", "The desk is in the basement.",
                "subject", "desk",
                "predicate", "location"))
        .andExpect(status().isCreated());

    read("cl-alice", alices)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.metadata.supersededBy").doesNotExist());
  }
}
