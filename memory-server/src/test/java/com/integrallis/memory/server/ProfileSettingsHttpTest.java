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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #36 on a running server: a profile sets the retrieval defaults, the dreaming cadence and stages,
 * and which HTTP surfaces are served. Each is applied (a search, a route), reported on {@code
 * /api/v1/config}, and wins over the property it replaces, which is then named in {@code
 * profile.overridden}. Without a profile the properties apply as before.
 *
 * <p>The fixture separates the retrieval modes: "apples" is near both notes' embeddings, so the
 * semantic channel finds both, and the word appears in one, so keywords alone find one.
 */
abstract class ProfileSettingsHttpTest {

  static final String APPLES = "Apples are red and crisp";
  static final String SKY = "The sky is blue at noon";
  static final String QUERY = "apples";

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      var vectors =
          Map.of(
              APPLES, new float[] {1, 0, 0, 0},
              SKY, new float[] {0, 1, 0, 0},
              QUERY, new float[] {0.7071f, 0.7071f, 0, 0});
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return vectors.getOrDefault(text, new float[] {0, 0, 0, 1}).clone();
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  /** How many notes a search for "apples" returns, after storing both. */
  int appleHits() throws Exception {
    for (var text : new String[] {APPLES, SKY}) {
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "text", text,
                              "userId", "orchard",
                              "memoryType", "semantic",
                              "authority", "HUMAN"))))
          .andExpect(status().isCreated());
    }
    var body =
        mvc.perform(
                post("/api/v1/memories/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("query", QUERY, "userId", "orchard", "limit", 10))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").size();
  }

  /**
   * The profile's settings, with two properties set: retrieval.mode to a value the profile
   * discards, and surfaces.tools to its default. {@code profile.overridden} compares values, not
   * presence (#245): every property whose value the profile replaces is named, whether set or left
   * at its default, since application.yml binds every key through a default.
   */
  @SpringBootTest(
      properties = {
        "memory.server.profile=src/test/resources/test-profiles/settings-test.yml",
        "memory.server.retrieval.mode=semantic",
        "memory.server.surfaces.tools=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  @org.junit.jupiter.api.extension.ExtendWith(
      org.springframework.boot.test.system.OutputCaptureExtension.class)
  static class FromTheProfile extends ProfileSettingsHttpTest {

    /**
     * Review of #588: the "request mode ignored" warning compares against the mode the server
     * applies, the profile's, not memory.server.retrieval.mode (set here to semantic, discarded).
     */
    @Test
    void theRequestModeWarningComparesAgainstTheProfilesMode(
        org.springframework.boot.test.system.CapturedOutput output) throws Exception {
      search("TEXT");
      assertThat(output.getAll()).doesNotContain("request mode TEXT ignored");
      search("VECTOR");
      assertThat(output.getAll())
          .contains("request mode VECTOR ignored")
          .contains("currently 'lexical'");
    }

    private void search(String mode) throws Exception {
      mvc.perform(
              post("/api/v1/memories/search")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of("query", QUERY, "userId", "orchard", "limit", 3, "mode", mode))))
          .andExpect(status().isOk());
    }

    @Test
    void configReportsTheProfilesRetrievalDreamingAndSurfacesAsApplied() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.profile", is("settings-test")))
          .andExpect(jsonPath("$.data.retrieval", startsWith("lexical ")))
          .andExpect(jsonPath("$.data.retrieval", containsString("recency=off")))
          .andExpect(jsonPath("$.data.graphHops", is("2")))
          .andExpect(jsonPath("$.data.narrateExpansion", is("false")))
          .andExpect(jsonPath("$.data['dreaming.trigger.every-turns']", is("5")))
          .andExpect(jsonPath("$.data['dreaming.trigger.every-admissions']", is("7")))
          .andExpect(jsonPath("$.data['dreaming.trigger.on-session-end']", is("true")))
          .andExpect(jsonPath("$.data['dreaming.trigger.schedule']", is("PT12H")))
          .andExpect(jsonPath("$.data['dreaming.stages']", is("duplicate-merge,pattern-notes")))
          .andExpect(jsonPath("$.data['surfaces.tools']", is("false")))
          .andExpect(jsonPath("$.data['surfaces.projection']", is("false")))
          .andExpect(jsonPath("$.data['profile.retrieval.mode']", is("lexical")))
          .andExpect(jsonPath("$.data['profile.surfaces.tools']", is("false")))
          .andExpect(
              jsonPath(
                  "$.data['profile.overridden']",
                  is(
                      String.join(
                          ",",
                          "memory.server.retrieval.mode",
                          "memory.server.retrieval.graph-hops",
                          "memory.server.retrieval.narrate-expansion",
                          // The profile's recency "off" is the property's default since #842,
                          // so it overrides nothing there.
                          "memory.server.dreaming.trigger.every-turns",
                          "memory.server.dreaming.trigger.every-admissions",
                          "memory.server.dreaming.trigger.on-session-end",
                          "memory.server.dreaming.trigger.schedule",
                          "memory.server.dreaming.stages.duplicate-merge",
                          "memory.server.dreaming.stages.pattern-notes",
                          "memory.server.surfaces.tools",
                          "memory.server.surfaces.projection"))));
    }

    @Test
    void searchUsesTheProfilesRetrievalMode() throws Exception {
      // Keywords only: the note without the word is not found, though its embedding is as near.
      assertThat(appleHits()).isEqualTo(1);
    }

    @Test
    void theSurfacesTheProfileSwitchesOffAnswer404NamingTheSwitch() throws Exception {
      mvc.perform(get("/api/v1/memories/tools"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.error", containsString("surfaces.tools")));
      mvc.perform(
              post("/api/v1/memories/tools/memory_search")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isNotFound());
      mvc.perform(get("/api/v1/projection").param("userId", "orchard"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.error", containsString("surfaces.projection")));
      mvc.perform(get("/api/v1/projection/index.md").param("userId", "orchard"))
          .andExpect(status().isNotFound());
    }
  }

  /** No profile, no properties: every surface is served and retrieval is hybrid, as before. */
  @SpringBootTest
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class Defaults extends ProfileSettingsHttpTest {

    @Test
    void everySurfaceIsServedAndReportedOn() throws Exception {
      mvc.perform(get("/api/v1/memories/tools")).andExpect(status().isOk());
      mvc.perform(get("/api/v1/projection").param("userId", "orchard")).andExpect(status().isOk());
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.profile", is("adhoc")))
          .andExpect(jsonPath("$.data.retrieval", startsWith("hybrid ")))
          .andExpect(jsonPath("$.data['surfaces.tools']", is("true")))
          .andExpect(jsonPath("$.data['surfaces.projection']", is("true")))
          .andExpect(jsonPath("$.data['profile.retrieval']", is("properties")))
          .andExpect(jsonPath("$.data['profile.dreaming']", is("properties")))
          .andExpect(jsonPath("$.data['profile.surfaces']", is("properties")))
          .andExpect(jsonPath("$.data['profile.overridden']", is("")));
    }

    @Test
    void searchIsHybrid() throws Exception {
      assertThat(appleHits()).isEqualTo(2);
    }
  }

  /** The surface switches as properties, with no profile. */
  @SpringBootTest(
      properties = {
        "memory.server.surfaces.tools=false",
        "memory.server.surfaces.projection=false"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class SurfacesOffByProperty extends ProfileSettingsHttpTest {

    @Test
    void bothSurfacesAnswer404AndConfigSaysSo() throws Exception {
      mvc.perform(get("/api/v1/memories/tools")).andExpect(status().isNotFound());
      mvc.perform(get("/api/v1/projection").param("userId", "orchard"))
          .andExpect(status().isNotFound());
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data['surfaces.tools']", is("false")))
          .andExpect(jsonPath("$.data['surfaces.projection']", is("false")))
          .andExpect(jsonPath("$.data['profile.overridden']", is("")));
    }
  }
}
