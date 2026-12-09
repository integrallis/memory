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
    var user = "retire-plain";
    var factId = storeFact(user);
    var sourceId = sourceOf(user, factId);

    forgetSources(user);

    assertThat(isCurrent(stored(user, sourceId))).isFalse();
    var fact = stored(user, factId);
    assertThat(isCurrent(fact)).isFalse();
    assertThat(reasons(fact)).contains(InvalidationReason.SOURCE_RETIRED);
  }

  /**
   * An edit stays derived from the source (owner decision 2026-12-08): a human's new text over the
   * fact, its source then forgotten, is retired with {@code SOURCE_RETIRED}.
   */
  @Test
  void aHumanEditIsRetiredWhenItsOnlySourceIsForgotten() throws Exception {
    assertEditRetired("retire-edit", EDITED);
  }

  /** The same text re-stored by a human behaves identically. */
  @Test
  void aSameTextHumanUpdateIsRetiredWhenItsOnlySourceIsForgotten() throws Exception {
    assertEditRetired("retire-same", TEXT);
  }

  private void assertEditRetired(String user, String text) throws Exception {
    var factId = storeFact(user);
    var sourceId = sourceOf(user, factId);
    var editId = editAsHuman(user, factId, text);
    assertThat(stored(user, editId).metadata())
        .containsEntry(com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY, sourceId);

    forgetSources(user);

    var edit = stored(user, editId);
    assertThat(isCurrent(edit)).isFalse();
    assertThat(reasons(edit)).contains(InvalidationReason.SOURCE_RETIRED);
  }
}
