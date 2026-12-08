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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.facade.Memory;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #266: a fact cites the text it was extracted from by {@code sourceId}, and forgetting that source
 * reaches the fact through the derived-source cascade (#267) exactly as a {@code derivedFrom}
 * citation does. Through the server: facts stored by {@code POST /api/v1/memories} with the source
 * layer on, the source forgotten by {@code POST /api/v1/memories/forget/preview} and {@code apply}.
 */
abstract class SourceCitationCascadeHttpTestBase {

  static final String USER = "jordan";
  static final String TEXT = "Jordan prefers window seats.";
  static final MemoryScope SCOPE = MemoryScope.of("default", USER);
  static final Principal WHO = Principal.user(USER, "default");

  @TestConfiguration
  static class Scripted {
    @Bean
    @Primary
    FactExtractor scriptedFactExtractor() {
      return text ->
          List.of(FactExtractor.Fact.single("jordan", "seat-preference", "window", TEXT));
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

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired Memory memory;

  /** Stores {@link #TEXT}; answers the fact's id. */
  String storeFact() throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Authored.body(
                                Map.of("text", TEXT, "memoryType", "semantic", "userId", USER)))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  /** Forgets every {@code source} record of the user through the two-step forget routes. */
  void forgetSources() throws Exception {
    var preview =
        mvc.perform(
                post("/api/v1/memories/forget/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", USER, "type", "source"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var previewId = json.readTree(preview).path("data").path("previewId").asString();
    mvc.perform(
            post("/api/v1/memories/forget/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", USER, "previewId", previewId, "authority", "HUMAN"))))
        .andExpect(status().isOk());
  }

  /** The stored version of {@code id}, whatever its state. */
  MemoryRecord stored(String id) {
    return memory.engine().get(SCOPE, id).orElseThrow();
  }

  /** The fact's source id, after checking the fact cites it by {@code sourceId} alone. */
  String sourceOf(String factId) {
    var fact = stored(factId);
    var sourceId = fact.metadata().get(SourceLayer.SOURCE_ID_KEY);
    assertThat(sourceId).isNotBlank();
    // The citation is the source layer's own form, not derivedFrom: that is the case under test.
    assertThat(fact.metadata()).doesNotContainKey(Derivation.DERIVED_FROM_KEY);
    assertThat(stored(sourceId).typeId()).isEqualTo(SourceLayer.TYPE_ID);
    return sourceId;
  }

  static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  static List<InvalidationReason> reasons(MemoryRecord record) {
    return record.validity().invalidations().stream().map(c -> c.reason()).toList();
  }
}
