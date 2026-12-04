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
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The attachments a caller is shown are its own (#489 review). Before, {@code GET
 * /api/v1/attachments} and the answer to {@code POST /api/v1/attachments} printed {@code
 * Attachments.describe()}: every attachment of every tenant, who is attached to what and how, with
 * no principal check, so one tenant's caller learned another tenant's principals and segments.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AttachmentScopeHttpTest {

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

  private void attach(String user, String tenant, String scope) throws Exception {
    mvc.perform(
            post("/api/v1/attachments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"%s\",\"namespace\":\"%s\",\"scope\":\"%s\",\"mode\":\"READ_ONLY\"}"
                        .formatted(user, tenant, scope)))
        .andExpect(status().isOk())
        .andExpect(content().string(not(containsString("initech-secret-ops"))));
  }

  @Test
  void aCallerIsShownItsOwnAttachmentsAndNoOtherTenants() throws Exception {
    mvc.perform(
            post("/api/v1/attachments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"initech-secret-ops\",\"namespace\":\"initech\","
                        + "\"scope\":\"initech-payroll\",\"mode\":\"READ_ONLY\"}"))
        .andExpect(status().isOk());
    // The answer to another tenant's attach does not list initech's.
    attach("gil", "globex", "gil");

    mvc.perform(get("/api/v1/attachments").param("userId", "gil").param("namespace", "globex"))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("globex/gil -> globex/gil: READ_ONLY")))
        .andExpect(content().string(not(containsString("initech"))));
  }

  /**
   * Owner decision on #489: {@code /api/v1/config} reports how many attachments the server holds,
   * never who is attached to what.
   */
  @Test
  void theConfigurationReportCountsAttachmentsAndNamesNone() throws Exception {
    mvc.perform(
            post("/api/v1/attachments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\"initech-auditor\",\"namespace\":\"initech\","
                        + "\"scope\":\"initech-ledger\",\"mode\":\"READ_ONLY\"}"))
        .andExpect(status().isOk());

    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                "$.data.attachments", org.hamcrest.Matchers.matchesPattern("[0-9]+")))
        .andExpect(content().string(not(containsString("initech"))));
  }

  @Test
  void aListingNamingNoCallerIsRefused() throws Exception {
    mvc.perform(get("/api/v1/attachments")).andExpect(status().isBadRequest());
  }
}
