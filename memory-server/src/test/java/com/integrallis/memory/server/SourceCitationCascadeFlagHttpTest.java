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

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.SourceLayer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** #266 under {@code on-source-retired=flag}: the citing fact stays current, marked stale. */
@SpringBootTest(
    properties = {
      "memory.server.admission.source-layer=true",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@Import(SourceCitationCascadeHttpTestBase.Scripted.class)
@ActiveProfiles("test")
class SourceCitationCascadeFlagHttpTest extends SourceCitationCascadeHttpTestBase {

  @Test
  void forgettingASourceFlagsTheFactThatCitesIt() throws Exception {
    var user = "flag-plain";
    var factId = storeFact(user);
    var sourceId = sourceOf(user, factId);

    forgetSources(user);

    assertThat(isCurrent(stored(user, sourceId))).isFalse();
    var fact = stored(user, factId);
    assertThat(isCurrent(fact)).isTrue();
    assertThat(fact.metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, sourceId);
    assertThat(staleSourceItems(user, factId)).hasSize(1);
  }

  /**
   * An edit stays derived from the source (owner decision 2026-12-08): a human's new text over the
   * fact keeps {@code sourceId}, drops {@code sourceSpan} (its offsets were found for the old
   * text), and is flagged with a review item when the source is forgotten.
   */
  @Test
  void aHumanEditKeepsTheCitationDropsTheSpanAndIsFlaggedWhenTheSourceIsForgotten()
      throws Exception {
    var user = "flag-edit";
    var factId = storeFact(user);
    var sourceId = sourceOf(user, factId);
    assertThat(stored(user, factId).metadata()).containsKey(SourceLayer.SOURCE_SPAN_KEY);

    var editId = editAsHuman(user, factId, EDITED);

    var edit = stored(user, editId);
    assertThat(edit.content()).isEqualTo(EDITED);
    assertThat(edit.metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, sourceId)
        .doesNotContainKey(SourceLayer.SOURCE_SPAN_KEY);

    forgetSources(user);

    edit = stored(user, editId);
    assertThat(isCurrent(edit)).isTrue();
    assertThat(edit.metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, sourceId);
    assertThat(staleSourceItems(user, editId)).hasSize(1);
  }

  /** The same text re-stored by a human keeps the citation and the span, and is flagged alike. */
  @Test
  void aSameTextHumanUpdateKeepsCitationAndSpanAndIsFlaggedWhenTheSourceIsForgotten()
      throws Exception {
    var user = "flag-same";
    var factId = storeFact(user);
    var sourceId = sourceOf(user, factId);
    var span = stored(user, factId).metadata().get(SourceLayer.SOURCE_SPAN_KEY);

    var editId = editAsHuman(user, factId, TEXT);

    var edit = stored(user, editId);
    assertThat(edit.metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, sourceId)
        .containsEntry(SourceLayer.SOURCE_SPAN_KEY, span);

    forgetSources(user);

    edit = stored(user, editId);
    assertThat(isCurrent(edit)).isTrue();
    assertThat(edit.metadata()).containsEntry(Derivation.STALE_SOURCE_KEY, sourceId);
    assertThat(staleSourceItems(user, editId)).hasSize(1);
  }
}
