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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.jayway.jsonpath.JsonPath;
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
 * Review of PR #477 (#462): piiSensitivity is documented as "present exactly when a finding raised
 * the record's level" (SecuredMemoryStore.PII_SENSITIVITY_METADATA_KEY). The REST update copies the
 * old version's metadata wholesale (MemoryApiController.updateMemory: new
 * HashMap<>(old.metadata())) while the replacement starts at the default sensitivity, so an update
 * that removes the phone number yields an INTERNAL record still claiming "INTERNAL->CONFIDENTIAL
 * (PHONE)" and pii=PHONE.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PiiStaleOnUpdateHttpTest {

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
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void anUpdateThatRemovesThePhoneDoesNotKeepTheRaiseNote() throws Exception {
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId", "pii-upd",
                                "memoryType", "semantic",
                                "text", "Dana's mobile is 415-555-0192.",
                                "authority", "HUMAN"))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.metadata.piiSensitivity").exists())
            .andReturn();
    String id = JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");

    mvc.perform(
            put("/api/v1/memories/semantic/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "userId", "pii-upd",
                            "memoryType", "semantic",
                            "text", "Dana prefers email now.",
                            "authority", "HUMAN"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value("Dana prefers email now."))
        .andExpect(jsonPath("$.data.metadata.piiSensitivity").doesNotExist())
        .andExpect(jsonPath("$.data.metadata.pii").doesNotExist());
  }
}
