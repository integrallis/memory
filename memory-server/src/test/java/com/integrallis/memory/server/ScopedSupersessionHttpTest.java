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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * #39 on a running server: {@code memory.server.admission.supersede-types}, or a profile's {@code
 * admission.supersede-types}, names the memory types supersession applies to. A claim of a listed
 * type retires the incumbent on its key; a claim of any other type is stored beside it. Empty (the
 * default) is every type, as before. {@code /api/v1/config} reports the scope as applied.
 */
abstract class ScopedSupersessionHttpTest {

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

  @Autowired MockMvc mvc;
  final ObjectMapper json = new ObjectMapper();

  /** Two claims on one key, of one type; the id of each. */
  String[] pair(String type, String user) throws Exception {
    return new String[] {
      claim(type, user, "Avery's manager is Sam.", "Sam", "2026-01-01T00:00:00Z"),
      claim(type, user, "Avery's manager is now Kim.", "Kim", "2026-06-01T00:00:00Z")
    };
  }

  private String claim(String type, String user, String text, String object, String at)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", type);
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", text);
    body.put("subject", "Avery");
    body.put("predicate", "manager");
    body.put("object", object);
    body.put("occurredAt", at);
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(created).path("data").path("id").asString();
  }

  ResultActions read(String type, String user, String id) throws Exception {
    return mvc.perform(get("/api/v1/memories/" + type + "/" + id).param("userId", user))
        .andExpect(status().isOk());
  }

  void supersedes(String type, String user) throws Exception {
    var ids = pair(type, user);
    read(type, user, ids[0]).andExpect(jsonPath("$.data.metadata.supersededBy", is(ids[1])));
  }

  void storesBeside(String type, String user) throws Exception {
    var ids = pair(type, user);
    read(type, user, ids[0])
        .andExpect(jsonPath("$.data.metadata.supersededBy").doesNotExist())
        .andExpect(jsonPath("$.data.validTo").doesNotExist());
    read(type, user, ids[1]).andExpect(jsonPath("$.data.metadata.supersedes").doesNotExist());
  }

  /** Scoped by the property to semantic memories. */
  @SpringBootTest(properties = "memory.server.admission.supersede-types=semantic")
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class ScopedByProperty extends ScopedSupersessionHttpTest {

    @Test
    void aListedTypeSupersedes() throws Exception {
      supersedes("semantic", "sc-semantic");
    }

    @Test
    void anUnlistedTypeIsStoredBesideTheIncumbent() throws Exception {
      storesBeside("episodic", "sc-episodic");
    }

    @Test
    void configReportsTheScope() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.supersede", is("true")))
          .andExpect(jsonPath("$.data.supersedeTypes", is("semantic")))
          .andExpect(jsonPath("$.data['profile.admission.supersede-types']", is("semantic")));
    }
  }

  /** The default: every type supersedes, as before the setting existed. */
  @SpringBootTest
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class EveryTypeByDefault extends ScopedSupersessionHttpTest {

    @Test
    void anEpisodicClaimSupersedesAsBefore() throws Exception {
      supersedes("episodic", "df-episodic");
    }

    @Test
    void configReportsEveryType() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.supersedeTypes", is("all")))
          .andExpect(jsonPath("$.data['profile.admission.supersede-types']", is("all")));
    }
  }

  /** Scoped by a profile, which wins over the property and names it as overridden. */
  @SpringBootTest(
      properties = {
        "memory.server.profile=src/test/resources/test-profiles/scoped-supersession-test.yml",
        "memory.server.admission.supersede-types=episodic"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class ScopedByProfile extends ScopedSupersessionHttpTest {

    @Test
    void theProfilesScopeApplies() throws Exception {
      supersedes("entity", "pr-entity");
      storesBeside("episodic", "pr-episodic");
    }

    @Test
    void configReportsTheProfilesScopeAndTheOverriddenProperty() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data.profile", is("scoped-supersession-test")))
          .andExpect(jsonPath("$.data.supersedeTypes", is("semantic,entity")))
          .andExpect(
              jsonPath(
                  "$.data['profile.overridden']", is("memory.server.admission.supersede-types")));
    }
  }

  /** A type the registry does not know stops the server: a misspelt type would never supersede. */
  static class UnknownTypeRefused {

    @TempDir Path temp;

    @Test
    void stopsTheServerNamingTheType() {
      assertThatThrownBy(
              () ->
                  new SpringApplicationBuilder(
                          MemoryServerApplication.class,
                          StructuredServerIntegrationTest.DeterministicInference.class)
                      .profiles("test")
                      .run(
                          "--server.port=0",
                          "--memory.server.index=brute",
                          "--memory.server.data-dir=" + temp.resolve("data"),
                          "--memory.server.admission.supersede-types=semantic,semantik")
                      .close())
          .rootCause()
          .hasMessageContaining("semantik")
          .hasMessageContaining("supersede-types");
    }
  }
}
