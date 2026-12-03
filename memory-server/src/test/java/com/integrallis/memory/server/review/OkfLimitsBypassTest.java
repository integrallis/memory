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
package com.integrallis.memory.server.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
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
import tools.jackson.databind.ObjectMapper;

/** Review of #469: OkfImportLimits and OkfExport.requireNoCollisions. */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.okf.max-bytes=10000",
      "memory.server.max-request-bytes=200000"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfLimitsBypassTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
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

  private org.springframework.mock.web.MockHttpServletResponse send(Object files) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", "limits");
    body.put("namespace", "acme");
    body.put("files", files);
    return mvc.perform(
            post("/api/v1/okf/import")
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andReturn()
        .getResponse();
  }

  /**
   * requireNoCollisions folds case with toLowerCase(ROOT) but not Unicode normalization. On a
   * normalization-insensitive file system (APFS, the dev box) "café.md" in NFC and in NFD are one
   * file: the second overwrites the first and one concept vanishes with no report item.
   */
  @Test
  void pathsEqualUnderUnicodeNormalizationAreRefusedOrBothImported() throws Exception {
    var files = new TreeMap<String, String>();
    files.put("café.md", "---\ntype: Note\n---\n\nFirst concept.\n");
    files.put("café.md", "---\ntype: Note\n---\n\nSecond concept.\n");
    var response = send(files);
    if (response.getStatus() == 200) {
      var items = JSON.readTree(response.getContentAsString()).path("data").path("items");
      assertThat(items.size()).as(response.getContentAsString()).isEqualTo(2);
    } else {
      assertThat(response.getStatus()).isEqualTo(400);
    }
  }

  /** A path's bytes count toward max-bytes: names, not only texts, are what the request carries. */
  @Test
  void pathBytesCountTowardMaxBytes() throws Exception {
    var files = new TreeMap<String, String>();
    files.put("d/" + "p".repeat(10_000) + ".md", "---\ntype: Note\n---\n\nTiny.\n");
    assertThat(send(files).getStatus()).isEqualTo(413);
  }

  /** NFC and NFD of one name differ in bytes; a case variant too: all collide on a real disk. */
  @Test
  void nfcNfdAndCaseVariantsCollideAsA400() throws Exception {
    var files = new TreeMap<String, String>();
    files.put("CAF\u00c9.md", "---\ntype: Note\n---\n\nOne.\n");
    files.put("cafe\u0301.md", "---\ntype: Note\n---\n\nTwo.\n");
    assertThat(send(files).getStatus()).isEqualTo(400);
  }
}
