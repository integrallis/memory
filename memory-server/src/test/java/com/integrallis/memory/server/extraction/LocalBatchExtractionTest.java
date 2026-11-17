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
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * #32/#184: batch extraction over a shared system prompt — same instruction, multiple documents,
 * same parser. Tests that the batch path sends the system prompt once and reuses it for all user
 * texts, and that the produced facts are identical to the per-text path.
 */
class LocalBatchExtractionTest {

  private final List<String[]> asked = new ArrayList<>();

  /** A counting stub that cycles through answers so repeated access never fails. */
  private ChatModel counting(String... answers) {
    var answersList = java.util.Arrays.asList(answers);
    return new ChatModel() {
      private int idx = 0;

      @Override
      public String id() {
        return "modeljars:test:model:1";
      }

      @Override
      public List<String> completeBatch(String system, List<String> users, int maxTokens) {
        var results = new ArrayList<String>(users.size());
        for (String user : users) {
          asked.add(new String[] {system, user, Integer.toString(maxTokens)});
          results.add(answersList.get(idx++ % answersList.size()));
        }
        return results;
      }

      @Override
      public String complete(String system, String user, int maxTokens) {
        asked.add(new String[] {system, user, Integer.toString(maxTokens)});
        return answersList.get(idx++ % answersList.size());
      }
    };
  }

  @Test
  void batchExtractUsesSharedSystemPromptForAllTexts() {
    var extractor =
        new LocalFactExtractor(
            counting(
                "Steve Jobs | birthplace | one | San Francisco | Steve Jobs was born in San Francisco.\n"
                    + "Apple | headquarters | one | Cupertino | Apple is headquartered in Cupertino.",
                "Dale Evans | spouse | one | Roy Rogers | Dale Evans married Roy Rogers."),
            PredicateResolver.morphologyOnly(),
            512);

    var factsPerText =
        extractor.extractBatch(
            List.of(
                "Steve Jobs was born in San Francisco and Apple is headquartered in Cupertino.",
                "Dale Evans married Roy Rogers."),
            List.of("birthplace"));

    // Two texts → two lists of facts
    assertThat(factsPerText).hasSize(2);
    assertThat(factsPerText.get(0))
        .isEqualTo(
            LlmFactExtractor.parse(
                "Steve Jobs | birthplace | one | San Francisco | Steve Jobs was born in San Francisco.\n"
                    + "Apple | headquarters | one | Cupertino | Apple is headquartered in Cupertino.",
                PredicateResolver.morphologyOnly()));
    assertThat(factsPerText.get(1))
        .isEqualTo(
            LlmFactExtractor.parse(
                "Dale Evans | spouse | one | Roy Rogers | Dale Evans married Roy Rogers.",
                PredicateResolver.morphologyOnly()));

    // All calls used the same system prompt (shared prefix)
    var systemPrompts = asked.stream().map(a -> a[0]).distinct().collect(Collectors.toList());
    assertThat(systemPrompts).hasSize(1);
    assertThat(systemPrompts.get(0))
        .isEqualTo(LlmFactExtractor.instruction(List.of("birthplace"), ExtractionSalience.ALL));
  }

  @Test
  void batchExtractResultEqualsSequentialPerTextExtract() {
    var answers =
        List.of(
            "A | x | one | B | A is B.", "C | x | one | D | C is D.", "E | x | one | F | E is F.");

    // Separate extractors so each path gets fresh model state — what we are asserting is that
    // the batch path produces the same parsed facts as the sequential path, not that a model
    // stub that consumes answers is reusable across both paths.
    var batchExtractor =
        new LocalFactExtractor(cycling(answers), PredicateResolver.morphologyOnly(), 512);
    var seqExtractor =
        new LocalFactExtractor(cycling(answers), PredicateResolver.morphologyOnly(), 512);

    var batchResults =
        batchExtractor.extractBatch(List.of("A is B.", "C is D.", "E is F."), List.of("x"));

    var sequentialResults =
        List.of(
            seqExtractor.extract("A is B.", List.of("x")),
            seqExtractor.extract("C is D.", List.of("x")),
            seqExtractor.extract("E is F.", List.of("x")));

    assertThat(batchResults).isEqualTo(sequentialResults);
  }

  private ChatModel cycling(java.util.List<String> answers) {
    return new ChatModel() {
      private int idx = 0;

      @Override
      public String id() {
        return "modeljars:test:model:1";
      }

      @Override
      public List<String> completeBatch(String system, List<String> users, int maxTokens) {
        return users.stream().map(u -> answers.get(idx++ % answers.size())).toList();
      }

      @Override
      public String complete(String system, String user, int maxTokens) {
        return answers.get(idx++ % answers.size());
      }
    };
  }

  @Test
  void emptyBatchReturnsEmptyList() {
    var extractor = new LocalFactExtractor(counting(), PredicateResolver.morphologyOnly(), 512);

    assertThat(extractor.extractBatch(List.of(), List.of())).isEmpty();
    assertThat(extractor.calls()).isEqualTo(0);
  }

  @Test
  void batchCallsCountIsTracked() {
    var extractor =
        new LocalFactExtractor(
            counting("A | x | one | B | A is B."), PredicateResolver.morphologyOnly(), 512);

    extractor.extractBatch(List.of("A is B.", "A is B."), List.of("x"));
    // batchComplete is called once with 2 texts; then complete() counts 2 calls.
    assertThat(extractor.calls()).isEqualTo(2);
  }

  @Test
  void failingTextInBatchReturnsEmptyWithTrackedFailures() {
    var extractor =
        new LocalFactExtractor(
            new ChatModel() {
              @Override
              public String id() {
                return "modeljars:broken:1";
              }

              @Override
              public List<String> completeBatch(String system, List<String> users, int maxTokens) {
                return users.stream()
                    .map(
                        u -> {
                          if (u.contains("fail")) {
                            throw new IllegalStateException("out of memory");
                          }
                          return "ok";
                        })
                    .toList();
              }

              @Override
              public String complete(String system, String user, int maxTokens) {
                throw new IllegalStateException("out of memory");
              }
            },
            PredicateResolver.morphologyOnly(),
            0);

    var results =
        extractor.extractBatch(List.of("Text one.", "Text fail.", "Text three."), List.of("x"));

    // Every text returns empty because completeBatch throws on mid-batch failure
    assertThat(results).hasSize(3).allSatisfy(facts -> assertThat(facts).isEmpty());
    assertThat(extractor.callFailures()).isEqualTo(3); // three empty returns = 3 "failures"
  }
}
