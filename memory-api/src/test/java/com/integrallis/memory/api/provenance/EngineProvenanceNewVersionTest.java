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
package com.integrallis.memory.api.provenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What a new version of a record carries from the old one (#515 review): trust and verifications
 * describe the old text, so new text carries neither; the same text re-stored keeps both.
 */
class EngineProvenanceNewVersionTest {

  private static final Map<String, String> OLD =
      Map.of(
          "topics",
          "hr",
          Trust.TRUST_KEY,
          "AUTHORITATIVE",
          Trust.RAISED_BY_KEY,
          "crm-export",
          Verification.VERIFIED_KEY,
          "2099-01-01T00:00:00Z|auditor|CORROBORATED|",
          EngineProvenance.RESTATES_AGENTS,
          "a1",
          com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY,
          "src-1",
          com.integrallis.memory.api.model.SourceLayer.SOURCE_SPAN_KEY,
          "0:8");

  @Test
  void newTextCarriesNoTrustAndNoVerification() {
    var carried = EngineProvenance.forNewVersion(OLD, "old text", "new text");
    assertThat(carried)
        .containsEntry("topics", "hr")
        .doesNotContainKeys(
            Trust.TRUST_KEY,
            Trust.RAISED_BY_KEY,
            Verification.VERIFIED_KEY,
            EngineProvenance.RESTATES_AGENTS);
  }

  /** #266: new text keeps the citation and drops the span found for the old text. */
  @Test
  void newTextKeepsTheSourceCitationAndDropsItsSpan() {
    var carried = EngineProvenance.forNewVersion(OLD, "old text", "new text");
    assertThat(carried)
        .containsEntry(com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY, "src-1")
        .doesNotContainKey(com.integrallis.memory.api.model.SourceLayer.SOURCE_SPAN_KEY);
    assertThat(EngineProvenance.forNewVersion(OLD, "same", "same"))
        .containsEntry(com.integrallis.memory.api.model.SourceLayer.SOURCE_SPAN_KEY, "0:8");
  }

  @Test
  void theSameTextKeepsThem() {
    var carried = EngineProvenance.forNewVersion(OLD, "same", "same");
    assertThat(carried)
        .containsEntry(Trust.TRUST_KEY, "AUTHORITATIVE")
        .containsEntry(Trust.RAISED_BY_KEY, "crm-export")
        .containsKey(Verification.VERIFIED_KEY)
        .doesNotContainKey(EngineProvenance.RESTATES_AGENTS);
  }
}
