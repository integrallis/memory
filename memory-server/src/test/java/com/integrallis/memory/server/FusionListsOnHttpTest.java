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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code memory.server.retrieval.temporal-window} (#68) and {@code entity-boost} (#71) on, through
 * the server: /api/v1/config reports both, the March memory that names Marco overtakes the memory
 * nearer by meaning, and a search with {@code explain: true} reports each signal's rank and score
 * per result. The off arm is {@link FusionListsOffHttpTest}.
 */
@SpringBootTest(
    properties = {
      FusionListsFixture.MODE,
      FusionListsFixture.NO_RECENCY,
      "memory.server.retrieval.temporal-window=true",
      "memory.server.retrieval.entity-boost=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FusionListsOnHttpTest {

  @TestConfiguration
  static class Vectors {
    @Bean
    Embedder embedder() {
      return FusionListsFixture.embedder();
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  @Test
  void configReportsBothSwitchesOn() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.temporalWindow").value("true"))
        .andExpect(jsonPath("$.data.entityBoost").value("true"))
        .andExpect(
            jsonPath("$.data.retrieval", Matchers.containsString(" temporalWindow entityBoost")));
  }

  @Test
  void theMarchMemoryLeadsAndExplainReportsEachSignal() throws Exception {
    FusionListsFixture.remember(mvc, json, "on-dana");
    var plain = FusionListsFixture.search(mvc, json, "on-dana", null);
    assertThat(FusionListsFixture.texts(plain))
        .containsExactly(FusionListsFixture.MARCH, FusionListsFixture.NEAR);
    assertThat(plain.get(0).has("explain")).as("explain is absent unless asked for").isFalse();

    var explained = FusionListsFixture.search(mvc, json, "on-dana", true);
    assertThat(FusionListsFixture.texts(explained)).isEqualTo(FusionListsFixture.texts(plain));
    var hits = FusionListsFixture.byText(explained);
    var march = hits.get(FusionListsFixture.MARCH).path("explain");
    assertThat(march.path("window").asString())
        .isEqualTo("2026-03-01T00:00:00Z/2026-04-01T00:00:00Z");
    var signals = march.path("signals");
    assertThat(signals.propertyNames())
        .containsExactly("semantic", "temporalWindow", "entity", "fusion");
    assertThat(signals.path("semantic").path("rank").asInt()).isEqualTo(2);
    assertThat(signals.path("temporalWindow").path("rank").asInt()).isEqualTo(1);
    assertThat(signals.path("entity").path("rank").asInt()).isEqualTo(1);
    assertThat(signals.path("entity").path("score").asDouble()).isEqualTo(0.5);
    assertThat(signals.path("fusion").path("rank").asInt()).isEqualTo(1);
    var near = hits.get(FusionListsFixture.NEAR).path("explain").path("signals");
    assertThat(near.propertyNames()).containsExactly("semantic", "fusion");
    assertThat(near.path("fusion").path("rank").asInt()).isEqualTo(2);
  }
}
