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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #329: {@code memory.server.vectors.retain-generations} decides how many generation directories
 * the vector collection keeps, and {@code /api/v1/config} reports both the setting and what is on
 * disk. Each server boots on a data directory a writer compacted after ten commits.
 */
class VectorRetentionConfigTest {

  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, text.length()};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return EMBEDDER;
    }
  }

  /** A data directory a writer with retention {@code retain} compacted after ten commits. */
  static String writtenWith(int retain) throws IOException {
    var dataDir = Files.createTempDirectory("vector-retention-");
    var scope = MemoryScope.of("acme", "jordan");
    try (var index =
        MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dataDir.toString(), false, retain)) {
      for (var i = 0; i < 10; i++) {
        index.upsert(
            MemoryRecord.create(
                "m" + i, scope, MemoryType.SEMANTIC, "memory " + i, Map.of(), Instant.EPOCH),
            new float[] {1, i});
        index.commit();
      }
      // An erasure compaction leaves exactly the retention on disk (the compacted generation and
      // the ones after it), however the ordinary commits before it reached disk.
      index.compact();
    }
    return dataDir.toString();
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=vectors",
        "memory.server.facts.enabled=false",
        "memory.server.vectors.retain-generations=4"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class RetainingFour {
    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) throws IOException {
      var dir = writtenWith(4);
      registry.add("memory.server.data-dir", () -> dir);
    }

    @Autowired MockMvc mvc;

    @Test
    void fourGenerationsAreKeptAndReported() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data['vectors.retainGenerations']", is("4")))
          .andExpect(jsonPath("$.data['vectors.generationsOnDisk']", is("4")));
    }
  }

  @Nested
  @SpringBootTest(properties = {"memory.server.index=vectors", "memory.server.facts.enabled=false"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class ByDefault {
    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) throws IOException {
      var dir = writtenWith(2);
      registry.add("memory.server.data-dir", () -> dir);
    }

    @Autowired MockMvc mvc;

    @Test
    void twoGenerationsAreKeptAndReported() throws Exception {
      mvc.perform(get("/api/v1/config"))
          .andExpect(jsonPath("$.data['vectors.retainGenerations']", is("2")))
          .andExpect(jsonPath("$.data['vectors.generationsOnDisk']", is("2")));
    }
  }

  /** Boots the server with {@code properties} and returns the root cause's message, or "BOOTED". */
  static String boot(String... properties) throws IOException {
    var dir = Files.createTempDirectory("vector-retention-boot-").toString();
    var args = new java.util.ArrayList<String>();
    args.add("--memory.server.facts.enabled=false");
    args.add("--server.port=0");
    args.add("--memory.server.data-dir=" + dir);
    for (var property : properties) {
      args.add("--" + property);
    }
    try (var context =
        new org.springframework.boot.builder.SpringApplicationBuilder(
                MemoryServerApplication.class, Toys.class)
            .profiles("test")
            .run(args.toArray(String[]::new))) {
      return "BOOTED";
    } catch (RuntimeException refused) {
      Throwable cause = refused;
      while (cause.getCause() != null) {
        cause = cause.getCause();
      }
      return String.valueOf(cause.getMessage());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "vectors, 17",
    "vectors, 2147483647",
    "brute, 0",
    "brute, 17"
  })
  void aRetentionOutsideOneToSixteenIsRefusedOnEveryIndex(String index, int retain)
      throws IOException {
    org.assertj.core.api.Assertions.assertThat(
            boot(
                "memory.server.index=" + index,
                "memory.server.vectors.retain-generations=" + retain))
        .contains("memory.server.vectors.retain-generations")
        .contains("between 1 and 16");
  }
}
