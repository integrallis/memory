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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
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

/**
 * #339: a server that boots on a vectors collection whose retained generations are all damaged says
 * so on {@code /config}, rather than serving an index that is silently empty.
 */
@SpringBootTest(properties = {"memory.server.index=vectors", "memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class VectorDamageConfigTest {

  /** Two-dimensional and declaring no identity, so the collection is opened by dimension. */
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

  /** A data directory whose collection has only damaged generations left, made before boot. */
  @DynamicPropertySource
  static void damagedDataDirectory(DynamicPropertyRegistry registry) throws IOException {
    var dataDir = Files.createTempDirectory("vector-damage-");
    var scope = MemoryScope.of("acme", "jordan");
    try (var index = MemoryServerConfig.vectorsIndex(EMBEDDER, 2, dataDir.toString(), false)) {
      for (var i = 0; i < 6; i++) {
        index.upsert(
            MemoryRecord.create(
                "m" + i, scope, MemoryType.SEMANTIC, "memory " + i, Map.of(), Instant.EPOCH),
            new float[] {1, i});
        index.commit();
      }
    }
    // Closing after those writes pruned to the retained generations; now every one is damaged.
    var root = dataDir.resolve("vectors");
    try (var generations = Files.list(root)) {
      for (Path generation : generations.toList()) {
        if (generation.getFileName().toString().startsWith("gen-")) {
          Files.write(generation.resolve("manifest.bin"), new byte[64]);
        }
      }
    }
    registry.add("memory.server.data-dir", dataDir::toString);
  }

  @Autowired private MockMvc mvc;

  @Test
  @DisplayName("/config reports the damage recovery, what was discarded and the report's path")
  void damageRecoveryIsReported() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data['vectors.damageRecoveries']", is("1")))
        .andExpect(jsonPath("$.data['vectors.generationsDiscarded']", is("3")))
        .andExpect(jsonPath("$.data['vectors.damageReport']", containsString("vectors-damage")));
  }
}
