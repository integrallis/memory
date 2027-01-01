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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SourceTurnErasureTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "shared");
  private static final MemoryScope SESSION = SCOPE.withSession("thread");
  private static final Principal OPERATOR = Principal.user("shared", "acme");
  private static final Instant AT = Instant.parse("2026-12-30T00:00:00Z");
  private static final Embedder EMBEDDER =
      new Embedder() {
        public int dimension() {
          return 2;
        }

        public float[] embed(String text) {
          return new float[] {1, 0};
        }
      };

  private static Memory.Builder builder() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(Clock.fixed(AT, ZoneOffset.UTC))
        .purgeScheduling(false);
  }

  private static void seed(Memory memory) {
    append(memory, "private", "Willowglass private source", "dana");
    append(memory, "decision", "Keep the launch decision", "dana");
    append(memory, "other", "Keep another author's message", "tom");
    remember(
        memory,
        "private-record",
        "private",
        MemoryType.EPISODIC,
        "dana",
        "Willowglass private fact");
    remember(
        memory,
        "decision-record",
        "decision",
        MemoryType.SEMANTIC,
        "dana",
        "Keep the decision fact");
    remember(memory, "other-record", "other", MemoryType.EPISODIC, "tom", "Keep the other fact");
  }

  private static void append(Memory memory, String id, String text, String author) {
    memory
        .sessions()
        .append(
            SESSION,
            MemoryMessage.user(text, AT).withId(id),
            AT,
            Trust.REPORTED,
            Map.of("author", author));
  }

  private static void remember(
      Memory memory, String id, String turn, MemoryType type, String author, String text) {
    var incarnation =
        memory
            .sessions()
            .get(SESSION, AT)
            .orElseThrow()
            .data()
            .get(WorkingMemorySessions.INCARNATION_KEY);
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                id,
                SESSION,
                type,
                text,
                Map.of(
                    "author",
                    author,
                    WorkingMemorySessions.SOURCE_TURNS,
                    turn,
                    WorkingMemorySessions.SOURCE_SESSION,
                    incarnation),
                AT),
            new float[] {1, 0});
  }

  private static void erase(Memory memory) {
    memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.of("episodic"), "offboard");
  }

  private static void assertKept(Memory memory) {
    assertThat(memory.engine().records(SCOPE))
        .extracting(MemoryRecord::id)
        .containsExactlyInAnyOrder("decision-record", "other-record");
    assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages())
        .extracting(MemoryMessage::id)
        .containsExactly("decision", "other");
  }

  private static void say(Memory memory, MemoryMessage.Role role, String id, String text) {
    memory
        .sessions()
        .append(SESSION, MemoryMessage.of(role, text, AT).withId(id), AT, Trust.REPORTED);
  }

  private static java.util.List<String> transcriptIds(Memory memory) {
    return memory.sessions().get(SESSION, AT).orElseThrow().messages().stream()
        .map(MemoryMessage::id)
        .toList();
  }

  /**
   * #460: an unlinked assistant turn is an erased turn's answer only when nothing makes it
   * doubtful. Another speaker asking first, a tool turn in between, or a partial answer followed by
   * the final one leave it undecidable, and the erasure refuses before mutation rather than guess.
   */
  @ParameterizedTest
  @ValueSource(strings = {"another-speaker-first", "tool-between", "partial-then-final"})
  void anUnlinkedAnswerThatMayNotBeTheErasedTurnsRefuses(String shape) {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      switch (shape) {
        case "another-speaker-first" -> {
          append(memory, "tom-q", "Tom asks about the build", "tom");
          say(memory, MemoryMessage.Role.ASSISTANT, "answer", "The build is green");
        }
        case "tool-between" -> {
          say(memory, MemoryMessage.Role.TOOL, "tool", "lookup Willowglass");
          say(memory, MemoryMessage.Role.ASSISTANT, "answer", "Willowglass found");
        }
        case "partial-then-final" -> {
          say(memory, MemoryMessage.Role.ASSISTANT, "partial", "Willow");
          say(memory, MemoryMessage.Role.ASSISTANT, "final", "Willowglass noted");
        }
        default -> throw new AssertionError(shape);
      }
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * #460: an answer linked to its question when it was appended is that question's, however the
   * turns interleave: erasing Dana takes her question and her answer, and leaves Tom's.
   */
  @Test
  void aLinkedAnswerIsErasedWithItsQuestionWhateverInterleaves() {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      append(memory, "tom-q", "Tom asks about the build", "tom");
      var turns = memory.sessions().get(SESSION, AT).orElseThrow().messages();
      var danaQ = turns.get(0).turnId();
      var tomQ = turns.get(1).turnId();
      memory
          .sessions()
          .append(
              SESSION,
              MemoryMessage.assistant("Willowglass noted", AT).withId("dana-a"),
              AT,
              Trust.REPORTED,
              Map.of(),
              danaQ);
      memory
          .sessions()
          .append(
              SESSION,
              MemoryMessage.assistant("The build is green", AT).withId("tom-a"),
              AT,
              Trust.REPORTED,
              Map.of(),
              tomQ);
      var danaAnswer = turnIdOf(memory, "dana-a");
      memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard");
      assertThat(transcriptIds(memory)).containsExactly("tom-q", "tom-a");
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().data())
          .doesNotContainKey(WorkingMemorySessions.REPLY_TO_PREFIX + danaAnswer);
    }
  }

  private static String linkedAnswer(Memory memory, String id, String text, String question) {
    return memory
        .sessions()
        .append(
            SESSION,
            MemoryMessage.assistant(text, AT).withId(id),
            AT,
            Trust.REPORTED,
            Map.of(),
            question)
        .messages()
        .getLast()
        .turnId();
  }

  private static String turnIdOf(Memory memory, String id) {
    return memory.sessions().get(SESSION, AT).orElseThrow().messages().stream()
        .filter(turn -> turn.id().equals(id))
        .findFirst()
        .orElseThrow()
        .turnId();
  }

  /**
   * #836 rr4: a question with two linked answers and an unlinked assistant turn after them, before
   * the next user turn, refuses: the third may or may not be one more answer.
   */
  @Test
  void anUnlinkedTurnAfterLinkedAnswersRefuses() {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      var question = turnIdOf(memory, "dana-q");
      linkedAnswer(memory, "a1", "Willowglass one", question);
      linkedAnswer(memory, "a2", "Willowglass two", question);
      say(memory, MemoryMessage.Role.ASSISTANT, "a3", "Willowglass three");
      append(memory, "tom-q", "Tom asks about the build", "tom");
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr4 MIX and rr6 TU probes (one shape): Dana asks, Tom asks, Dana's linked answer arrives, then
   * an unlinked one. The unlinked turn may be Dana's second answer or Tom's: erasing either refuses
   * before mutation.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dana", "tom"})
  void anUnlinkedTurnAfterALateLinkedAnswerRefuses(String erased) {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      append(memory, "tom-q", "Tom asks about Brackenford217", "tom");
      linkedAnswer(memory, "dana-a", "Willowglass noted", turnIdOf(memory, "dana-q"));
      say(memory, MemoryMessage.Role.ASSISTANT, "either", "Willowglass or Brackenford217");
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, erased, Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr #861: with linked answers, a tool result between two of the question's linked answers (its
   * tool call and its final answer) is part of the reply and goes with it; Tom's exchange stays.
   */
  @Test
  void aToolResultBetweenLinkedAnswersIsErasedWithTheQuestion() {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      var question = turnIdOf(memory, "dana-q");
      linkedAnswer(memory, "call", "", question);
      say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
      linkedAnswer(memory, "final", "Willowglass is a badge", question);
      append(memory, "tom-q", "Tom asks about the build", "tom");
      linkedAnswer(memory, "tom-a", "The build is green", turnIdOf(memory, "tom-q"));
      memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard");
      assertThat(transcriptIds(memory)).containsExactly("tom-q", "tom-a");
    }
  }

  /**
   * rr #861: a tool result after the question's last linked answer (no final answer held), or one
   * after another speaker's turn, cannot be shown to be this question's: refused before mutation.
   */
  @ParameterizedTest
  @ValueSource(strings = {"no-final-answer", "after-another-speaker", "after-another-answer"})
  void aToolResultNotBetweenTheQuestionsLinkedAnswersRefuses(String shape) {
    try (var memory = builder().build()) {
      if (shape.equals("after-another-answer")) append(memory, "tom-q", "Tom asks", "tom");
      append(memory, "dana-q", "Willowglass private question", "dana");
      var question = turnIdOf(memory, "dana-q");
      linkedAnswer(memory, "call", "", question);
      if (shape.equals("after-another-answer")) {
        linkedAnswer(memory, "tom-a", "The build is green", turnIdOf(memory, "tom-q"));
        say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
        linkedAnswer(memory, "final", "Willowglass is a badge", question);
      } else if (shape.equals("after-another-speaker")) {
        append(memory, "tom-q", "Tom asks about the build", "tom");
        say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
        linkedAnswer(memory, "final", "Willowglass is a badge", question);
      } else {
        say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
      }
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr #861: an unlinked round trip that holds another question's linked answer may be that
   * question's as much as this one's: refused before mutation, and Tom's answer is kept.
   */
  @Test
  void anUnlinkedRoundTripHoldingAnotherQuestionsLinkedAnswerRefuses() {
    // Bound by call id, so only the linked answer inside the run makes it undecidable.
    try (var memory = withCallIds()) {
      append(memory, "tom-q", "Tom asks about the build", "tom");
      append(memory, "dana-q", "Willowglass private question", "dana");
      say(memory, MemoryMessage.Role.ASSISTANT, "call", "");
      calls(memory, "call", "c1");
      say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
      calls(memory, "result", "c1");
      linkedAnswer(memory, "tom-a", "The build is green", turnIdOf(memory, "tom-q"));
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr2 #861, with no tool-call ids kept (an adapter that keeps none, or older data): a tool result
   * cannot be bound to its call. Dana's call, then Tom's exchange, then a tool result and a final
   * answer: erasing either speaker refuses, changing nothing, rather than hand the result to
   * whichever run it happens to sit in.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dana", "tom"})
  void anUnboundToolResultPastAQuestionsRunRefusesErasingEitherSpeaker(String erased) {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      say(memory, MemoryMessage.Role.ASSISTANT, "call", "tool call lookup Willowglass");
      append(memory, "tom-q", "Tom asks about the build", "tom");
      say(memory, MemoryMessage.Role.ASSISTANT, "tom-a", "The build is green");
      say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
      say(memory, MemoryMessage.Role.ASSISTANT, "final", "Willowglass is a badge");
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, erased, Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  private static final String CALLS = "test.calls:";

  /** Records the tool-call ids {@code ids} on the turn {@code id}, under a registered prefix. */
  private static void calls(Memory memory, String id, String ids) {
    var turnId = turnIdOf(memory, id);
    memory.sessions().update(SESSION, AT, held -> held.withData(CALLS + turnId, ids));
  }

  private static Memory withCallIds() {
    var memory = builder().build();
    memory.sessions().registerTurnData(CALLS);
    memory.sessions().registerToolCallIds(CALLS, value -> java.util.Set.of(value.split(",")));
    return memory;
  }

  /**
   * rr2 #861, linked answers with call ids: a tool result between the question's linked call and
   * its final answer is the question's only when it answers that call. One answering another call,
   * or one answering the question's call after its final answer, refuses.
   */
  @ParameterizedTest
  @ValueSource(strings = {"answers-another-call", "after-the-final-answer", "bound"})
  void aLinkedRoundTripTakesOnlyTheResultsItsOwnCallsOpened(String shape) {
    try (var memory = withCallIds()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      var question = turnIdOf(memory, "dana-q");
      linkedAnswer(memory, "call", "", question);
      calls(memory, "call", "c1");
      if (shape.equals("after-the-final-answer")) {
        linkedAnswer(memory, "final", "Willowglass is a badge", question);
        append(memory, "tom-q", "Tom asks about the build", "tom");
        say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
        calls(memory, "result", "c1");
      } else {
        say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
        calls(memory, "result", shape.equals("bound") ? "c1" : "c2");
        linkedAnswer(memory, "final", "Willowglass is a badge", question);
        append(memory, "tom-q", "Tom asks about the build", "tom");
      }
      var before = transcriptIds(memory);
      if (shape.equals("bound")) {
        memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard");
        assertThat(transcriptIds(memory)).containsExactly("tom-q");
        return;
      }
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr3 #861, linked answers: Dana's and Tom's linked calls both carry "000000000" and are open at
   * once. Which call each result answers cannot be told: erasing either speaker refuses.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dana", "tom"})
  void linkedCallsWithARepeatedIdOpenAtOnceRefuseErasingEitherSpeaker(String erased) {
    try (var memory = withCallIds()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      append(memory, "tom-q", "Tom asks about the build", "tom");
      var dana = turnIdOf(memory, "dana-q");
      var tom = turnIdOf(memory, "tom-q");
      linkedAnswer(memory, "dana-call", "", dana);
      calls(memory, "dana-call", "000000000");
      linkedAnswer(memory, "tom-call", "", tom);
      calls(memory, "tom-call", "000000000");
      say(memory, MemoryMessage.Role.TOOL, "first", "lookup: the build is green");
      calls(memory, "first", "000000000");
      linkedAnswer(memory, "tom-final", "The build is green", tom);
      say(memory, MemoryMessage.Role.TOOL, "second", "lookup: Willowglass is a badge");
      calls(memory, "second", "000000000");
      linkedAnswer(memory, "dana-final", "Willowglass is a badge", dana);
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, erased, Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /**
   * rr3 #861, linked answers: inside Dana's trip, after her own linked call, a result bound to
   * Tom's linked call is Tom's, not hers: erasing Dana refuses rather than take it.
   */
  @Test
  void aLinkedTripHoldingAResultOfAnotherQuestionsCallRefuses() {
    try (var memory = withCallIds()) {
      append(memory, "tom-q", "Tom asks about the build", "tom");
      append(memory, "dana-q", "Willowglass private question", "dana");
      linkedAnswer(memory, "tom-call", "", turnIdOf(memory, "tom-q"));
      calls(memory, "tom-call", "c2");
      var dana = turnIdOf(memory, "dana-q");
      linkedAnswer(memory, "dana-call", "", dana);
      calls(memory, "dana-call", "c1");
      say(memory, MemoryMessage.Role.TOOL, "result", "lookup: the build is green");
      calls(memory, "result", "c2");
      linkedAnswer(memory, "dana-final", "Willowglass is a badge", dana);
      var before = transcriptIds(memory);
      assertThatThrownBy(
              () -> memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("answer");
      assertThat(transcriptIds(memory)).isEqualTo(before);
    }
  }

  /** With no ids, a round trip whose result sits in its own run is still erased whole. */
  @Test
  void anUnboundToolResultInItsOwnRunIsErasedWithTheFirstQuestion() {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      say(memory, MemoryMessage.Role.ASSISTANT, "call", "tool call lookup Willowglass");
      say(memory, MemoryMessage.Role.TOOL, "result", "lookup: Willowglass is a badge");
      say(memory, MemoryMessage.Role.ASSISTANT, "final", "Willowglass is a badge");
      append(memory, "tom-q", "Tom asks about the build", "tom");
      say(memory, MemoryMessage.Role.ASSISTANT, "tom-a", "The build is green");
      memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard");
      assertThat(transcriptIds(memory)).containsExactly("tom-q", "tom-a");
    }
  }

  /** A link can only join an assistant turn to a user turn of the same session. */
  @Test
  void aLinkToNoQuestionOrFromANonAssistantTurnIsRefused() {
    try (var memory = builder().build()) {
      append(memory, "dana-q", "Willowglass private question", "dana");
      var danaQ = memory.sessions().get(SESSION, AT).orElseThrow().messages().get(0).turnId();
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .append(
                          SESSION,
                          MemoryMessage.assistant("orphan", AT),
                          AT,
                          Trust.REPORTED,
                          Map.of(),
                          "no-such-turn"))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .append(
                          SESSION,
                          MemoryMessage.user("not an answer", AT),
                          AT,
                          Trust.REPORTED,
                          Map.of(),
                          danaQ))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(transcriptIds(memory)).containsExactly("dana-q");
    }
  }

  /**
   * #460: the reply to an erased turn goes with it, unless another author's retained record cites
   * the reply, which refuses before mutation: deleting it would remove that record's evidence.
   */
  @Test
  void aReplyAnotherAuthorsRecordCitesRefusesBeforeMutation() {
    try (var memory = builder().build()) {
      append(memory, "question", "Willowglass private question", "dana");
      memory
          .sessions()
          .append(
              SESSION,
              MemoryMessage.assistant("Willowglass answer", AT).withId("answer"),
              AT,
              Trust.REPORTED);
      remember(memory, "tom-record", "answer", MemoryType.EPISODIC, "tom", "Tom's note on it");
      assertThatThrownBy(() -> erase(memory))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("reply");
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages())
          .extracting(MemoryMessage::id)
          .containsExactly("question", "answer");
    }
  }

  /** #843: erasing a hidden turn removes its hidden mark with it; nothing names it afterwards. */
  @Test
  void anErasedHiddenTurnTakesItsHiddenMark() {
    try (var memory = builder().build()) {
      append(memory, "hidden", "Willowglass hidden words", "dana");
      append(memory, "other", "Keep another author's message", "tom");
      var hidden = memory.sessions().get(SESSION, AT).orElseThrow().messages().get(0);
      memory.sessions().hideTurns(SESSION, java.util.List.of(hidden), false, AT);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().data())
          .containsKey(com.integrallis.memory.api.model.WorkingMemory.hiddenKey(hidden));
      memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "offboard");
      var after = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThat(after.messages()).extracting(MemoryMessage::id).containsExactly("other");
      assertThat(after.data())
          .doesNotContainKey(com.integrallis.memory.api.model.WorkingMemory.hiddenKey(hidden));
    }
  }

  @Test
  void erasesSelectedSourceBytesAndRestoredCopiesWithoutErasingOtherAuthorsOrDecisions(
      @TempDir Path directory) throws Exception {
    byte[] backup;
    try (var memory = builder().persistentIn(directory).build()) {
      seed(memory);
    }
    backup = Files.readAllBytes(directory.resolve("sessions.log"));
    assertThat(new String(backup, java.nio.charset.StandardCharsets.UTF_8))
        .contains("Willowglass private source");
    try (var memory = builder().persistentIn(directory).build()) {
      erase(memory);
      assertKept(memory);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    assertThat(
            new String(
                Files.readAllBytes(directory.resolve("sessions.log")),
                java.nio.charset.StandardCharsets.UTF_8))
        .doesNotContain("Willowglass")
        .contains("Keep the launch decision");
    for (int restore = 0; restore < 2; restore++) {
      Files.write(directory.resolve("sessions.log"), backup);
      try (var memory = builder().persistentIn(directory).build()) {
        assertKept(memory);
        memory.purgePending();
        assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
      }
      assertThat(
              new String(
                  Files.readAllBytes(directory.resolve("sessions.log")),
                  java.nio.charset.StandardCharsets.UTF_8))
          .doesNotContain("Willowglass");
    }
  }

  @Test
  void restoredUnattributedAttachmentCannotBeReadOrCertifiedPurged() {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      // An attachment an earlier build wrote: linked to no turn.
      var content = "Willowglass old attachment";
      var attachment = WorkingMemorySessions.attachmentId(content);
      store.put(
          String.join(
              "\u001f",
              "wm-attachment",
              SESSION.segmentKey(),
              SESSION.sessionId().orElseThrow(),
              attachment),
          content);
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      store.keysWithPrefix("").stream()
          .filter(key -> key.startsWith("wm-attachment"))
          .forEach(store::delete);
      erase(memory);
      memory.purgePending();
      backup.forEach(store::put);
      assertThatThrownBy(() -> memory.sessions().attachment(SESSION, attachment))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThatThrownBy(memory::purgePending).isInstanceOf(RuntimeException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  /**
   * #460: an attachment linked to its turns goes with the last of them, and a restored copy is
   * hidden, reopens the purge, and is deleted by it, while one another turn links stays.
   */
  @Test
  void aLinkedAttachmentGoesWithItsErasedTurnAndARestoredCopyIsPurgedAgain() {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      var erased = memory.sessions().putAttachment(SESSION, "private", "Willowglass private image");
      var kept = memory.sessions().putAttachment(SESSION, "decision", "launch chart");
      var backup = new java.util.LinkedHashMap<String, String>();
      store
          .keysWithPrefix("wm-attachment")
          .forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      erase(memory);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(memory.sessions().attachment(SESSION, erased)).isEmpty();
      assertThat(memory.sessions().attachment(SESSION, kept)).contains("launch chart");
      assertThat(store.keysWithPrefix("")).noneMatch(key -> key.endsWith(erased));

      backup.forEach(store::put);
      assertThat(memory.sessions().attachment(SESSION, erased)).isEmpty();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(store.keysWithPrefix("")).noneMatch(key -> key.endsWith(erased));
      assertThat(memory.sessions().attachment(SESSION, kept)).contains("launch chart");
    }
  }

  @Test
  void restoredStagedSourceCopyIsDeletedAndCannotBeReintroduced() throws Exception {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      var key =
          java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(
                          ("id" + '\u001f' + "private")
                              .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                  0,
                  8);
      var copy =
          MemoryRecord.create(
              "staged-copy",
              SESSION,
              MemoryType.EPISODIC,
              "Willowglass staged private",
              Map.of(WorkingMemorySessions.EXTRACTED_FROM, key),
              AT);
      var held = memory.sessions().get(SESSION, AT).orElseThrow();
      memory.sessions().save(held.stage(copy));
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(k -> backup.put(k, store.get(k).orElseThrow()));
      memory.sessions().save(held);
      erase(memory);
      memory.purgePending();
      backup.forEach(store::put);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().staged()).isEmpty();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      memory.purgePending();
      assertThat(store.keysWithPrefix("").stream().map(k -> store.get(k).orElseThrow()))
          .noneMatch(value -> value.contains("Willowglass"));
      assertThatThrownBy(() -> memory.sessions().stage(SESSION, copy, AT, java.util.Map.of()))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  private static MemoryRecord stagedSource(String id, String source, String text) {
    try {
      var key =
          java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(
                          ("id" + '\u001f' + source)
                              .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                  0,
                  8);
      return MemoryRecord.create(
          id,
          SESSION,
          MemoryType.EPISODIC,
          text,
          Map.of(WorkingMemorySessions.EXTRACTED_FROM, key),
          AT);
    } catch (java.security.NoSuchAlgorithmException unavailable) {
      throw new AssertionError(unavailable);
    }
  }

  private static java.util.List<MemoryRecord> extractStaging(Memory memory) {
    return memory
        .sessions()
        .extractAndStage(
            SESSION,
            (messages, now) ->
                java.util.List.of(
                    new com.integrallis.memory.api.extraction.ExtractedMemory(
                        "episodic",
                        "Willowglass staged private",
                        java.util.List.of(),
                        java.util.List.of(),
                        Optional.empty(),
                        java.util.List.of("private")),
                    new com.integrallis.memory.api.extraction.ExtractedMemory(
                        "episodic",
                        "Keep another pending fact",
                        java.util.List.of(),
                        java.util.List.of(),
                        Optional.empty(),
                        java.util.List.of("other"))),
            AT);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void coveredStagingIsErasedAlongsideItsSourceAndSurvivesRepeatedRestore(
      boolean compact, @TempDir Path directory) throws Exception {
    MemoryRecord selected;
    MemoryRecord kept;
    try (var memory = builder().persistentIn(directory).build()) {
      seed(memory);
      var extracted = extractStaging(memory);
      selected = extracted.get(0);
      kept = extracted.get(1);
      if (compact) compactPrivateTurn(memory);
    }
    var backup = Files.readAllBytes(directory.resolve("sessions.log"));
    for (int attempt = 0; attempt < 3; attempt++) {
      if (attempt > 0) Files.write(directory.resolve("sessions.log"), backup);
      try (var memory = builder().persistentIn(directory).build()) {
        if (attempt == 0) erase(memory);
        assertKept(memory);
        assertThat(memory.sessions().get(SESSION, AT).orElseThrow().staged()).containsExactly(kept);
        assertThatThrownBy(
                () ->
                    memory
                        .sessions()
                        .save(memory.sessions().get(SESSION, AT).orElseThrow().stage(selected)))
            .isInstanceOf(IllegalStateException.class);
        memory.purgePending();
        assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
      }
      assertThat(Files.readString(directory.resolve("sessions.log")))
          .doesNotContain("Willowglass")
          .contains("Keep another pending fact");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"content", "sources", "session", "duplicate"})
  void modifyingAnExtractedCandidateInvalidatesItsCoverageBeforeErasure(String change) {
    try (var memory = builder().build()) {
      seed(memory);
      var extracted = extractStaging(memory);
      var window = memory.sessions().get(SESSION, AT).orElseThrow();
      var original = extracted.getFirst();
      var changed =
          switch (change) {
            case "content" ->
                MemoryRecord.create(
                    original.id(),
                    original.scope(),
                    original.typeId(),
                    "Caller replacement",
                    original.metadata(),
                    AT);
            case "sources" ->
                original.withMetadata(
                    WorkingMemorySessions.EXTRACTED_FROM,
                    extracted.getLast().metadata().get(WorkingMemorySessions.EXTRACTED_FROM));
            case "session" ->
                MemoryRecord.create(
                    original.id(),
                    SCOPE.withSession("another"),
                    original.typeId(),
                    original.content(),
                    original.metadata(),
                    AT);
            default -> original;
          };
      if (!change.equals("duplicate"))
        changed = changed.withoutMetadata(WorkingMemorySessions.EXTRACTED_SPEAKER);
      var replacement = window.withoutStaged(java.util.Set.of(original.id())).stage(changed);
      if (change.equals("duplicate")) replacement = replacement.stage(changed);
      memory.sessions().save(replacement);
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void copyingAnExtractedSpeakerToAnotherSessionIsRefusedBeforeMutation() {
    try (var memory = builder().build()) {
      seed(memory);
      var extracted = extractStaging(memory);
      var target = SCOPE.withSession("another");
      memory
          .sessions()
          .append(
              target,
              MemoryMessage.user("Another discussion", AT).withId("private"),
              AT,
              Trust.REPORTED,
              Map.of("author", "tom"));
      var held = memory.sessions().get(target, AT).orElseThrow();
      assertThatThrownBy(() -> memory.sessions().save(held.stage(extracted.getFirst())))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("only extraction stamps");
      assertThat(memory.sessions().get(target, AT)).contains(held);
      assertThatThrownBy(
              () -> memory.sessions().stage(target, extracted.getFirst(), AT, java.util.Map.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("only extraction stamps");
    }
  }

  @Test
  void candidateWithSelectedAndRetainedSourcesIsDeletedButBothRetainedOriginalsSurvive() {
    try (var memory = builder().build()) {
      seed(memory);
      var staged =
          memory
              .sessions()
              .extractAndStage(
                  SESSION,
                  (messages, now) ->
                      java.util.List.of(
                          new com.integrallis.memory.api.extraction.ExtractedMemory(
                              "episodic",
                              "Willowglass composite candidate",
                              java.util.List.of(),
                              java.util.List.of(),
                              Optional.empty(),
                              java.util.List.of("private", "decision"))),
                  AT);
      assertThat(staged).hasSize(1);
      erase(memory);
      assertKept(memory);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().staged()).isEmpty();
      memory.purgePending();
      append(memory, "fresh", "A fresh independently extracted fact", "tom");
      var later =
          memory
              .sessions()
              .extractAndStage(
                  SESSION,
                  (messages, now) ->
                      java.util.List.of(
                          new com.integrallis.memory.api.extraction.ExtractedMemory(
                              "episodic",
                              "Fresh candidate",
                              java.util.List.of(),
                              java.util.List.of(),
                              Optional.empty(),
                              java.util.List.of("fresh"))),
                  AT);
      assertThat(later).hasSize(1);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().staged())
          .containsExactlyElementsOf(later);
    }
  }

  @Test
  void restoredUnprovenStagingCannotHideBehindARetainedTurnOrRemainCertifiedPurged() {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      var held = memory.sessions().get(SESSION, AT).orElseThrow();
      memory
          .sessions()
          .stage(
              SESSION,
              stagedSource("unproven", "other", "Willowglass unproven private copy"),
              AT,
              java.util.Map.of());
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      memory.sessions().save(held);
      erase(memory);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      backup.forEach(store::put);
      assertThatThrownBy(() -> memory.sessions().get(SESSION, AT))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThatThrownBy(memory::purgePending).isInstanceOf(RuntimeException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  @Test
  void callerSuppliedValidSourcePointerDoesNotEstablishEngineCoverage() {
    try (var memory = builder().build()) {
      seed(memory);
      memory
          .sessions()
          .stage(
              SESSION,
              stagedSource("caller-note", "other", "Willowglass unproven private copy"),
              AT,
              java.util.Map.of());
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "unknown", "valid,", "valid,,valid", " valid"})
  void unknownOrMalformedStagingProvenanceRefusesBeforeMutation(String source) {
    try (var memory = builder().build()) {
      seed(memory);
      var known = stagedSource("pending-private", "private", "Willowglass staged private");
      var encoded =
          source.replace("valid", known.metadata().get(WorkingMemorySessions.EXTRACTED_FROM));
      memory
          .sessions()
          .stage(
              SESSION,
              known.withMetadata(WorkingMemorySessions.EXTRACTED_FROM, encoded),
              AT,
              java.util.Map.of());
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void failedTurnsAreStillErasedFromThePhysicalTranscript() {
    try (var memory = builder().build()) {
      seed(memory);
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      memory
          .sessions()
          .save(
              before.withMessages(
                  before.messages().stream()
                      .map(turn -> turn.id().equals("private") ? turn.markFailed() : turn)
                      .toList()));
      erase(memory);
      assertKept(memory);
    }
  }

  @Test
  void newIncarnationCanReuseTheSessionAndTurnIds() {
    try (var memory = builder().build()) {
      seed(memory);
      erase(memory);
      memory.sessions().delete(SESSION, AT);
      append(memory, "private", "A later unrelated message", "dana");
      erase(memory);
      memory.purgePending();
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("A later unrelated message");
    }
  }

  @Test
  void aSourceSharedWithARetainedDecisionRefusesBeforeMutation() {
    try (var memory = builder().build()) {
      seed(memory);
      remember(memory, "shared-decision", "private", MemoryType.SEMANTIC, "dana", "Kept decision");
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(4);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"wm.turnTrust.unattributed", "wm.turnTrust."})
  void opaqueDataUnderTrustPrefixRefusesBeforeMutation(String key) {
    try (var memory = builder().build()) {
      seed(memory);
      var before =
          memory
              .sessions()
              .get(SESSION, AT)
              .orElseThrow()
              .withData(key, "Willowglass opaque private data");
      memory.sessions().save(before);
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  private static void compactPrivateTurn(Memory memory) {
    memory
        .sessions()
        .update(
            SESSION,
            AT,
            window ->
                window
                    .withMaxTokens(1)
                    .withMessages(
                        window.messages().stream().map(turn -> turn.markPersisted(AT)).toList()));
    assertThat(
            memory
                .sessions()
                .compact(
                    SESSION, (texts, instruction) -> "Willowglass compacted private source", 2, AT))
        .isEqualTo(1);
  }

  @Test
  void erasesCompactedSourceAndRestoredSummaryWithoutDroppingRetainedDecisions(
      @TempDir Path directory) throws Exception {
    try (var memory = builder().persistentIn(directory).build()) {
      seed(memory);
      compactPrivateTurn(memory);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary())
          .contains("Willowglass compacted private source");
    }
    var backup = Files.readAllBytes(directory.resolve("sessions.log"));
    try (var memory = builder().persistentIn(directory).build()) {
      erase(memory);
      assertKept(memory);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary()).isEmpty();
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    assertThat(Files.readString(directory.resolve("sessions.log"))).doesNotContain("Willowglass");
    for (int restore = 0; restore < 2; restore++) {
      Files.write(directory.resolve("sessions.log"), backup);
      try (var memory = builder().persistentIn(directory).build()) {
        assertKept(memory);
        assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary()).isEmpty();
        assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PENDING);
        memory.purgePending();
        assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
            .isEqualTo(PurgeStatus.PURGED);
      }
      assertThat(Files.readString(directory.resolve("sessions.log"))).doesNotContain("Willowglass");
    }
  }

  @Test
  void secondCompactionRetainsEarlierSourcesAndSaveCannotReplaceTheProof() {
    try (var memory = builder().build()) {
      seed(memory);
      compactPrivateTurn(memory);
      assertThat(
              memory
                  .sessions()
                  .compact(
                      SESSION,
                      (texts, instruction) -> "Willowglass twice compacted with launch decision",
                      1,
                      AT))
          .isEqualTo(1);
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      var proof = before.data().get("wm.summarySources");
      assertThat(proof).isNotBlank();
      memory.sessions().save(before.withData("wm.summarySources", "caller-forged"));
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().data().get("wm.summarySources"))
          .isEqualTo(proof);
      erase(memory);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary()).isEmpty();
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages())
          .extracting(MemoryMessage::id)
          .containsExactly("other");
      assertThat(memory.engine().records(SCOPE))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("decision-record", "other-record");
    }
  }

  @Test
  void oldSummaryCannotBeReintroducedWhenErasureRunsDuringCompaction() {
    try (var memory = builder().build()) {
      seed(memory);
      compactPrivateTurn(memory);
      assertThat(
              memory
                  .sessions()
                  .compact(
                      SESSION,
                      (texts, instruction) -> {
                        erase(memory);
                        return "Willowglass concurrent summary";
                      },
                      1,
                      AT))
          .isZero();
      assertKept(memory);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary()).isEmpty();
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(
              memory
                  .sessions()
                  .compact(SESSION, (texts, instruction) -> "Retained launch decision", 1, AT))
          .isEqualTo(1);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().summary())
          .contains("Retained launch decision");
    }
  }

  @Test
  void arbitrarySummaryCannotAcquireAnotherSessionsProof() {
    try (var memory = builder().build()) {
      seed(memory);
      compactPrivateTurn(memory);
      var original = memory.sessions().get(SESSION, AT).orElseThrow();
      memory
          .sessions()
          .save(
              original
                  .withSummary("Caller supplied content")
                  .withData("wm.summarySources", original.data().get("wm.summarySources")));
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().data())
          .doesNotContainKey("wm.summarySources");
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void unrelatedCoveredSummaryInTheSamePartitionSurvivesErasure() {
    try (var memory = builder().build()) {
      seed(memory);
      var other = SCOPE.withSession("other-thread");
      memory
          .sessions()
          .append(
              other,
              MemoryMessage.user("Keep the other discussion", AT).withId("other-turn"),
              AT,
              Trust.REPORTED,
              Map.of("author", "tom"));
      memory
          .sessions()
          .update(
              other,
              AT,
              window ->
                  window
                      .withMaxTokens(1)
                      .withMessages(
                          window.messages().stream().map(turn -> turn.markPersisted(AT)).toList()));
      assertThat(
              memory
                  .sessions()
                  .compact(other, (texts, instruction) -> "Keep the other summary", 0, AT))
          .isEqualTo(1);
      erase(memory);
      assertKept(memory);
      assertThat(memory.sessions().get(other, AT).orElseThrow().summary())
          .contains("Keep the other summary");
    }
  }

  @Test
  void replacingACompactedSummaryCannotKeepItsOldSourceProof() {
    try (var memory = builder().build()) {
      seed(memory);
      compactPrivateTurn(memory);
      memory.sessions().update(SESSION, AT, window -> window.withSummary("Unknown replacement"));
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void opaqueSummaryRefusesBeforeMutation() {
    try (var memory = builder().build()) {
      seed(memory);
      var before =
          memory.sessions().get(SESSION, AT).orElseThrow().withSummary("Unknown source summary");
      memory.sessions().save(before);
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"private,", "private,,decision", " private", ","})
  void malformedSourceIdentityRefusesBeforeMutation(String source) {
    try (var memory = builder().build()) {
      seed(memory);
      remember(memory, "malformed", source, MemoryType.EPISODIC, "dana", "Unknown source");
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT)).contains(before);
      assertThat(memory.engine().records(SCOPE)).hasSize(4);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void ambiguousTurnIdentityRefusesBeforeMutation() {
    try (var memory = builder().build()) {
      seed(memory);
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      var turns = new java.util.ArrayList<>(before.messages());
      turns.add(
          MemoryMessage.user("Different content with the same identity", AT).withId("private"));
      memory.sessions().save(before.withMessages(turns));
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages()).hasSize(4);
      assertThat(memory.engine().records(SCOPE)).hasSize(3);
      assertThat(memory.erasurePurge().entries()).isEmpty();
    }
  }

  @Test
  void laterTurnsSurviveRetryAndCopiesCannotReuseTheErasedSource() {
    try (var memory = builder().build()) {
      seed(memory);
      var original =
          memory.engine().records(SCOPE).stream()
              .filter(record -> record.id().equals("private-record"))
              .findFirst()
              .orElseThrow();
      erase(memory);
      append(memory, "later", "Later personal message", "dana");
      remember(memory, "later-record", "later", MemoryType.EPISODIC, "dana", "Later fact");
      erase(memory);
      memory.purgePending();
      assertThat(memory.sessions().get(SESSION, AT).orElseThrow().messages())
          .extracting(MemoryMessage::id)
          .containsExactly("decision", "other", "later");
      assertThat(memory.engine().records(SCOPE))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("decision-record", "other-record", "later-record");
      var copy =
          MemoryRecord.create(
              "copy",
              SESSION,
              MemoryType.EPISODIC,
              "Copy of selected source",
              original.metadata(),
              AT);
      assertThatThrownBy(() -> memory.engine().remember(copy, new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
      assertThat(
              memory
                  .erasureStatus("acme", "offboard")
                  .orElseThrow()
                  .selection()
                  .orElseThrow()
                  .recordIds())
          .containsExactly("private-record");
    }
  }

  @Test
  void restoredOpaqueSummaryRefusesReadAndPurgeWithoutCertifyingErasure() {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      memory.sessions().save(before.withSummary("Willowglass compacted private source"));
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      memory.sessions().save(before);
      erase(memory);
      memory.purgePending();
      backup.forEach(store::put);
      assertThatThrownBy(() -> memory.sessions().get(SESSION, AT))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThatThrownBy(memory::purgePending).isInstanceOf(RuntimeException.class);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
    }
  }

  @Test
  void restoredSourceObservationInvalidatesAnOldPurgeCertificate() {
    var ledger = com.integrallis.memory.api.erasure.ErasureLedger.inMemory();
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().erasureLedger(ledger).sessionStore(store).build()) {
      seed(memory);
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      erase(memory);
      memory.purgePending();
      var old = memory.erasureStatus("acme", "offboard").orElseThrow();
      assertThat(old.purgeStatus()).isEqualTo(PurgeStatus.PURGED);
      backup.forEach(store::put);
      assertKept(memory);
      ledger.record(old);
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void failedSourceLedgerUpdateKeepsRawBytesAndRetriesTheFrozenSelection() {
    var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
    var delegate = com.integrallis.memory.api.erasure.ErasureLedger.inMemory();
    var ledger =
        new com.integrallis.memory.api.erasure.ErasureLedger() {
          public void record(com.integrallis.memory.api.erasure.ErasureCertificate entry) {
            if (fail.get()
                && entry.selection().map(value -> value.copyRevision() > 0).orElse(false))
              throw new IllegalStateException("injected source-ledger failure");
            delegate.record(entry);
          }

          public java.util.List<com.integrallis.memory.api.erasure.ErasureCertificate> entries() {
            return delegate.entries();
          }

          public void close() {
            delegate.close();
          }
        };
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().erasureLedger(ledger).sessionStore(store).build()) {
      seed(memory);
      assertThatThrownBy(() -> erase(memory)).isInstanceOf(IllegalStateException.class);
      assertThat(store.keysWithPrefix("").stream().map(key -> store.get(key).orElseThrow()))
          .anyMatch(value -> value.contains("Willowglass private source"));
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.BEGUN);
      assertThat(memory.purgePending()).isEmpty();
      fail.set(false);
      erase(memory);
      assertKept(memory);
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "offboard").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void matchingSourceAndRecordIdsInAnotherTenantStay() {
    try (var memory = builder().build()) {
      seed(memory);
      var original =
          memory.engine().records(SCOPE).stream()
              .filter(record -> record.id().equals("private-record"))
              .findFirst()
              .orElseThrow();
      var otherScope = MemoryScope.of("other-tenant", "shared").withSession("thread");
      memory
          .sessions()
          .append(
              otherScope,
              MemoryMessage.user("Other tenant's private source", AT).withId("private"),
              AT,
              Trust.REPORTED);
      var other =
          MemoryRecord.create(
              original.id(),
              otherScope,
              MemoryType.EPISODIC,
              "Other tenant's private fact",
              original.metadata(),
              AT);
      memory.engine().remember(other, new float[] {1, 0});
      erase(memory);
      memory.purgePending();
      assertThat(memory.engine().records(otherScope.segment()))
          .extracting(MemoryRecord::id)
          .containsExactly("private-record");
      assertThat(memory.sessions().get(otherScope, AT).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("Other tenant's private source");
    }
  }

  @Test
  void writerResumeFindsRestoredLongTermSourceCopies() {
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().documentStore(store).build()) {
      seed(memory);
      remember(memory, "restored-copy", "private", MemoryType.EPISODIC, "dana", "Willowglass copy");
      var backup = new java.util.LinkedHashMap<String, String>();
      store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
      store.keysWithPrefix("").stream()
          .filter(key -> key.endsWith("restored-copy"))
          .forEach(store::delete);
      erase(memory);
      memory.purgePending();
      backup.forEach(store::put);
      memory.erasurePurge().resume();
      assertKept(memory);
      memory.purgePending();
      assertThat(
              memory
                  .erasureStatus("acme", "offboard")
                  .orElseThrow()
                  .selection()
                  .orElseThrow()
                  .copyIds())
          .contains("restored-copy");
      assertThat(store.keysWithPrefix("").stream().map(key -> store.get(key).orElseThrow()))
          .noneMatch(value -> value.contains("Willowglass"));
    }
  }

  @Test
  void aSaveDroppingATurnDropsItsStampFromTheStore() {
    // A save that drops a turn drops its stamp with it (#460 re-review): no write leaves an
    // orphaned stamp naming words no longer held, for a later read or a backup to carry.
    var store = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
    try (var memory = builder().sessionStore(store).build()) {
      seed(memory);
      assertThat(store.keysWithPrefix("").stream().map(key -> store.get(key).orElseThrow()))
          .anyMatch(value -> value.contains("wm.turnAuthor.author.private"));
      var before = memory.sessions().get(SESSION, AT).orElseThrow();
      memory
          .sessions()
          .save(
              before.withMessages(
                  before.messages().stream()
                      .filter(turn -> !turn.id().equals("private"))
                      .toList()));
      assertThat(store.keysWithPrefix("").stream().map(key -> store.get(key).orElseThrow()))
          .noneMatch(value -> value.contains("wm.turnAuthor.author.private"));
      // Only Dana's decision turn is still hers.
      assertThat(memory.sessions().authoredTurns(SCOPE, "dana")).hasSize(1);
    }
  }
}
