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
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #460: who the capture listener attributes a user turn to. Unstamped unless the application
 * configures a speaker hook or declares each conversation one person's ({@code
 * speakerIsScopeSubject}); author erasure refuses a partition holding unstamped user turns. The
 * answer to an erased turn goes with it.
 */
class CaptureListenerAuthorshipTest {

  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-eng");
  private static final MemoryScope THREAD = CHANNEL.withSession("chat-1");
  private static final Principal OWNER = Principal.user("ch-eng", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(CLOCK).purgeScheduling(false).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** Answers by quoting the question, as a model restating the person's words would. */
  private static final class Quoting implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
      var last = request.messages().getLast();
      var said =
          last instanceof dev.langchain4j.data.message.UserMessage user ? user.singleText() : "";
      return ChatResponse.builder().aiMessage(AiMessage.from("You said: " + said)).build();
    }
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  private ConversationCaptureListener.Builder capture(Mode mode) {
    return ConversationCaptureListener.builder()
        .sessions(memory.sessions())
        .scopes(MemoryChatMemoryStore.defaultScopes("acme", "ch-eng"))
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode);
  }

  private static Assistant assistant(ConversationCaptureListener capture) {
    return AiServices.builder(Assistant.class)
        .chatModel(new Quoting())
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build();
  }

  private List<String> transcript() {
    return memory.sessions().get(THREAD, T0).orElseThrow().messages().stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @ParameterizedTest
  @MethodSource("modes")
  void withoutASpeakerTurnsAreNotStampedAndErasureRefuses(Mode mode) {
    assistant(capture(mode).build()).chat("chat-1", "Dana's leave is Quillmarsh562.");
    assertThat(memory.sessions().authoredTurns(CHANNEL, "ch-eng")).isEmpty();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "ch-eng", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("no author stamp");
    assertThat(transcript()).contains("Dana's leave is Quillmarsh562.");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aSinglePersonScopeIsTheSubjectsAndErasureTakesTheReply(Mode mode) {
    assistant(capture(mode).speakerIsScopeSubject().build())
        .chat("chat-1", "My badge is Quillmarsh562.");
    assertThat(memory.sessions().authoredTurns(CHANNEL, "ch-eng")).hasSize(1);
    memory.eraseRecords(OWNER, CHANNEL, "ch-eng", Optional.empty(), "offboard");
    assertThat(String.join("\n", transcript())).doesNotContain("Quillmarsh562");
  }

  @ParameterizedTest
  @MethodSource("modes")
  void theSpeakerHookAttributesEachTurnAndErasureTakesOnlyThatExchange(Mode mode) {
    var speaking = new AtomicReference<String>();
    var assistant =
        assistant(
            capture(mode)
                .speaker((memoryId, message) -> Principal.user(speaking.get(), "acme"))
                .build());
    speaking.set("dana");
    assistant.chat("chat-1", "Dana's badge is Quillmarsh562.");
    speaking.set("tom");
    assistant.chat("chat-1", "Tom booked Brackenford217.");

    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(1);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "tom")).hasSize(1);
    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard");
    assertThat(String.join("\n", transcript()))
        .doesNotContain("Quillmarsh562")
        .contains("Tom booked Brackenford217.", "You said: Tom booked Brackenford217.");
  }

  /**
   * A hook naming a principal of another tenant is refused: the turn is not captured (counted as a
   * capture failure) rather than stamped with a foreign tenant's principal.
   */
  @ParameterizedTest
  @MethodSource("modes")
  void aSpeakerOfAnotherTenantIsNotCaptured(Mode mode) {
    var capture =
        capture(mode).speaker((memoryId, message) -> Principal.user("dana", "globex")).build();
    assistant(capture).chat("chat-1", "Dana's leave is Quillmarsh562.");
    assertThat(capture.failures()).isPositive();
    assertThat(
            memory.sessions().get(THREAD, T0).map(session -> session.messages()).orElse(List.of()))
        .extracting(MemoryMessage::content)
        .doesNotContain("Dana's leave is Quillmarsh562.");
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).isEmpty();
  }

  /** The listener links each answer it records to the question it answers (#460). */
  @ParameterizedTest
  @MethodSource("modes")
  void eachAnswerIsLinkedToItsQuestion(Mode mode) {
    assistant(capture(mode).speakerIsScopeSubject().build()).chat("chat-1", "Where is the key?");
    var session = memory.sessions().get(THREAD, T0).orElseThrow();
    var question = session.messages().get(0);
    var answer = session.messages().get(1);
    assertThat(question.role()).isEqualTo(MemoryMessage.Role.USER);
    assertThat(answer.role()).isEqualTo(MemoryMessage.Role.ASSISTANT);
    assertThat(session.data())
        .containsEntry(
            com.integrallis.memory.core.WorkingMemorySessions.REPLY_TO_PREFIX + answer.turnId(),
            question.turnId());
  }

  @Test
  void aHookAndTheSinglePersonDeclarationTogetherAreRefused() {
    assertThatThrownBy(
            () ->
                capture(Mode.PER_EVENT)
                    .speaker((memoryId, message) -> OWNER)
                    .speakerIsScopeSubject()
                    .build())
        .isInstanceOf(IllegalStateException.class);
  }
}
