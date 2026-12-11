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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #19 and #20 over REST: {@code GET /api/v1/okf/export} renders the caller's scope as an OKF bundle
 * and {@code POST /api/v1/okf/import} imports one, both as the principal the request names. The
 * round trip is checked through the routes: a bundle imported, exported, and imported into an empty
 * segment gives the same records. An import is refused (403, nothing written) under a write policy
 * that does not admit {@code IMPORT}, and {@code /api/v1/config} says which way the default policy
 * goes.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfHttpTest {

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

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mvc;

  /** A small OKF v0.2 bundle written for these tests, as the import route's {@code files}. */
  static Map<String, String> bundle() {
    var files = new TreeMap<String, String>();
    files.put(
        "index.md",
        """
        ---
        okf_version: "0.2"
        ---

        # Team notes

        * [Deploy freeze](facts/deploy-freeze.md) - Deploys are frozen on Fridays.
        * [Jordan](people/jordan.md) - Jordan runs the platform team.
        """);
    files.put(
        "facts/deploy-freeze.md",
        """
        ---
        type: Policy
        title: Deploy freeze
        description: Deploys are frozen on Fridays.
        tags: [ops]
        generated: { by: human/riley, at: 2026-10-01T09:00:00Z }
        status: stable
        ---

        # Deploy freeze

        Deploys are frozen on Fridays. Ask [Jordan](../people/jordan.md) for an exception.
        """);
    files.put(
        "people/jordan.md",
        """
        ---
        type: Person
        title: Jordan
        description: Jordan runs the platform team.
        team: platform
        generated: { by: human/riley, at: 2026-10-02T09:00:00Z }
        ---

        # Jordan

        Jordan runs the platform team and approves deploy-freeze exceptions.
        """);
    return files;
  }

  static org.springframework.test.web.servlet.ResultActions importInto(
      MockMvc mvc, String user, Map<String, ?> files) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("namespace", "acme");
    body.put("files", files);
    return mvc.perform(
        post("/api/v1/okf/import")
            .contentType(MediaType.APPLICATION_JSON)
            .content(JSON.writeValueAsString(body)));
  }

  private JsonNode export(String user) throws Exception {
    var body =
        mvc.perform(get("/api/v1/okf/export").param("userId", user).param("namespace", "acme"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JSON.readTree(body).path("data");
  }

  /**
   * The segment's records as the records route lists them, without access signals. The record id
   * ({@code <concept>--<hash prefix>}) and the content hash cover the scope, so another segment's
   * copy of the same concept differs in both; {@code bySegment} keeps them, for a comparison within
   * one segment, and drops them otherwise, keying by concept.
   */
  private Map<String, Map<String, String>> said(String user, boolean bySegment) throws Exception {
    var body =
        mvc.perform(get("/api/v1/records").param("userId", user).param("namespace", "acme"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new TreeMap<String, Map<String, String>>();
    for (var record : JSON.readTree(body).path("data")) {
      var fields = new TreeMap<String, String>();
      fields.put("text", record.path("text").asString());
      fields.put("memoryType", record.path("memoryType").asString());
      fields.put("occurredAt", record.path("occurredAt").toString());
      fields.put("validTo", record.path("validTo").toString());
      record
          .path("metadata")
          .properties()
          .forEach(e -> fields.put("meta." + e.getKey(), e.getValue().asString()));
      if (!bySegment) {
        // Who wrote each copy (#460): the importing principal, which differs between segments as
        // the segment itself does; what the record says is compared, not who stored this copy.
        com.integrallis.memory.api.provenance.Authorship.KEYS.forEach(
            key -> fields.remove("meta." + key));
      }
      var id = record.path("id").asString();
      if (bySegment) {
        fields.put("contentHash", record.path("contentHash").asString());
      } else {
        id = id.substring(0, id.lastIndexOf("--"));
      }
      out.put(id, fields);
    }
    return out;
  }

  private Map<String, Map<String, String>> said(String user) throws Exception {
    return said(user, true);
  }

  @Test
  void aBundleImportedExportedAndImportedIntoAnEmptySegmentGivesTheSameRecords() throws Exception {
    importInto(mvc, "okf-origin", bundle())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.declaredVersion", is("0.2")))
        .andExpect(jsonPath("$.data.counts.ADMITTED", is(2)))
        .andExpect(jsonPath("$.data.homeless['people/jordan']", hasItem(containsString("team"))));

    var exported = export("okf-origin");
    assertThat(exported.path("format").asString()).isEqualTo("okf-0.2");
    var files = new TreeMap<String, String>();
    exported
        .path("files")
        .properties()
        .forEach(e -> files.put(e.getKey(), e.getValue().asString()));
    assertThat(files).containsKeys("facts/deploy-freeze.md", "people/jordan.md", "MEMORY.md");
    assertThat(exported.path("fileCount").asInt()).isEqualTo(files.size());

    importInto(mvc, "okf-copy", files)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counts.ADMITTED", is(2)));

    assertThat(said("okf-copy", false)).hasSize(2).isEqualTo(said("okf-origin", false));
  }

  @Test
  void aSecondImportOfTheSameBundleIsANoOp() throws Exception {
    importInto(mvc, "okf-twice", bundle()).andExpect(status().isOk());
    var before = said("okf-twice");

    importInto(mvc, "okf-twice", bundle())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counts.ADMITTED", is(0)))
        .andExpect(jsonPath("$.data.counts.DUPLICATE", is(2)));
    assertThat(said("okf-twice")).isEqualTo(before);
  }

  @Test
  void aPathThatLeavesTheBundleIsRefusedAndNothingIsImported() throws Exception {
    importInto(mvc, "okf-climber", Map.of("../escape.md", "---\ntype: Note\n---\nx\n"))
        .andExpect(status().isBadRequest());
    importInto(mvc, "okf-climber", Map.of("/etc/passwd.md", "x"))
        .andExpect(status().isBadRequest());
    importInto(mvc, "okf-climber", Map.of("notes.txt", "x")).andExpect(status().isBadRequest());
    assertThat(said("okf-climber")).isEmpty();
  }

  @Test
  void aBundleTheValidatorFindsErrorsInIsAnswered422WithItsFindingsAndNothingImported()
      throws Exception {
    var files = new TreeMap<>(bundle());
    files.put("notes/loose.md", "Just a line of text, with no front matter.\n");

    importInto(mvc, "okf-invalid", files)
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.success", is(false)))
        .andExpect(jsonPath("$.error", containsString("notes/loose.md")))
        .andExpect(jsonPath("$.data.errors", hasItem(containsString("frontmatter"))))
        .andExpect(jsonPath("$.data.conceptCount", is(3)))
        .andExpect(jsonPath("$.data.cleanUnderStrictAndDrift", is(false)));
    assertThat(said("okf-invalid")).isEmpty();
  }

  @Test
  void anUnknownFieldIsRefusedRatherThanIgnored() throws Exception {
    mvc.perform(
            post("/api/v1/okf/import")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of("userId", "okf-x", "files", bundle(), "bundle", "x"))))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theConfigSaysTheDefaultPolicyAdmitsImports() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.data.okf",
                is("export, import (admitted as IMPORT by the default write policy)")));
  }
}
