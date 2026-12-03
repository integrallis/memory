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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Review of #454: the import route's bounds. A bundle over memory.server.okf.max-files files or
 * max-bytes bytes is answered 413 before anything is written; a bundle whose paths collide (a file
 * that is also a directory, two names that differ only in case) is a 400, not a 500; and
 * /api/v1/config reports both limits.
 */
@SpringBootTest(properties = {"memory.server.okf.max-files=3", "memory.server.okf.max-bytes=400"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OkfLimitsHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new OkfHttpTest.Toys().embedder();
    }
  }

  @Autowired private MockMvc mvc;

  private static String note(String text) {
    return "---\ntype: Note\ntitle: Note\n---\n\n" + text + "\n";
  }

  private void nothingFor(String user) throws Exception {
    mvc.perform(get("/api/v1/records").param("userId", user).param("namespace", "acme"))
        .andExpect(jsonPath("$.data.length()", is(0)));
  }

  @Test
  void aBundleOfMoreFilesThanTheLimitIsRefused413WithNothingWritten() throws Exception {
    var files = new TreeMap<String, String>();
    for (var i = 0; i < 4; i++) {
      files.put("n" + i + ".md", note("Note " + i + "."));
    }
    OkfHttpTest.importInto(mvc, "limits-files", files)
        .andExpect(status().isPayloadTooLarge())
        .andExpect(jsonPath("$.error", containsString("max-files")));
    nothingFor("limits-files");
  }

  @Test
  void aBundleOfMoreBytesThanTheLimitIsRefused413WithNothingWritten() throws Exception {
    OkfHttpTest.importInto(mvc, "limits-bytes", Map.of("big.md", note("x".repeat(500))))
        .andExpect(status().isPayloadTooLarge())
        .andExpect(jsonPath("$.error", containsString("max-bytes")));
    nothingFor("limits-bytes");
  }

  @Test
  void pathsThatCollideAreABadRequest() throws Exception {
    OkfHttpTest.importInto(mvc, "limits-paths", Map.of("a.md", note("A."), "a.md/b.md", note("B.")))
        .andExpect(status().isBadRequest());
    OkfHttpTest.importInto(mvc, "limits-paths", Map.of("A.md", note("A."), "a.md", note("a.")))
        .andExpect(status().isBadRequest());
    nothingFor("limits-paths");
  }

  @Test
  void aBundleWithinTheLimitsImportsAndTheConfigReportsThem() throws Exception {
    OkfHttpTest.importInto(mvc, "limits-ok", Map.of("n.md", note("Within the limits.")))
        .andExpect(status().isOk());
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data['okf.maxFiles']", is("3")))
        .andExpect(jsonPath("$.data['okf.maxBytes']", is("400")));
  }
}
