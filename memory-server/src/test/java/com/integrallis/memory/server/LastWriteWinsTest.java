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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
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

/**
 * The last-write-wins arm, and the one case that separates it from role-typed adjudication.
 *
 * <p>Last-write-wins revokes whenever a new value arrives on a {@code (subject, predicate)},
 * ignoring whether the relation admits more than one value. It is a real strategy — a cache
 * implements it, and concurrent work reports matching one — which is why it is the honest
 * comparison for our claim that the <em>rule</em> matters, not merely the decision to adjudicate.
 *
 * <p>The separating case is a multi-valued relation. A person may speak several languages, so
 * {@code speaks(u, German)} must not retire {@code speaks(u, French)}. Role-typed adjudication
 * admits the second; last-write-wins destroys the first. On a benchmark whose relations are
 * single-valued by construction the two are indistinguishable, which is exactly why the distinction
 * has to be pinned by a test rather than left to a benchmark that cannot see it.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.last-write-wins=true",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LastWriteWinsTest {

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

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant TUE = Instant.parse("2026-03-03T00:00:00Z");

  @Autowired private Memory memory;

  /** A relation the extractor marks multi-valued: a person may speak several languages. */
  private static MemoryRecord speaks(String id, String language, Instant at) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        "jordan speaks " + language,
        Map.of(
            "subject",
            "jordan",
            "predicate",
            "speaks",
            "cardinality",
            "many",
            "authority",
            "HUMAN"),
        at);
  }

  @Test
  @DisplayName("last-write-wins retires a legitimate second value that role-typing would keep")
  void lastWriteWinsDestroysMultiValued() {
    var who = Principal.user("jordan", "acme");
    memory.remember(who, speaks("v1", "french", MON));
    var second = memory.remember(who, speaks("v2", "german", TUE));

    // The relation is declared multi-valued and last-write-wins ignores that, so the second
    // language is treated as a correction rather than an addition. This is the failure the
    // benchmark cannot show, because every relation in it is single-valued by construction.
    assertThat(second)
        .as("last-write-wins must supersede even a multi-valued relation, or the arm is not LWW")
        .isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(memory.engine().isLastWriteWins()).isTrue();
  }
}
