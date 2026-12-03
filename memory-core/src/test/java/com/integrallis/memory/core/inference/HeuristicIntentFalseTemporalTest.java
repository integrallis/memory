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
package com.integrallis.memory.core.inference;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * PR #451 review: with memory.server.retrieval.intent-gate=heuristic, TEMPORAL skips the reranker.
 * The TEMPORAL patterns have a leading \b and no trailing one, and match conditional "when" and
 * bare numerals, so procedural/factual queries where rerank matters are routed past it. The Spring
 * AI advisor and LangChain4j retriever pass the whole user turn as the query, which makes this
 * frequent.
 */
class HeuristicIntentFalseTemporalTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "What should I do when the build fails?",
        "Which region do I deploy to whenever I ship?",
        "How much memory does the job need running on 8 cores?",
        "Which flag sets the buffer in 4096 byte pages?",
        "What happened to the API key rotation policy?"
      })
  void nonTemporalQueriesDoNotSkipRerank(String query) {
    // Fails for each: classified TEMPORAL, so skipsRerank() is true.
    assertThat(new HeuristicIntentClassifier().classify(query).skipsRerank()).isFalse();
  }
}
