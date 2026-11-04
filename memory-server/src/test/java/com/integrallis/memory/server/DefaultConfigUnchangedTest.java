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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * Local-model wiring (#134) changes no default: with no configuration, {@code /api/v1/config}
 * reports every key main reported, with main's value.
 *
 * <p>The fixture is main's own answer, captured at the commit it names with the same boot as this
 * test (no properties, the test profile, the toy embedder). Keys this build adds are allowed; a key
 * that disappears or changes value fails. Only the build commit is excused, with the two keys
 * derived from it, because it differs on every commit by construction.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DefaultConfigUnchangedTest {

  /** Differ per commit by construction: the commit itself, and the fingerprint that hashes it. */
  private static final Set<String> PER_COMMIT =
      Set.of("buildCommit", "construction.build.commit", "construction");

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
  void everyKeyMainReportedHasMainsValue() throws Exception {
    var json = new ObjectMapper();
    Map<String, String> main = new LinkedHashMap<>();
    try (var in = getClass().getResourceAsStream("/config/main-defaults-10d2dd2.json")) {
      json.readTree(in)
          .path("config")
          .properties()
          .forEach(e -> main.put(e.getKey(), e.getValue().asString()));
    }
    assertThat(main).as("the fixture loaded").hasSizeGreaterThan(100);

    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    Map<String, String> now = new LinkedHashMap<>();
    json.readTree(body)
        .path("data")
        .properties()
        .forEach(e -> now.put(e.getKey(), e.getValue().asString()));

    assertThat(now.keySet()).as("no key main reported has gone").containsAll(main.keySet());
    var expected = new LinkedHashMap<>(main);
    var actual = new LinkedHashMap<String, String>();
    main.keySet().forEach(key -> actual.put(key, now.get(key)));
    PER_COMMIT.forEach(
        key -> {
          expected.remove(key);
          actual.remove(key);
        });
    assertThat(actual).as("every pre-existing key keeps main's value").isEqualTo(expected);

    // The defaults named in #134's acceptance, asserted by name as well as through the fixture.
    assertThat(now)
        .containsEntry("embedder", "gemma")
        .containsEntry("facts", "false")
        .containsEntry("factsModel", "")
        .containsEntry("rerank", "false")
        .containsEntry("summarizer", "false")
        .containsEntry("construction.extractor.model", "none");
    // The keys this change adds are present and empty, because no stage is on.
    assertThat(now)
        .containsEntry("factsRoute", "")
        .containsEntry("rerankRoute", "")
        .containsEntry("summarizerRoute", "");
  }
}
