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
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.inference.ChatModel;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #134: a local model is asked exactly what the hosted extractor asks, and parsed the same way. */
class LocalFactExtractorTest {

  private final List<String[]> asked = new ArrayList<>();

  private ChatModel answering(String answer) {
    return new ChatModel() {
      @Override
      public String id() {
        return "modeljars:test:model:1";
      }

      @Override
      public String complete(String system, String user, int maxTokens) {
        asked.add(new String[] {system, user, Integer.toString(maxTokens)});
        return answer;
      }
    };
  }

  @Test
  void theInstructionAndParserAreTheHostedExtractorsOwn() {
    var extractor =
        new LocalFactExtractor(
            answering(
                "Roy Rogers | spouse | one | Dale Evans | Roy Rogers married Dale Evans.\n"
                    + "not a fact line\n"
                    + "Roy Rogers | Hobbies | many | fishing | Roy Rogers liked fishing."),
            PredicateResolver.morphologyOnly(),
            512);

    var facts =
        extractor.extract("Roy Rogers married Dale Evans and liked fishing.", List.of("spouse"));

    assertThat(asked)
        .singleElement()
        .satisfies(
            call -> {
              assertThat(call[0])
                  .isEqualTo(
                      LlmFactExtractor.instruction(List.of("spouse"), ExtractionSalience.ALL));
              assertThat(call[1]).isEqualTo("Roy Rogers married Dale Evans and liked fishing.");
              assertThat(call[2]).isEqualTo("512");
            });
    assertThat(facts)
        .isEqualTo(
            LlmFactExtractor.parse(
                "Roy Rogers | spouse | one | Dale Evans | Roy Rogers married Dale Evans.\n"
                    + "not a fact line\n"
                    + "Roy Rogers | Hobbies | many | fishing | Roy Rogers liked fishing.",
                PredicateResolver.morphologyOnly()));
    assertThat(facts).hasSize(2);
    assertThat(facts.getFirst().subject()).isEqualTo("roy-rogers");
    assertThat(extractor.model()).isEqualTo("modeljars:test:model:1");
  }

  @Test
  void aListOrdinalCopiedIntoTheSubjectIsDroppedButANumericNameIsKept() {
    var facts =
        LlmFactExtractor.parse(
            "0. Steve Jobs | birthplace | one | San Francisco | Steve Jobs was born in San Francisco.\n"
                + "2004 NBA Draft | sport | one | basketball | The 2004 NBA Draft is basketball.",
            PredicateResolver.morphologyOnly());

    assertThat(facts).extracting(f -> f.subject()).containsExactly("steve-jobs", "2004-nba-draft");
  }

  @Test
  void aFailingModelExtractsNothingAndIsCounted() {
    var extractor =
        new LocalFactExtractor(
            new ChatModel() {
              @Override
              public String id() {
                return "modeljars:broken:1";
              }

              @Override
              public String complete(String system, String user, int maxTokens) {
                throw new IllegalStateException("out of memory");
              }
            },
            PredicateResolver.morphologyOnly(),
            0);

    assertThat(extractor.extract("Some text.")).isEmpty();
    assertThat(extractor.callFailures()).isEqualTo(1);
    assertThat(extractor.extract("  ")).isEmpty();
    assertThat(extractor.calls()).isEqualTo(1);
  }
}
