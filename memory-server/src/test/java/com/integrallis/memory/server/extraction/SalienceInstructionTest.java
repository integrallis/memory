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
package com.integrallis.memory.server.extraction;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.extraction.ExtractionSalience;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #269: the extraction instruction changes with salience. */
class SalienceInstructionTest {

  @Test
  void allSalienceIncludesExtractEveryFactualClaim() {
    var inst = LlmFactExtractor.instruction(List.of(), ExtractionSalience.ALL);
    assertThat(inst).containsIgnoringCase("Extract every factual claim");
  }

  @Test
  void worthRememberingSalienceIncludesWorthRememberingClause() {
    var inst = LlmFactExtractor.instruction(List.of(), ExtractionSalience.WORTH_REMEMBERING);
    assertThat(inst).containsIgnoringCase("worth remembering");
  }

  @Test
  void salienceChangesTheInstructionHash() {
    var allHash =
        com.integrallis.memory.api.provenance.Construction.sha256(
            LlmFactExtractor.instruction(List.of(), ExtractionSalience.ALL));
    var salientHash =
        com.integrallis.memory.api.provenance.Construction.sha256(
            LlmFactExtractor.instruction(List.of(), ExtractionSalience.WORTH_REMEMBERING));
    assertThat(allHash).isNotEqualTo(salientHash);
  }

  @Test
  void knownPredicatesAreIncludedRegardlessOfSalience() {
    var withKnown =
        LlmFactExtractor.instruction(
            List.of("location", "employer"), ExtractionSalience.WORTH_REMEMBERING);
    assertThat(withKnown).contains("location, employer");
  }
}
