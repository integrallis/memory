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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

/**
 * #685, re-review of #693: the server's {@code source-span} validator, installed by {@code
 * ProfileApplier} from {@code memory.server.validation.validator}, looks a fact's source up as the
 * fact cites it. A fact citing a record its writer may not read comes back UNRESOLVABLE, as a fact
 * citing a missing record does, whatever the hidden record says; read through the store's own
 * {@code get}, the same fact came back CONFIRMED because the hidden text held it verbatim.
 */
@SpringBootTest(properties = {"memory.server.validation.validator=source-span"})
@ActiveProfiles("test")
class SourceSpanInertCitationHttpTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope TEAM = MemoryScope.of("default", "team");
  private static final Principal PLANNER = Principal.agent("planner", "default", "team");
  private static final Principal WORKER = Principal.agent("worker", "default", "team");

  @TestConfiguration
  static class Vectors {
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

  @Autowired private Memory memory;

  @AfterEach
  void reopen() {
    memory.secured().isolation(IsolationPolicy.open());
  }

  private static MemoryRecord record(
      String id, MemoryScope scope, String content, Map<String, String> metadata) {
    var all = new java.util.HashMap<String, String>(metadata);
    all.put("authority", "AGENT");
    return MemoryRecord.create(id, scope, "semantic", content, Map.copyOf(all), T0);
  }

  @Test
  void aFactCitingAHiddenRecordIsUnresolvableWhateverTheRecordSays() {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    var text = "The launch moves to Thursday.";
    memory.remember(PLANNER, record("plan-hidden-693", TEAM.withAgent("planner"), text, Map.of()));
    var workerScope = TEAM.withAgent("worker");
    memory.remember(
        WORKER,
        record(
            "fact-hidden-693",
            workerScope,
            text,
            Map.of(SourceLayer.SOURCE_ID_KEY, "plan-hidden-693")));

    var served =
        memory.recall(
            WORKER,
            workerScope,
            "launch Thursday",
            10,
            com.integrallis.memory.api.query.MemoryFilter.any());
    var fact =
        served.stream().filter(r -> r.id().equals("fact-hidden-693")).findFirst().orElseThrow();
    assertThat(fact.metadata())
        .containsEntry(Validation.STATUS_KEY, Validation.Outcome.UNRESOLVABLE.name());
  }
}
