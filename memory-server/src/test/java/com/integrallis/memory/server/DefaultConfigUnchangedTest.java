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
 *
 * <p>Changed deliberately by #201 (local models are the default, hosted an explicit opt-in), and
 * only there: {@code factsModel}, {@code rerankModel} and {@code summarizerModel} report the local
 * default coordinate, and the fixture adds the route, evidence and context-bound keys with their
 * default values. models#392 replaced the one context-bound pair with a bound and a source per
 * local chat stage. Changed deliberately by #842 (owner decision 2026-12-31, recency off by
 * default): {@code retrieval} reports {@code recency=off} where main reported {@code
 * recency=w=0.80}. Every other key still carries main's value at 10d2dd2.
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
    // Changed deliberately by #240: the fixture recorded the declared 0 ("auto"); the key now
    // reports the pool size auto resolves to, which depends on the machine's cores.
    expected.remove("embedderWorkers");
    actual.remove("embedderWorkers");
    assertThat(now)
        .containsEntry("embedderWorkers", String.valueOf(MemoryServerConfig.embedderPoolSize(0)));
    // Changed deliberately by the #489 review (owner decision): a count, never the list of who is
    // attached to what across every tenant.
    expected.remove("attachments");
    actual.remove("attachments");
    assertThat(now).containsEntry("attachments", "0");
    // Changed deliberately by the #499 review (the same owner decision): how many segments the
    // profile overrides the write policy for, never their names; "" became "0".
    expected.remove("profile.admission.scopes");
    actual.remove("profile.admission.scopes");
    assertThat(now).containsEntry("profile.admission.scopes", "0");
    // Added by the #499 review: the count beside admissionPolicy, 0 with no overrides.
    assertThat(now).containsEntry("admissionPolicyOverrides", "0");
    // Changed deliberately by #367: stale_after is read as the OKF v0.2 text's datetime as well as
    // the older date, so the policy names an instant rather than only the start of a date.
    expected.remove("authoredLifecycle");
    actual.remove("authoredLifecycle");
    assertThat(now)
        .containsEntry(
            "authoredLifecycle",
            com.integrallis.memory.core.LifecycleMaintenance.describeAuthoredLifecycle(false));
    assertThat(now.get("authoredLifecycle")).contains("at=instant-or-start-of-date-UTC");
    assertThat(actual).as("every pre-existing key keeps main's value").isEqualTo(expected);

    // The defaults named in #134's acceptance, asserted by name as well as through the fixture:
    // every stage is still off.
    assertThat(now)
        .containsEntry("embedder", "gemma")
        // #245: no profile, so nothing overridden.
        .containsEntry("profile.overridden", "")
        .containsEntry("facts", "false")
        .containsEntry("rerank", "false")
        .containsEntry("summarizer", "false")
        .containsEntry("construction.extractor.model", "none");
    // #201: every stage's model is a local ModelJars coordinate and its route is local, with the
    // evidence each default rests on.
    assertThat(now)
        .containsEntry("factsModel", StageModels.QWEN35_4B)
        .containsEntry("summarizerModel", StageModels.QWEN35_4B)
        .containsEntry("rerankModel", StageModels.MINILM_L6_RERANK)
        .containsEntry("factsRoute", "modeljars (off)")
        .containsEntry("rerankRoute", "modeljars (off)")
        .containsEntry("summarizerRoute", "modeljars (off)")
        .containsEntry("factsEvidence", "measured benchmark-results/2026-11-03-local-extraction-s1")
        .containsEntry("rerankEvidence", "measured benchmark-results/2026-11-04-local-rerank-s3")
        .containsEntry("summarizerEvidence", "unmeasured")
        .containsEntry("factsMaxContextLength", "8192")
        .containsEntry("factsMaxContextLengthSource", "default")
        .containsEntry("summarizerMaxContextLength", "8192")
        .containsEntry("summarizerMaxContextLengthSource", "default");
    for (var stage : new String[] {"facts", "rerank", "summarizer"}) {
      assertThat(now.get(stage + "Model")).startsWith("modeljars:");
    }
  }
}
