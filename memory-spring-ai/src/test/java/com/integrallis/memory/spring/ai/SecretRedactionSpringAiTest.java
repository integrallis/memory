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
import com.integrallis.memory.facade.Memory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
 * Secrets are redacted on write through the Spring AI adapter (#463): {@link
 * ConversationCaptureAdvisor} writes into the facade's sessions, as the autoconfiguration wires it
 * ({@code .sessions(memory.sessions())}), so a key the user pastes, or the model echoes, is stored
 * with a typed placeholder in its place. The key is invented and assembled from pieces.
 */
class SecretRedactionSpringAiTest {

  private static final String KEY = "sk-" + "proj-" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7";
  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  @Test
  void aKeyInACapturedExchangeIsStoredRedacted() {
    var capture =
        ConversationCaptureAdvisor.builder()
            .sessions(memory.sessions())
            .session(SESSION)
            .clock(Clock.fixed(T0, ZoneOffset.UTC))
            .build();
    var request =
        ChatClientRequest.builder()
            .prompt(new Prompt(List.of(new UserMessage("use the key " + KEY))))
            .build();

    var advised = capture.before(request, null);
    capture.after(
        ChatClientResponse.builder()
            .chatResponse(
                new ChatResponse(List.of(new Generation(new AssistantMessage("Saved " + KEY)))))
            .context(advised.context())
            .build(),
        null);

    assertThat(memory.sessions().get(SESSION, T0).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("use the key [REDACTED:openai-key]", "Saved [REDACTED:openai-key]");
  }
}
