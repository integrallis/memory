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

/** Review of #454: POST /api/v1/okf/import input bounds. */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfImportBoundsTest {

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

  private int send(Object files) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", "bounds");
    body.put("namespace", "acme");
    body.put("files", files);
    return mvc.perform(
            post("/api/v1/okf/import")
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  /** A file and a directory of one name: a malformed bundle, which is a 400, not a 500. */
  @Test
  void aPathThatIsBothAFileAndADirectoryIsABadRequest() throws Exception {
    var files = new TreeMap<String, String>();
    files.put("a.md", "---\ntype: Note\n---\n\nA.\n");
    files.put("a.md/b.md", "---\ntype: Note\n---\n\nB.\n");
    assertThat(send(files)).isEqualTo(400);
  }

  /**
   * No bound on how many concepts one request imports: each is embedded and admitted under the
   * store's write lock. A request far beyond any bundle a person writes should be refused (413 or
   * 400) before anything is written; 5000 files is an arbitrary probe, not a proposed limit.
   */
  @Test
  void anUnboundedBundleIsRefused() throws Exception {
    var files = new TreeMap<String, String>();
    for (var i = 0; i < 5000; i++) {
      files.put("c/" + i + ".md", "---\ntype: Note\n---\n\nConcept " + i + ".\n");
    }
    assertThat(send(files)).isIn(400, 413);
  }
}
