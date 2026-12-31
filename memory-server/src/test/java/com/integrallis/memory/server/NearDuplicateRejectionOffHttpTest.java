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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The off arm of {@link AdmissionSwitchesHttpTest}'s near-duplicate rejection (#389): with no
 * property set, the server refuses nothing as a near duplicate, and {@code /api/v1/config} still
 * reports both cuts, at the library's defaults.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({LocalByDefaultTest.LocalStubs.class, AdmissionSwitchesHttpTest.Angles.class})
class NearDuplicateRejectionOffHttpTest {

  private static final Instant MON = Instant.parse("2026-03-02T00:00:00Z");

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  @Test
  void offByDefaultTheSamePairIsNotRefused() {
    var scope = MemoryScope.of("default", "near-duplicate-off");
    var who = Principal.user(scope.scopeId(), scope.tenantId());
    memory.remember(who, note(scope, "a", "angle:0 Jordan prefers email"));

    assertThat(memory.remember(who, note(scope, "b", "angle:0 Jordan prefers phone")))
        .isNotInstanceOf(AdmissionDecision.Refused.class);
  }

  @Test
  void bothDefaultCutsAreReportedWhileOff() throws Exception {
    var defaults = AdmissionSettings.defaults();
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.nearDuplicateRejection")
                .value(
                    "off cosine@"
                        + AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE
                        + ",jaccard@"
                        + AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD))
        .andExpect(
            jsonPath("$.data.nearDuplicateRejection")
                .value(defaults.describeNearDuplicateRejection()));
  }

  private static MemoryRecord note(MemoryScope scope, String id, String text) {
    return MemoryRecord.create(
        id, scope, MemoryType.SEMANTIC, text, Map.of("authority", "HUMAN"), MON);
  }
}
