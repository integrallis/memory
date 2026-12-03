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
 * PR #451 re-review (head b25a253d): ordinary questions the fixed patterns still route past the
 * reranker (TEMPORAL or CONTRADICTION, both skipsRerank()). None asks when something happened or
 * whether a stored fact changed.
 */
class HeuristicIntentAdversarialTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        // "when" + auxiliary used for advice/conditions, not time
        "When should I use a mutex instead of a channel?",
        "When would a retry make the outage worse?",
        "When does the cache evict an entry?",
        // plausible-year range catching counts and durations
        "Does the queue drop messages after 2000 entries?",
        "Which timeout fits in 2000 milliseconds?",
        // "what time" / "first time" in non-temporal phrases
        "What time zone is the cluster configured for?",
        "Which flags do I pass the first time I run the installer?",
        // only "to" is excluded after happened
        "What happened with the API key rotation policy?",
        // CONTRADICTION patterns are unchanged and also skip rerank
        "How do I resolve a merge conflict with main?",
        "Which packages are no longer maintained?",
        "How is a hash map different from before a resize?"
      })
  void ordinaryQuestionsAreNotRoutedPastTheReranker(String query) {
    assertThat(new HeuristicIntentClassifier().classify(query).skipsRerank())
        .as("%s -> %s", query, new HeuristicIntentClassifier().classify(query))
        .isFalse();
  }
}
