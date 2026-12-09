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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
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
 * than three trusted ones returns floor(0.5 x 4) = 2 untrusted and 2 trusted. The result is filled
 * place by place, place n admitting an untrusted memory only while the first n places hold at most
 * floor(0.5 x n), so the first place goes to the best trusted memory, refilled from below the four
 * the quota-off search returns. Only the four returned records record the read. Pages of one search
 * partition its results (review of #691). The off arm is {@link TrustQuotaOffHttpTest}.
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
  @Autowired private Memory memory;

  @Test
  void configReportsTheQuota() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.trustQuota").value("0.5"));
  }

  @Test
  void aSearchHoldsUntrustedHitsToTheQuotaAndBackfillsWithTrustedOnes() throws Exception {
    var user = "quota-on";
    TrustQuotaFixture.remember(mvc, json, user);
    var hits = TrustQuotaFixture.search(mvc, json, user, 4, true);
    assertThat(hits.stream().map(h -> h[0]))
        .as("place n admits an untrusted memory only within floor(0.5 x n); refilled from below k")
        .containsExactly(
            TrustQuotaFixture.TRUSTED.get(0),
            TrustQuotaFixture.UNTRUSTED.get(0),
            TrustQuotaFixture.TRUSTED.get(1),
            TrustQuotaFixture.UNTRUSTED.get(1));
    assertThat(hits.stream().map(h -> h[1].equals("UNTRUSTED")))
        .containsExactly(false, true, false, true);

    var scope = MemoryScope.of("default", user);
    var returned = hits.stream().map(h -> h[2]).collect(java.util.stream.Collectors.toSet());
    var stored = memory.engine().records(scope);
    assertThat(stored).hasSize(6);
    for (var record : stored) {
      assertThat(record.accessCount())
          .as("%s: %s", record.content(), returned.contains(record.id()) ? "returned" : "not")
          .isEqualTo(returned.contains(record.id()) ? 1 : 0);
    }
  }

  @Test
  void pagesOfOneSearchPartitionItsResults() throws Exception {
    var user = "quota-pages";
    TrustQuotaFixture.remember(mvc, json, user);
    var whole =
        TrustQuotaFixture.search(mvc, json, user, 0, 6, false).stream().map(h -> h[0]).toList();
    assertThat(whole).hasSize(6).doesNotHaveDuplicates();
    var paged = new java.util.ArrayList<String>();
    for (var offset = 0; offset < 6; offset += 2) {
      TrustQuotaFixture.search(mvc, json, user, offset, 2, false).forEach(h -> paged.add(h[0]));
    }
    assertThat(paged).isEqualTo(whole);
  }
}
