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

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
 * The default posture: the route is off, and turning it on alone authorises nothing.
 *
 * <p>Separate from {@link ErasureEndpointTest} because the default is a property of a server with
 * <em>no</em> erasure configuration, and a test class that sets properties to observe the gates
 * cannot also demonstrate what happens when none are set.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErasureDisabledTest {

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

  @Test
  void theRouteIsAbsentUnlessItIsTurnedOn() throws Exception {
    // 404 rather than 403: a disabled destructive route should look like a build that never had
    // one, so a scan learns nothing from asking.
    mvc.perform(
            post("/api/v1/admin/erasure")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"acme","subjectId":"jordan","requestId":"DSAR-1",\
                    "issuedBy":"someone","confirmSegment":"acme","dryRun":false}"""))
        .andExpect(status().isNotFound());
  }

  /**
   * Whatever the request, the disabled route answers 404 before the body is bound or validated: a
   * 400 for a body the route would refuse tells a scan the route exists.
   */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "{\"tenantId\":\"acme\",\"subjectId\":\"jordan\",\"requestId\":\"R\","
            + "\"issuedBy\":\"x\",\"confirmSegment\":\"acme/jordan\"}",
        "{\"tenantId\":\"acme\"}",
        "{\"bogus\":1}",
        "{not json",
        ""
      })
  void anyBodyIsAnsweredNotFoundBeforeItIsBound(String body) throws Exception {
    mvc.perform(post("/api/v1/admin/erasure").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isNotFound())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(""));
    mvc.perform(post("/api/v1/admin/erasure").contentType(MediaType.TEXT_PLAIN).content("x"))
        .andExpect(status().isNotFound());
  }

  @Test
  void theStatusRouteIsAbsentWhateverItIsAsked() throws Exception {
    mvc.perform(get("/api/v1/admin/erasure/R1")).andExpect(status().isNotFound());
    mvc.perform(get("/api/v1/admin/erasure/R1").param("tenantId", "acme"))
        .andExpect(status().isNotFound());
  }

  @Test
  void configReportsBothTheRouteAndWhetherAnythingCouldAuthoriseIt() throws Exception {
    // Two facts, because either alone misleads: a route can be exposed with nothing able to
    // authorise it, and an authority can be installed on a server whose route is off.
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.erasure", is("disabled")))
        .andExpect(jsonPath("$.data.erasureAuthority", is("none (every call refused)")));
  }
}
