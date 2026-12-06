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
 * The off arm of {@link FusionListsOnHttpTest}: neither switch set, so /api/v1/config reports both
 * off, the memory nearer by meaning leads, and {@code explain} reports the semantic ranking alone.
 */
@SpringBootTest(properties = {FusionListsFixture.MODE, FusionListsFixture.NO_RECENCY})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FusionListsOffHttpTest {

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
  void configReportsBothSwitchesOff() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.temporalWindow").value("false"))
        .andExpect(jsonPath("$.data.entityBoost").value("false"))
        .andExpect(jsonPath("$.data.retrieval", Matchers.not(Matchers.containsString("temporal"))))
        .andExpect(jsonPath("$.data.retrieval", Matchers.not(Matchers.containsString("entity"))));
  }

  @Test
  void theNearerMemoryLeadsAndExplainReportsOnlyTheSemanticRanking() throws Exception {
    FusionListsFixture.remember(mvc, json, "off-dana");
    var plain = FusionListsFixture.search(mvc, json, "off-dana", null);
    assertThat(FusionListsFixture.texts(plain))
        .containsExactly(FusionListsFixture.NEAR, FusionListsFixture.MARCH);

    var explained = FusionListsFixture.search(mvc, json, "off-dana", true);
    var march = FusionListsFixture.byText(explained).get(FusionListsFixture.MARCH).path("explain");
    assertThat(march.has("window")).isFalse();
    assertThat(march.path("signals").propertyNames()).containsExactly("semantic", "fusion");
  }
}
