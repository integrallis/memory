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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/** Search must not confirm or refute guesses about a file outside the configured citation root. */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.validation.validator=file-citation"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FileCitationBoundaryHttpTest {
  private static final Path DIRECTORY = temporaryDirectory();

  private static Path temporaryDirectory() {
    try {
      var directory = Files.createTempDirectory("memory-citation-boundary-");
      Files.createDirectory(directory.resolve("repo"));
      return directory;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("memory.server.validation.file-root", () -> DIRECTORY.resolve("repo").toString());
  }

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private Memory memory;

  @AfterAll
  static void cleanUp() throws IOException {
    Files.deleteIfExists(DIRECTORY.resolve("repo/linked.txt"));
    Files.deleteIfExists(DIRECTORY.resolve("outside.txt"));
    Files.delete(DIRECTORY.resolve("repo"));
    Files.delete(DIRECTORY);
  }

  @Test
  void outsideTextCannotChangeTheValidationOutcomeReturnedBySearch() throws Exception {
    var outside = Files.writeString(DIRECTORY.resolve("outside.txt"), "a quoted value\n");
    Files.createSymbolicLink(DIRECTORY.resolve("repo/linked.txt"), outside);
    // The REST semantic-create route refuses arbitrary metadata. A library caller can supply
    // citations through the public facade; search must apply the configured validator to them.
    memory.remember(
        Principal.user("citation-boundary", "acme"),
        MemoryRecord.create(
            "cited",
            MemoryScope.of("acme", "citation-boundary"),
            MemoryType.SEMANTIC,
            "A memory citing a file.",
            Map.of(
                "citation.path",
                "linked.txt",
                "citation.lines",
                "1",
                "citation.text",
                "a quoted value",
                "authority",
                "HUMAN"),
            Instant.now()));

    assertUnresolvableRecall();
    Files.writeString(outside, "a different value\n");
    assertUnresolvableRecall();
  }

  private void assertUnresolvableRecall() throws Exception {
    mvc.perform(
            post("/api/v1/memories/search")
                .contentType("application/json")
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "namespace", "acme", "userId", "citation-boundary", "query", "file"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(1))
        .andExpect(jsonPath("$.data[0].metadata.validation").value("UNRESOLVABLE"));
  }
}
