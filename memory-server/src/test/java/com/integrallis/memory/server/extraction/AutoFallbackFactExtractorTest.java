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

import com.integrallis.memory.api.inference.FactExtractor;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #394: AutoFallbackFactExtractor — tries primary, falls back to secondary on failure or empty. */
class AutoFallbackFactExtractorTest {

  private static final FactExtractor.Fact FACT_A =
      FactExtractor.Fact.single("Jordan", "prefers", "email", "Jordan prefers email.");
  private static final FactExtractor.Fact FACT_B =
      FactExtractor.Fact.single("Jordan", "location", "Portland", "Jordan lives in Portland.");

  private static final FactExtractor ALWAYS_SUCCEEDS =
      new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return List.of(FACT_A);
        }

        @Override
        public String modelId() {
          return "primary";
        }
      };

  private static final FactExtractor ALWAYS_FAILS =
      new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          throw new RuntimeException("model not loaded");
        }

        @Override
        public String modelId() {
          return "failing";
        }
      };

  private static final FactExtractor ALWAYS_EMPTY =
      new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return List.of();
        }

        @Override
        public String modelId() {
          return "empty";
        }
      };

  private static final FactExtractor SECONDARY =
      new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return List.of(FACT_B);
        }

        @Override
        public String modelId() {
          return "secondary";
        }
      };

  @Test
  void primarySucceeds_returnsPrimaryResult() {
    var extractor = new AutoFallbackFactExtractor(ALWAYS_SUCCEEDS, SECONDARY);
    var result = extractor.extract("Jordan prefers email.");
    assertThat(result).containsExactly(FACT_A);
    assertThat(extractor.primaryCalls()).isEqualTo(1);
    assertThat(extractor.fallbackCalls()).isZero();
  }

  @Test
  void primaryFails_fallsBackToSecondary() {
    var extractor = new AutoFallbackFactExtractor(ALWAYS_FAILS, SECONDARY);
    var result = extractor.extract("Jordan prefers email.");
    assertThat(result).containsExactly(FACT_B);
    assertThat(extractor.primaryCalls()).isZero();
    assertThat(extractor.fallbackCalls()).isEqualTo(1);
  }

  @Test
  void primaryReturnsEmpty_forNonBlankText_fallsBack() {
    var extractor = new AutoFallbackFactExtractor(ALWAYS_EMPTY, SECONDARY);
    var result = extractor.extract("Jordan prefers email.");
    assertThat(result).containsExactly(FACT_B);
    assertThat(extractor.primaryCalls()).isOne();
    assertThat(extractor.fallbackCalls()).isOne();
  }

  @Test
  void primaryReturnsEmpty_forBlankText_doesNotFallback() {
    var extractor = new AutoFallbackFactExtractor(ALWAYS_EMPTY, SECONDARY);
    var result = extractor.extract("   ");
    assertThat(result).isEmpty();
    assertThat(extractor.primaryCalls()).isOne();
    assertThat(extractor.fallbackCalls()).isZero();
  }

  @Test
  void sameInstanceForPrimaryAndFallback_rejected() {
    assertThatThrownBy(() -> new AutoFallbackFactExtractor(SECONDARY, SECONDARY))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("different");
  }

  @Test
  void modelIdNamesBothSides() {
    var extractor = new AutoFallbackFactExtractor(ALWAYS_SUCCEEDS, SECONDARY);
    assertThat(extractor.modelId()).contains("primary").contains("fallback").contains("secondary");
  }
}
