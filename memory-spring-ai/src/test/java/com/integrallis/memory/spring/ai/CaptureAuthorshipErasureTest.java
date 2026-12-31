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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * #460: the capture advisor stamps each user turn as its subject's, so author-scoped erasure of
 * that subject selects the turn. Before, it appended unstamped turns, which author erasure cannot
 * attribute and now refuses on.
 */
class CaptureAuthorshipErasureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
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

  @Test
  void aCapturedUserTurnIsTheSubjectsAndAuthorErasureRemovesIt() {
    var capture =
        ConversationCaptureAdvisor.builder()
            .sessions(memory.sessions())
            .session(SESSION)
            .clock(CLOCK)
            .build();
    var request =
        ChatClientRequest.builder()
            .prompt(new Prompt(List.of(new UserMessage("My badge number is Quillmarsh562."))))
            .build();
    var advised = capture.before(request, null);
    capture.after(
        ChatClientResponse.builder()
            .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage("Noted.")))))
            .context(advised.context())
            .build(),
        null);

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
        .containsExactly("Noted.");
  }
}
