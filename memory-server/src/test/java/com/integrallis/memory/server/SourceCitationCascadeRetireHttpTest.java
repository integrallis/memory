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

import com.integrallis.memory.api.temporal.InvalidationReason;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * #266 under {@code on-source-retired=retire-exclusive}: a fact whose only source is forgotten is
 * retired with {@code SOURCE_RETIRED}.
 */
@SpringBootTest(
    properties = {
      "memory.server.admission.source-layer=true",
      "memory.server.derived.on-source-retired=retire-exclusive"
    })
@AutoConfigureMockMvc
@Import(SourceCitationCascadeHttpTestBase.Scripted.class)
@ActiveProfiles("test")
class SourceCitationCascadeRetireHttpTest extends SourceCitationCascadeHttpTestBase {

  @Test
  void forgettingTheOnlySourceRetiresTheFactThatCitesIt() throws Exception {
    var factId = storeFact();
    var sourceId = sourceOf(factId);

    forgetSources();

    assertThat(isCurrent(stored(sourceId))).isFalse();
    var fact = stored(factId);
    assertThat(isCurrent(fact)).isFalse();
    assertThat(reasons(fact)).contains(InvalidationReason.SOURCE_RETIRED);
  }
}
