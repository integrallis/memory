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
 * {@code memory.server.retrieval.trust-quota=0.5} (#390), through the server: /api/v1/config
 * reports it, and an HTTP search for four results over three untrusted memories nearer by meaning
 * returns at most two of them (floor(0.5 x 4)), the two highest ranked, with the trusted memory
 * kept. The off arm is {@link TrustQuotaOffHttpTest}.
 */
@SpringBootTest(
    properties = {
      TrustQuotaFixture.MODE,
      TrustQuotaFixture.NO_RECENCY,
      TrustQuotaFixture.UNTRUSTED_SOURCE,
      "memory.server.retrieval.trust-quota=0.5"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrustQuotaOnHttpTest {

  @TestConfiguration
  static class Vectors {
    @Bean
    Embedder embedder() {
      return TrustQuotaFixture.embedder();
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  @Test
  void configReportsTheQuota() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.trustQuota").value("0.5"));
  }

  @Test
  void aSearchHoldsUntrustedHitsToTheQuota() throws Exception {
    TrustQuotaFixture.remember(mvc, json, "quota-on");
    var hits = TrustQuotaFixture.search(mvc, json, "quota-on", 4);
    var untrusted = hits.stream().filter(h -> h[1].equals("UNTRUSTED")).map(h -> h[0]).toList();
    assertThat(untrusted)
        .as("floor(0.5 x 4) untrusted, the two ranked highest")
        .containsExactly(TrustQuotaFixture.UNTRUSTED.get(0), TrustQuotaFixture.UNTRUSTED.get(1));
    assertThat(hits.stream().map(h -> h[0]))
        .as("the trusted memory the third untrusted one displaced is kept")
        .contains(TrustQuotaFixture.TRUSTED.get(0));
    assertThat(hits)
        .as("recall does not fetch deeper to refill the dropped slot; application.yml says so")
        .hasSize(3);
  }
}
