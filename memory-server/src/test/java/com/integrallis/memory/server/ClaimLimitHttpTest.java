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

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import java.util.UUID;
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
 * The per-record claim limit (#503) through the server: {@code memory.server.claims.max-per-record}
 * bounds how many invalidation claims one record holds. The claim that would take a record past it
 * is refused with 409 and a message naming the limit, the record keeps the claims it had, and
 * {@code /api/v1/config} reports the limit and how many claims it refused. A DELETE of a memory
 * already retracted lands nothing (#612), so no REST route grows one record's claims; the test
 * gives a record its claims through the engine, as a library caller does (scheduled expiries, each
 * closing earlier than the last), and the DELETE's retraction is then the claim past the limit.
 */
@SpringBootTest(properties = "memory.server.claims.max-per-record=3")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClaimLimitHttpTest {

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

  private static String store(MockMvc mvc, String user, String text) throws Exception {
    var body = Map.of("userId", user, "memoryType", "semantic", "text", text, "authority", "HUMAN");
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return new ObjectMapper().readTree(response).path("data").path("id").asString();
  }

  @Autowired private MockMvc mvc;

  @Test
  void theClaimPastTheLimitIsA409TheRecordKeepsItsClaimsAndConfigCountsTheRefusal()
      throws Exception {
    var user = "claims-" + UUID.randomUUID();
    var id = store(mvc, user, "Jordan's badge number is 4471.");
    var refusedBefore = refusals(mvc);

    scheduleExpiries(user, id, 3);
    mvc.perform(get("/api/v1/records/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations.length()").value(3));

    mvc.perform(delete("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value(containsString("claim limit")))
        .andExpect(jsonPath("$.error").value(containsString("3")))
        .andExpect(
            jsonPath("$.error").value(containsString("memory.server.claims.max-per-record")));

    mvc.perform(get("/api/v1/records/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations.length()").value(3));

    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.claimsMaxPerRecord").value("3"))
        .andExpect(jsonPath("$.data.claimLimitRefusals").value(String.valueOf(refusedBefore + 1)));
  }

  @Test
  void everyRefusalIsCounted() throws Exception {
    var user = "claims-" + UUID.randomUUID();
    var id = store(mvc, user, "Jordan's locker is 12.");
    var refusedBefore = refusals(mvc);
    scheduleExpiries(user, id, 3);
    for (var i = 0; i < 4; i++) {
      mvc.perform(delete("/api/v1/memories/semantic/" + id).param("userId", user))
          .andExpect(status().isConflict());
    }
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.claimLimitRefusals").value(String.valueOf(refusedBefore + 4)));
  }

  @Test
  void aRecordUnderTheLimitIsUntouchedByIt() throws Exception {
    var user = "claims-" + UUID.randomUUID();
    var id = store(mvc, user, "Jordan's desk is on floor three.");
    var refusedBefore = refusals(mvc);
    mvc.perform(delete("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(status().isOk());
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.claimLimitRefusals").value(String.valueOf(refusedBefore)));
  }

  @Test
  void aRetriedDeleteOfARetractedMemoryLandsNothing() throws Exception {
    // #612: before, each retry landed one more RETRACTED claim, and the fourth was a 409 here.
    var user = "claims-" + UUID.randomUUID();
    var id = store(mvc, user, "Jordan's parking spot is 9.");
    var refusedBefore = refusals(mvc);
    for (var i = 0; i < 6; i++) {
      mvc.perform(delete("/api/v1/memories/semantic/" + id).param("userId", user))
          .andExpect(status().isOk());
    }
    mvc.perform(get("/api/v1/records/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.invalidations.length()").value(1));
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.claimLimitRefusals").value(String.valueOf(refusedBefore)));
  }

  @Autowired private com.integrallis.memory.facade.Memory memory;

  /**
   * Lands {@code n} scheduled expiries on the record through the engine: each closes it a day
   * earlier than the last, a week or more ahead, so each changes an answer and the record stays
   * current for the DELETE that follows.
   */
  private void scheduleExpiries(String user, String id, int n) {
    var scope = com.integrallis.memory.api.model.MemoryScope.of("default", user);
    var now = java.time.Instant.now();
    for (var i = 0; i < n; i++) {
      var at = now.plus(java.time.Duration.ofDays(30L - i));
      memory
          .engine()
          .invalidate(
              scope,
              id,
              com.integrallis.memory.api.temporal.InvalidationClaim.of(
                  at,
                  com.integrallis.memory.api.temporal.InvalidationReason.EXPIRED,
                  "schedule",
                  now.plusMillis(i)));
    }
  }

  private static long refusals(MockMvc mvc) throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    var value = new ObjectMapper().readTree(body).path("data").path("claimLimitRefusals");
    return value.isMissingNode() ? 0 : Long.parseLong(value.asString());
  }
}
