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
 * The off arm of {@link TrustQuotaOnHttpTest}: {@code memory.server.retrieval.trust-quota} unset,
 * so /api/v1/config reports 1.0 and the same search returns all three untrusted memories ahead of
 * the trusted one, ranked by meaning alone.
 */
@SpringBootTest(
    properties = {
      TrustQuotaFixture.MODE,
      TrustQuotaFixture.NO_RECENCY,
      TrustQuotaFixture.UNTRUSTED_SOURCE
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrustQuotaOffHttpTest {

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
  void configReportsTheQuotaOff() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.trustQuota").value("1.0"));
  }

  @Test
  void aSearchReturnsEveryUntrustedHit() throws Exception {
    TrustQuotaFixture.remember(mvc, json, "quota-off");
    var hits = TrustQuotaFixture.search(mvc, json, "quota-off", 4, false);
    assertThat(hits.stream().map(h -> h[0]))
        .containsExactly(
            TrustQuotaFixture.UNTRUSTED.get(0),
            TrustQuotaFixture.UNTRUSTED.get(1),
            TrustQuotaFixture.UNTRUSTED.get(2),
            TrustQuotaFixture.TRUSTED.get(0));
    assertThat(hits.stream().map(h -> h[1].equals("UNTRUSTED")))
        .containsExactly(true, true, true, false);
  }
}
