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
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #460: the capture listener stamps each user turn as the scope's subject's, so author-scoped
 * erasure of that subject selects it. Before, its turns were unstamped, which author erasure cannot
 * attribute and refuses on.
 */
class CaptureListenerAuthorshipTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("chat-1");
  private static final Principal USER = Principal.user("jordan", "acme");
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

  private static final class Answering implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
      return ChatResponse.builder().aiMessage(AiMessage.from("Noted.")).build();
    }
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aCapturedUserTurnIsTheSubjectsAndAuthorErasureRemovesIt(Mode mode) {
    var capture =
        ConversationCaptureListener.builder()
            .sessions(memory.sessions())
            .scopes(MemoryChatMemoryStore.defaultScopes("acme", "jordan"))
            .clock(CLOCK)
            .executor(Runnable::run)
            .mode(mode)
            .build();
    AiServices.builder(Assistant.class)
        .chatModel(new Answering())
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build()
        .chat("chat-1", "My badge number is Quillmarsh562.");

    var user =
        memory.sessions().get(SESSION, T0).orElseThrow().messages().stream()
            .filter(turn -> turn.role() == MemoryMessage.Role.USER)
            .toList();
    assertThat(user).hasSize(1);
    assertThat(memory.sessions().authoredTurns(JORDAN, "jordan"))
        .extracting(turn -> turn.turnId())
        .containsExactly(user.getFirst().turnId());

    memory.eraseRecords(USER, JORDAN, "jordan", Optional.empty(), "offboard");
    assertThat(memory.sessions().get(SESSION, T0).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .doesNotContain("My badge number is Quillmarsh562.");
  }
}
