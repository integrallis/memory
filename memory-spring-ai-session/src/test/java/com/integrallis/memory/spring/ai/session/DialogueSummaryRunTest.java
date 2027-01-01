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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.compaction.ChatModelSummarizer;

/**
 * The #447 dialogue runner scores each summary against {@link DialogueSummaryRun#premise}; these
 * pin that premise to the conversation block Spring AI's own prompt carries, so the scorer checks
 * the summary against exactly what the model was shown.
 */
class DialogueSummaryRunTest {
  private static final List<String> LINES =
      List.of(
          "Hannah: Hey, do you have Betty's number?",
          "Amanda: Lemme check",
          "#Person1#: A line: with a colon");

  @Test
  void thePremiseIsTheConversationBlockSpringAiSends() {
    var seen = new AtomicReference<String>();
    var summarizer =
        ChatModelSummarizer.builder(
                prompt -> {
                  seen.set(prompt.getUserMessage().getText());
                  return new ChatResponse(List.of(new Generation(new AssistantMessage("s"))));
                })
            .build();
    summarizer.summarize(DialogueSummaryRun.request(LINES));
    var sent = seen.get();
    var block = "=== CONVERSATION TO SUMMARIZE ===\n";
    assertThat(sent).contains(block + DialogueSummaryRun.premise(LINES));
    var after = sent.substring(sent.indexOf(block) + block.length());
    assertThat(after.substring(DialogueSummaryRun.premise(LINES).length()).strip())
        .isEqualTo("Please write the summary now:");
  }

  @Test
  void theKillCriterionWaitsForTwentyItemsThenStopsAboveTenPercent() {
    assertThat(DialogueSummaryRun.killed(19, 19)).isFalse();
    assertThat(DialogueSummaryRun.killed(20, 2)).isFalse();
    assertThat(DialogueSummaryRun.killed(20, 3)).isTrue();
    assertThat(DialogueSummaryRun.killed(100, 10)).isFalse();
    assertThat(DialogueSummaryRun.killed(100, 11)).isTrue();
  }
}
