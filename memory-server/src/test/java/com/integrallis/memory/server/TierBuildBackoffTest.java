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
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.consolidation.ConsolidationService;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

/**
 * #633 item 2: a tier whose build throws is not rebuilt by every later write. Building a tier
 * sweeps the summaries a tier from before #630 wrote wider than their sources; when that sweep
 * throws, nothing is cached, and every write rebuilt and re-swept from where the last attempt
 * stopped, silently. A failed build is now counted ({@link ConsolidationService#tierBuildFailures})
 * and logged, and tried again only after a back-off that doubles with each failure in a row.
 *
 * <p>Real server, real stores. The sweep fails for a real reason: the tier's principal is attached
 * read-only to the segment, so retiring the legacy summary is refused.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2"
    })
@ActiveProfiles("test")
class TierBuildBackoffTest {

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

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "backoff-user");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @Autowired private ConsolidationService service;
  @Autowired private Memory memory;

  private MemoryRecord onEngine(MemoryRecord record) {
    memory
        .engine()
        .admit(
            record,
            new float[] {1, 0, 0, 0, 0, 0, 0, 0},
            AdmissionSettings.defaults().withoutSemanticDedup(),
            MemoryGovernor.none(),
            record.validity().recordedAt(),
            MemoryStore.CandidateAccess.system("test: a store from before #630"));
    return record;
  }

  @Test
  void aFailedTierBuildIsCountedAndNotRetriedBeforeItsBackoff() {
    var open = onEngine(MemoryRecord.create("d1", SEGMENT, "episodic", "Open note.", Map.of(), T0));
    onEngine(
        MemoryRecord.create("c1", SEGMENT, "episodic", "Confidential note.", Map.of(), T0)
            .withAccess(AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL)));
    // A section a tier from before #630 wrote over both, readable as widely as the open note.
    onEngine(
        MemoryRecord.create(
            "sum-s1",
            SEGMENT,
            Consolidation.SECTION_TYPE,
            "Open note. Confidential note.",
            Map.of(Consolidation.DERIVED_FROM_KEY, "d1,c1", Consolidation.LEVEL_KEY, "1"),
            T0));
    memory
        .secured()
        .attach(
            Principal.agent("consolidation", SEGMENT.tenantId(), SEGMENT.scopeId()),
            SEGMENT,
            AccessMode.READ_ONLY);
    var offer = new AdmissionDecision.Admitted(open);
    var builds = service.tierBuildFailures();
    var failures = service.failures();

    service.onAdmission(SEGMENT, offer, T0.plusSeconds(1));
    assertThat(service.tierBuildFailures()).as("the first build fails").isEqualTo(builds + 1);

    service.onAdmission(SEGMENT, offer, T0.plusSeconds(2));
    service.onAdmission(SEGMENT, offer, T0.plusSeconds(20));
    assertThat(service.tierBuildFailures())
        .as("no build is tried again inside the back-off")
        .isEqualTo(builds + 1);
    assertThat(service.failures())
        .as("each offer is still a counted failure")
        .isEqualTo(failures + 3);

    var firstRetry = T0.plusSeconds(1).plus(ConsolidationService.FIRST_BUILD_BACKOFF);
    service.onAdmission(SEGMENT, offer, firstRetry);
    assertThat(service.tierBuildFailures())
        .as("tried again once it has passed")
        .isEqualTo(builds + 2);

    service.onAdmission(
        SEGMENT, offer, firstRetry.plus(ConsolidationService.FIRST_BUILD_BACKOFF).minusSeconds(1));
    assertThat(service.tierBuildFailures())
        .as("the back-off doubled after a second failure in a row")
        .isEqualTo(builds + 2);
    service.onAdmission(
        SEGMENT, offer, firstRetry.plus(ConsolidationService.FIRST_BUILD_BACKOFF.multipliedBy(2)));
    assertThat(service.tierBuildFailures()).isEqualTo(builds + 3);
  }
}
