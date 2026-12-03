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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A labelled functional corpus for {@link HeuristicIntentClassifier} (#391, PR #451 reviews). With
 * the intent gate on, TEMPORAL and CONTRADICTION skip the reranker, and the Spring AI advisor and
 * LangChain4j retriever pass a whole user turn as the query, so a false skip is a lost rerank on an
 * ordinary question while a missed skip only costs a rerank. The gate is therefore conservative: it
 * skips only on high-precision patterns, and any doubt means rerank.
 *
 * <p>Required precision, per class: <b>zero false skips</b> on every group that must rerank
 * (conditional "when", numerals and sizes, "what happened to/with", temporal-sounding questions the
 * patterns deliberately leave alone, and the two adversarial groups). Recall is not required beyond
 * the two "skipped" groups, which pin the patterns that do skip.
 *
 * <p>A functional corpus, not a benchmark: the queries were written to exercise the patterns, and
 * passing it says the rules do what they claim on these phrasings, nothing about accuracy on real
 * traffic.
 */
class HeuristicIntentCorpusTest {

  /** The minimal temporal skip set: "when did/was/were", "how long ago", a calendar date. */
  static final List<String> TEMPORAL_SKIPPED =
      List.of(
          "When did Jordan prefer email?",
          "When was the release shipped?",
          "When were the keys last rotated?",
          "How long ago did we rotate the keys?",
          "What did Dana say on 3 March?",
          "Was the outage on 2026-01-14 resolved?");

  /** The minimal contradiction skip set: "is that still true", "does this contradict". */
  static final List<String> CONTRADICTION_SKIPPED =
      List.of("Is that still true?", "Does this contradict what Riley said?");

  /**
   * About time, and some of them plainly temporal, but outside the minimal skip set: reranked. The
   * gate is deliberately narrow (PR #451 final check), so these are the recall it gives up.
   */
  static final List<String> TEMPORAL_LEFT_TO_RERANK =
      List.of(
          "When is the next audit?",
          "when will the migration finish",
          "What time is the standup?",
          "What broke the last time we deployed?",
          "What is scheduled for Friday?",
          "What happened on Monday?",
          "What did we decide in 2024?",
          "Which incidents occurred during the outage?",
          "Which changes landed since 2023?",
          "What date was the contract signed?",
          "What happened during the migration?");

  /** About change, some of them plainly so, but outside the minimal skip set: reranked. */
  static final List<String> CONTRADICTION_LEFT_TO_RERANK =
      List.of(
          "Did that change?",
          "Has Jordan's address changed?",
          "Is it still the case that Dana leads the team?");

  static final List<String> CONDITIONAL_WHEN =
      List.of(
          "What should I do when the build fails?",
          "Which region do I deploy to whenever I ship?",
          "When I open a pull request, which checks run?",
          "How do I reset my token when it expires?",
          "Whenever the cache is cold, what is slow?",
          "What happens when two writers conflict?",
          "Explain what to check when a test is flaky.",
          "Which logs matter when the server will not start?");

  static final List<String> NUMERALS_UNITS_SIZES =
      List.of(
          "How much memory does the job need running on 8 cores?",
          "Which flag sets the buffer in 4096 byte pages?",
          "Set the request timeout to 30 seconds.",
          "Is a 2048 token context enough for the summary?",
          "Which instance has 16 GB on 4 nodes?",
          "Does the service listen on 8080?",
          "Store the vectors in 2048 dimensions.",
          "Run the batch on 2 GPUs with 24 GB each.",
          "Which plan includes 100 seats in 3 regions?",
          "Keep the index in 1500 shards.");

  static final List<String> WHAT_HAPPENED_TO =
      List.of(
          "What happened to the API key rotation policy?",
          "what happened to the staging cluster",
          "Tell me what happened to the old billing module.",
          "What happened to Riley's onboarding checklist?");

  /** Adversarial for TEMPORAL: review rounds 2 and 3 (eight, three) and six more. */
  static final List<String> ADVERSARIAL_TEMPORAL =
      List.of(
          "When should I use a mutex instead of a channel?",
          "When would a retry make the outage worse?",
          "When does the cache evict an entry?",
          "Does the queue drop messages after 2000 entries?",
          "Which timeout fits in 2000 milliseconds?",
          "What time zone is the cluster configured for?",
          "Which flags do I pass the first time I run the installer?",
          "What happened with the API key rotation policy?",
          "When should we page the on-call engineer?",
          "When are retries safe to enable?",
          "Does the loop stop after 2010 iterations?",
          "What time complexity does the sort have?",
          "Explain what happened with the deploy script.",
          "How do I set the first time password?",
          "Explain what happened in the stack trace.",
          "Which error occurred in the parser module?",
          "What happened at the boundary when the index overflowed?");

  /** Adversarial for CONTRADICTION: review rounds 2 and 3 (three, two) and six more. */
  static final List<String> ADVERSARIAL_CONTRADICTION =
      List.of(
          "How do I resolve a merge conflict with main?",
          "Which packages are no longer maintained?",
          "How is a hash map different from before a resize?",
          "How do I fix a dependency conflict with Spring?",
          "Which endpoints no longer accept XML?",
          "Is the opposite of a debounce a throttle?",
          "Prove it by contradiction.",
          "What changed in the release notes format?",
          "Did it change the output format of the CLI?",
          "Which files did this change?",
          "This commit touched the parser; what did it change?");

  @Test
  void theSkippedGroupsSkip() {
    var classifier = new HeuristicIntentClassifier();
    var wrong = new ArrayList<String>();
    TEMPORAL_SKIPPED.forEach(
        q -> {
          if (classifier.classify(q) != Intent.TEMPORAL) {
            wrong.add(q + " -> " + classifier.classify(q) + ", expected TEMPORAL");
          }
        });
    CONTRADICTION_SKIPPED.forEach(
        q -> {
          if (classifier.classify(q) != Intent.CONTRADICTION) {
            wrong.add(q + " -> " + classifier.classify(q) + ", expected CONTRADICTION");
          }
        });
    assertThat(wrong).as("missed skips").isEmpty();
  }

  @Test
  void zeroFalseSkipsOnEveryGroupThatMustRerank() {
    var classifier = new HeuristicIntentClassifier();
    var falseSkips = new ArrayList<String>();
    for (var group :
        List.of(
            TEMPORAL_LEFT_TO_RERANK,
            CONTRADICTION_LEFT_TO_RERANK,
            CONDITIONAL_WHEN,
            NUMERALS_UNITS_SIZES,
            WHAT_HAPPENED_TO,
            ADVERSARIAL_TEMPORAL,
            ADVERSARIAL_CONTRADICTION)) {
      for (var q : group) {
        if (classifier.classify(q).skipsRerank()) {
          falseSkips.add(q + " -> " + classifier.classify(q));
        }
      }
    }
    assertThat(falseSkips).as("false skips").isEmpty();
  }

  @Test
  void theCorpusHasTheGroupSizesThePrBodyReports() {
    assertThat(TEMPORAL_SKIPPED).hasSize(6);
    assertThat(CONTRADICTION_SKIPPED).hasSize(2);
    assertThat(TEMPORAL_LEFT_TO_RERANK).hasSize(11);
    assertThat(CONTRADICTION_LEFT_TO_RERANK).hasSize(3);
    assertThat(CONDITIONAL_WHEN).hasSize(8);
    assertThat(NUMERALS_UNITS_SIZES).hasSize(10);
    assertThat(WHAT_HAPPENED_TO).hasSize(4);
    assertThat(ADVERSARIAL_TEMPORAL).hasSize(17);
    assertThat(ADVERSARIAL_CONTRADICTION).hasSize(11);
  }
}
