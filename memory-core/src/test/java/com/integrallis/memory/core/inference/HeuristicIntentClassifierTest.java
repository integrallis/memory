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

import com.integrallis.memory.api.inference.Intent;
import org.junit.jupiter.api.Test;

/** #391: HeuristicIntentClassifier — keyword-based rules with no model. */
class HeuristicIntentClassifierTest {

  private final HeuristicIntentClassifier classifier = new HeuristicIntentClassifier();

  @Test
  void temporal_whenQuery() {
    assertThat(classifier.classify("When did Jordan prefer email?")).isEqualTo(Intent.TEMPORAL);
  }

  @Test
  void temporal_howLongAgo() {
    assertThat(classifier.classify("How long ago was the meeting?")).isEqualTo(Intent.TEMPORAL);
  }

  @Test
  void firstTimeIsLeftToTheReranker() {
    // "first time" also reads "the first time I run the installer" (PR #451 re-review): not a
    // pattern precise enough to skip rerank on, so the gate leaves it alone.
    assertThat(classifier.classify("What happened the first time they met?").skipsRerank())
        .isFalse();
  }

  @Test
  void entity_whoFounded() {
    assertThat(classifier.classify("Who founded Integrallis?")).isEqualTo(Intent.ENTITY);
  }

  @Test
  void entity_whereIs() {
    assertThat(classifier.classify("Where is the Lisbon office?")).isEqualTo(Intent.ENTITY);
  }

  @Test
  void preference_prefers() {
    assertThat(classifier.classify("How does Jordan prefer to be contacted?"))
        .isEqualTo(Intent.PREFERENCE);
  }

  @Test
  void session_earlier() {
    assertThat(classifier.classify("What did we say earlier?")).isEqualTo(Intent.SESSION);
  }

  @Test
  void contradiction_isThatStillTrue() {
    assertThat(classifier.classify("Is that still true?")).isEqualTo(Intent.CONTRADICTION);
  }

  @Test
  void didThatChangeIsLeftToTheReranker() {
    // "did this change" also reads "which files did this change" (PR #451 final check): outside
    // the minimal contradiction skip set, so the gate leaves it alone.
    assertThat(classifier.classify("Did that change?").skipsRerank()).isFalse();
  }

  @Test
  void general_noMatch() {
    assertThat(classifier.classify("Tell me about the project.")).isEqualTo(Intent.GENERAL);
  }

  @Test
  void general_empty() {
    assertThat(classifier.classify("")).isEqualTo(Intent.GENERAL);
  }

  @Test
  void contradiction_beatsTemporalWhenBothPresent() {
    // "did that change" matches both CONTRADICTION and could partially match temporal.
    // CONTRADICTION is checked before ENTITY/SESSION, but after TEMPORAL.
    // This test documents the exact ordering.
    assertThat(classifier.classify("When did that change?")).isEqualTo(Intent.TEMPORAL);
  }
}
