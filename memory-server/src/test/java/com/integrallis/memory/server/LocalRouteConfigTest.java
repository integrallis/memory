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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A stage configured with {@code modeljars:<coordinate>} is served by the local model and {@code
 * /api/v1/config} says so (#134): the coordinate that answered, the route it answered on, and the
 * calls it served, all read off the serving bean. The model is a stub, so no weights load and no
 * hosted endpoint is called; the hosted extractor is never constructed.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=" + LocalRouteConfigTest.COORDINATE
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LocalRouteConfigTest {

  static final String COORDINATE = "modeljars:org.example:stub-chat:1.0.0";

  static final List<String> OPENED = new ArrayList<>();

  @TestConfiguration
  static class Stubs {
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

    @Bean
    @Primary
    LocalModels stubLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          OPENED.add(configured);
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String route() {
              return "modeljars/stub-backend template=stub-template";
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              return "Ada | employer | one | Initech | Ada works at Initech.";
            }
          };
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void theLocalExtractorAnswersAndConfigReportsItsCoordinateAndRoute() throws Exception {
    assertThat(OPENED).containsExactly(COORDINATE);

    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"text\":\"Ada works at Initech.\",\"memoryType\":\"semantic\","
                        + "\"userId\":\"u\",\"authority\":\"AGENT\"}"))
        .andExpect(status().isCreated());

    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.facts", is("true")))
        .andExpect(jsonPath("$.data.factsModel", is(COORDINATE)))
        .andExpect(jsonPath("$.data.factsModelResolved", is(COORDINATE)))
        .andExpect(
            jsonPath("$.data.factsRoute", is("modeljars/stub-backend template=stub-template")))
        .andExpect(jsonPath("$.data.factsCalls", is("1")))
        .andExpect(jsonPath("$.data.factsCallFailures", is("0")))
        // a local model has no vendor response to disagree with its pin
        .andExpect(jsonPath("$.data.factsResponseMismatches", is("")))
        // the construction record names the local model (#55)
        .andExpect(jsonPath("$.data['construction.extractor.model']", is(COORDINATE)))
        .andExpect(jsonPath("$.data.rerankRoute", is("modeljars (off)")))
        .andExpect(jsonPath("$.data.summarizerRoute", is("modeljars (off)")))
        // an operator-chosen coordinate carries no evidence from this build
        .andExpect(jsonPath("$.data.factsEvidence", is(StageModels.OPERATOR_CHOSEN)));
  }
}
