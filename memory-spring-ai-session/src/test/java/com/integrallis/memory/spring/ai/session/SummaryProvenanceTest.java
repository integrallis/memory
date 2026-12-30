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
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionResult;

class SummaryProvenanceTest {
  @Test
  void ordinaryFrameworkSummariesAreUntouched() {
    var events = events(List.of(new AssistantMessage("summary")));
    assertThat(SummaryProvenance.annotate(events)).isEqualTo(events);
  }

  @Test
  void mixedProducersDoNotBecomeASingleModelClaim() {
    var events = events(List.of(summary("one"), summary("two")));
    assertThat(SummaryProvenance.annotate(events)).isEqualTo(events);
  }

  @Test
  void unrelatedOrAbsentSummaryEventsCannotLabelTheBoundary() {
    var original = events(List.of(summary("one")));
    var boundary = original.getFirst();
    assertThat(SummaryProvenance.annotate(List.of(boundary))).containsExactly(boundary);
    var other = events(List.of(summary("two")));
    assertThat(SummaryProvenance.annotate(List.of(boundary, other.get(1))).getFirst())
        .isEqualTo(boundary);
  }

  @Test
  void anOpaqueCompactionPayloadStillRoundTripsUnchanged() {
    var event =
        SessionEvent.builder()
            .sessionId("s")
            .type(EventType.COMPACTION)
            .payload(Map.of("other", "payload"))
            .metadata("operator", "kept")
            .build();
    assertThat(SummaryProvenance.annotate(List.of(event))).containsExactly(event);
  }

  private static Message summary(String model) {
    return AssistantMessage.builder()
        .content("summary")
        .properties(
            Map.of(
                LocalSessionSummarizer.MODEL,
                "modeljars:fixture:" + model + ":1",
                LocalSessionSummarizer.ROUTE,
                "fixture"))
        .build();
  }

  private static List<SessionEvent> events(List<Message> summary) {
    var covered = SessionEvent.builder().sessionId("s").message(new UserMessage("source")).build();
    return new CompactionResult(List.of(covered), List.of(), List.of(), summary, 1, "window")
        .toEvents("s");
  }
}
