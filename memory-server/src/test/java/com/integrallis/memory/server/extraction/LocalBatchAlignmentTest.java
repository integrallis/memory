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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.inference.ChatModel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class LocalBatchAlignmentTest {
  private static final String FIRST = "Alpha | city | one | Phoenix | Alpha is in Phoenix.";
  private static final String SECOND = "Beta | city | one | Tempe | Beta is in Tempe.";
  private final List<String> sent = new ArrayList<>();

  private LocalFactExtractor extractor(List<String> answers, boolean strict) {
    return new LocalFactExtractor(
        new ChatModel() {
          @Override
          public String id() {
            return "test:batch";
          }

          @Override
          public String complete(String system, String user, int maxTokens) {
            throw new AssertionError("batch must stay batched");
          }

          @Override
          public List<String> completeBatch(String system, List<String> users, int maxTokens) {
            sent.addAll(users);
            return answers;
          }
        },
        PredicateResolver.morphologyOnly(),
        128,
        strict);
  }

  @Test
  void skippedInputsKeepTheirSlotsAndCannotReceiveAnotherDocumentsFacts() {
    var extractor = extractor(List.of(FIRST, SECOND), true);
    var result =
        extractor.extractBatch(
            Arrays.asList("", "Alpha source", null, "  ", "Beta source", ""), List.of());
    assertThat(result).hasSize(6);
    for (int i : new int[] {0, 2, 3, 5}) assertThat(result.get(i)).isEmpty();
    assertThat(result.get(1))
        .singleElement()
        .satisfies(f -> assertThat(f.subject()).isEqualTo("alpha"));
    assertThat(result.get(4))
        .singleElement()
        .satisfies(f -> assertThat(f.subject()).isEqualTo("beta"));
    assertThat(sent).containsExactly("Alpha source", "Beta source");
    assertThat(extractor.calls()).isEqualTo(2);
    assertThat(extractor.callFailures()).isZero();
  }

  @Test
  void whollyEmptyInputKeepsItsShapeWithoutCallingTheModel() {
    var extractor = extractor(List.of(), true);
    assertThat(extractor.extractBatch(Arrays.asList(null, "", "  "), List.of()))
        .hasSize(3)
        .allSatisfy(f -> assertThat(f).isEmpty());
    assertThat(sent).isEmpty();
    assertThat(extractor.calls()).isZero();
  }

  @Test
  void malformedBatchCannotBePartiallyAttributedInStrictMode() {
    for (List<String> answers :
        Arrays.asList(
            List.of(FIRST), List.of(FIRST, SECOND, FIRST), Arrays.asList(FIRST, null), null)) {
      var extractor = extractor(answers, true);
      assertThatThrownBy(
              () -> extractor.extractBatch(List.of("Alpha source", "Beta source"), List.of()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("batch failed");
      assertThat(extractor.calls()).isEqualTo(2);
      assertThat(extractor.callFailures()).isEqualTo(2);
    }
  }

  @Test
  void malformedBatchInLenientModeReturnsAnEmptySlotPerOriginalInput() {
    for (List<String> answers :
        Arrays.asList(
            List.of(FIRST), List.of(FIRST, SECOND, FIRST), Arrays.asList(FIRST, null), null)) {
      var extractor = extractor(answers, false);
      assertThat(
              extractor.extractBatch(
                  Arrays.asList("", "Alpha source", null, "Beta source"), List.of()))
          .hasSize(4)
          .allSatisfy(f -> assertThat(f).isEmpty());
      assertThat(extractor.calls()).isEqualTo(2);
      assertThat(extractor.callFailures()).isEqualTo(2);
    }
  }

  @Test
  void thrownBatchStillCountsAttemptsAndPreservesEmptySlots() {
    var extractor =
        new LocalFactExtractor(
            new ChatModel() {
              @Override
              public String id() {
                return "test:failed-batch";
              }

              @Override
              public String complete(String system, String user, int maxTokens) {
                throw new IllegalStateException("inference unavailable");
              }
            },
            PredicateResolver.morphologyOnly(),
            128,
            false);
    assertThat(
            extractor.extractBatch(
                Arrays.asList("", "Alpha source", null, "Beta source"), List.of()))
        .hasSize(4)
        .allSatisfy(f -> assertThat(f).isEmpty());
    assertThat(extractor.calls()).isEqualTo(2);
    assertThat(extractor.callFailures()).isEqualTo(2);
  }
}
