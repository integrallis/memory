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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.HashMap;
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
 * #30 on a running server: every trigger setting changes its {@code /config} line, each trigger
 * fires once per condition met through the REST surface, {@code /config} reports the last run's
 * proposal id, and the manual trigger returns a proposal that is retrievable by that id. The
 * defaults (every trigger off, nothing fired) are asserted in {@link ConfigEndpointTest}.
 *
 * <p>The schedule is set here so its line is reported; its firing is driven by a test clock and
 * ticker in {@code DreamCadenceTest} and {@code MemoryDreamingTest}, because an hour of wall clock
 * is not a unit test.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.dreaming.trigger.every-turns=3",
      "memory.server.dreaming.trigger.every-admissions=2",
      "memory.server.dreaming.trigger.on-session-end=true",
      "memory.server.dreaming.trigger.schedule=PT1H"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DreamingTriggersHttpTest {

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
  @Autowired private ObjectMapper json;

  @Test
  void everyTriggerSettingChangesItsConfigLine() throws Exception {
    var config = config();
    // The defaults are off/off/false/off (ConfigEndpointTest); each line here moved.
    assertThat(config.get("dreaming.trigger.every-turns")).isEqualTo("3");
    assertThat(config.get("dreaming.trigger.every-admissions")).isEqualTo("2");
    assertThat(config.get("dreaming.trigger.on-session-end")).isEqualTo("true");
    assertThat(config.get("dreaming.trigger.schedule")).isEqualTo("PT1H");
    assertThat(config.get("dreaming.triggers"))
        .isEqualTo("every-turns=3 every-admissions=2 on-session-end schedule=PT1H");
    assertThat(config.get("dreaming.dream")).isEqualTo("identity (default)");
    // #230: the schedule's next due instant is reported, and the counters say they are per process.
    assertThat(java.time.Instant.parse(config.get("dreaming.nextDue"))).isNotNull();
    assertThat(config.get("dreaming.countersSince"))
        .isEqualTo("start (dreaming.fired.*, dreaming.runs, dreaming.lastRunAt)");
  }

  @Test
  void turnsFireOnceEveryThirdAppendAndConfigNamesTheProposal() throws Exception {
    var before = config();
    append("u-turns", "s1", "one");
    append("u-turns", "s1", "two");
    assertThat(delta(before, config(), "dreaming.fired.turns")).isZero();
    append("u-turns", "s1", "three");
    var after = config();
    assertThat(delta(before, after, "dreaming.fired.turns")).isEqualTo(1);
    assertThat(after.get("dreaming.lastCause")).isEqualTo("turns");
    var id = after.get("dreaming.lastProposal");
    assertThat(id).hasSize(64);
    // The proposal is retrievable by the id /config reports, for its own segment only.
    var proposal = read(get("/api/v1/dreaming/proposals/" + id).param("userId", "u-turns"));
    assertThat(proposal.path("identity").asBoolean()).isTrue();
    assertThat(proposal.path("transcripts").asInt()).isEqualTo(1);
    assertThat(proposal.path("json").asString()).contains("\"stages\":[\"identity\"]");
    mvc.perform(get("/api/v1/dreaming/proposals/" + id).param("userId", "someone-else"))
        .andExpect(status().isNotFound());
  }

  @Test
  void admissionsFireOnceEverySecondStoredMemory() throws Exception {
    var before = config();
    store("u-admit", "The first note.");
    assertThat(delta(before, config(), "dreaming.fired.admissions")).isZero();
    store("u-admit", "The second note.");
    var after = config();
    assertThat(delta(before, after, "dreaming.fired.admissions")).isEqualTo(1);
    assertThat(after.get("dreaming.lastCause")).isEqualTo("admissions");
    store("u-admit", "The third note.");
    assertThat(delta(before, config(), "dreaming.fired.admissions")).isEqualTo(1);
  }

  @Test
  void clearingALiveSessionFiresOnceAndClearingItAgainDoesNot() throws Exception {
    append("u-end", "s9", "goodbye");
    var before = config();
    mvc.perform(delete("/api/v1/sessions/s9").param("userId", "u-end")).andExpect(status().isOk());
    var after = config();
    assertThat(delta(before, after, "dreaming.fired.session-end")).isEqualTo(1);
    assertThat(after.get("dreaming.lastCause")).isEqualTo("session-end");
    mvc.perform(delete("/api/v1/sessions/s9").param("userId", "u-end")).andExpect(status().isOk());
    assertThat(delta(before, config(), "dreaming.fired.session-end")).isEqualTo(1);
  }

  @Test
  void theManualTriggerRunsNowAndItsProposalIsTheLastOne() throws Exception {
    var before = config();
    var run = read(post("/api/v1/dreaming/run").param("userId", "u-manual"));
    var id = run.path("id").asString();
    assertThat(run.path("identity").asBoolean()).isTrue();
    assertThat(run.path("stages").get(0).asString()).isEqualTo("identity");
    var after = config();
    assertThat(delta(before, after, "dreaming.fired.manual")).isEqualTo(1);
    assertThat(after.get("dreaming.lastProposal")).isEqualTo(id);
    assertThat(after.get("dreaming.lastCause")).isEqualTo("manual");
    assertThat(after.get("dreaming.failures")).isEqualTo("0");
    var kept = read(get("/api/v1/dreaming/proposals/" + id).param("userId", "u-manual"));
    assertThat(kept.path("id").asString()).isEqualTo(id);
  }

  // ------------------------------------------------------------------

  private void append(String user, String session, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  private void store(String user, String text) throws Exception {
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId",
                            user,
                            "text",
                            text,
                            "memoryType",
                            "semantic",
                            "authority",
                            "AGENT"))))
        .andExpect(status().isCreated());
  }

  private tools.jackson.databind.JsonNode read(
      org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
    var body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data");
  }

  private static long delta(Map<String, String> before, Map<String, String> after, String key) {
    return Long.parseLong(after.get(key)) - Long.parseLong(before.get(key));
  }

  private Map<String, String> config() throws Exception {
    var data = read(get("/api/v1/config"));
    var out = new HashMap<String, String>();
    data.propertyNames().forEach(name -> out.put(name, data.path(name).asString()));
    return out;
  }
}
